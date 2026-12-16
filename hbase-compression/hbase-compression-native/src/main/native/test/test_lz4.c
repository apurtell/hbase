/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * Unit tests of the LZ4 C entry points: round trips, every argument
 * rejection, destinations that are too small, and truncated and corrupt
 * inputs.
 *
 * Every call runs with guarded buffers: the bytes of each buffer outside the
 * region under test hold a canary that is checked after the call, so a write
 * outside the region fails the test. Under AddressSanitizer those bytes are
 * also poisoned for the duration of the call, so a read or write outside the
 * region aborts. Calls that must be rejected run with both buffers poisoned
 * entirely, so any memory access at all aborts.
 */
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "hbcn_lz4.h"
#include "hbcn_native.h"
#include "lz4.h"

#if defined(__has_feature)
#  if __has_feature(address_sanitizer)
#    define HBCN_TEST_ASAN 1
#  endif
#endif
#if defined(__SANITIZE_ADDRESS__)
#  define HBCN_TEST_ASAN 1
#endif

#ifdef HBCN_TEST_ASAN
#  include <sanitizer/asan_interface.h>
#  define POISON(p, n) ASAN_POISON_MEMORY_REGION((p), (size_t) (n))
#  define UNPOISON(p, n) ASAN_UNPOISON_MEMORY_REGION((p), (size_t) (n))
#else
#  define POISON(p, n) ((void) (p), (void) (n))
#  define UNPOISON(p, n) ((void) (p), (void) (n))
#endif

#define CANARY 0xA5

static long checks;
static long failures;

#define CHECK(cond, ...)                                    \
  do {                                                      \
    checks++;                                               \
    if (!(cond)) {                                          \
      failures++;                                           \
      fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__);  \
      fprintf(stderr, __VA_ARGS__);                         \
      fputc('\n', stderr);                                  \
    }                                                       \
  } while (0)

/* A buffer of cap bytes and the region [off, off + len) of it under test. */
typedef struct {
  uint8_t *base;
  int64_t cap;
  int64_t off;
  int64_t len;
} region;

static uint64_t rng_state = 0x9E3779B97F4A7C15ULL;

static uint64_t next_random(void) {
  /* xorshift64* */
  rng_state ^= rng_state >> 12;
  rng_state ^= rng_state << 25;
  rng_state ^= rng_state >> 27;
  return rng_state * 0x2545F4914F6CDD1DULL;
}

static int64_t random_below(int64_t n) {
  return n <= 0 ? 0 : (int64_t) (next_random() % (uint64_t) n);
}

static region make_region(int64_t cap, int64_t off, int64_t len) {
  region r;
  r.base = (uint8_t *) malloc((size_t) (cap > 0 ? cap : 1));
  if (r.base == NULL) {
    fprintf(stderr, "out of memory\n");
    exit(2);
  }
  memset(r.base, CANARY, (size_t) (cap > 0 ? cap : 1));
  r.cap = cap;
  r.off = off;
  r.len = len;
  return r;
}

static void free_region(region *r) {
  free(r->base);
  r->base = NULL;
}

/* Fills the canary outside the region and poisons it. */
static void guard(region *r) {
  memset(r->base, CANARY, (size_t) r->off);
  memset(r->base + r->off + r->len, CANARY, (size_t) (r->cap - r->off - r->len));
  POISON(r->base, r->off);
  POISON(r->base + r->off + r->len, r->cap - r->off - r->len);
}

/* Unpoisons the buffer and checks the canary outside the region. */
static void unguard(region *r, const char *what) {
  UNPOISON(r->base, r->cap);
  for (int64_t i = 0; i < r->cap; i++) {
    if (i == r->off) {
      i += r->len;
      if (i >= r->cap) {
        break;
      }
    }
    if (r->base[i] != CANARY) {
      CHECK(0, "%s: byte %lld outside region [%lld, %lld) of %lld written", what, (long long) i,
            (long long) r->off, (long long) (r->off + r->len), (long long) r->cap);
      return;
    }
  }
}

enum op { OP_COMPRESS, OP_HC, OP_DECOMPRESS };

static int32_t call_op(enum op op, const uint8_t *src, int64_t src_cap, int64_t src_off,
                       int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                       int64_t dst_len, int32_t level) {
  switch (op) {
    case OP_COMPRESS:
      return hbcn_lz4_compress(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
    case OP_HC:
      return hbcn_lz4hc_compress(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len,
                                 level);
    default:
      return hbcn_lz4_decompress(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
  }
}

/* Runs op on the two regions with both guarded, and checks the guards afterwards. */
static int32_t guarded(enum op op, region *src, region *dst, int32_t level) {
  guard(src);
  guard(dst);
  int32_t rc = call_op(op, src->base, src->cap, src->off, src->len, dst->base, dst->cap, dst->off,
                       dst->len, level);
  unguard(src, "src");
  unguard(dst, "dst");
  return rc;
}

/* Fills n bytes of kind: 0 random, 1 text-like repetitive, 2 zeros, 3 mixed. */
static void fill(uint8_t *p, int64_t n, int kind) {
  static const char words[] = "row-key family:qualifier timestamp value hbase region ";
  for (int64_t i = 0; i < n; i++) {
    switch (kind) {
      case 0:
        p[i] = (uint8_t) next_random();
        break;
      case 1:
        p[i] = (uint8_t) words[(i * 7 + i / 64) % (int64_t) (sizeof(words) - 1)];
        break;
      case 2:
        p[i] = 0;
        break;
      default:
        p[i] = (i / 256) % 2 ? (uint8_t) next_random() : (uint8_t) words[i % 11];
        break;
    }
  }
}

static void test_build_info(void) {
  const char *id = hbcn_build_id();
  CHECK(id != NULL && id[0] != '\0', "build id");
  const char *info = hbcn_build_info();
  CHECK(info != NULL && strstr(info, LZ4_VERSION_STRING) != NULL, "build info names lz4 version");
}

static void test_max_compressed_length(void) {
  CHECK(hbcn_lz4_max_compressed_length(-1) == HBCN_ERR_BOUNDS, "negative length");
  CHECK(hbcn_lz4_max_compressed_length(INT64_MIN) == HBCN_ERR_BOUNDS, "INT64_MIN length");
  CHECK(hbcn_lz4_max_compressed_length(0) == LZ4_compressBound(0), "bound of 0");
  CHECK(hbcn_lz4_max_compressed_length(65536) == LZ4_compressBound(65536), "bound of 64 KiB");
  CHECK(hbcn_lz4_max_compressed_length(LZ4_MAX_INPUT_SIZE) == LZ4_compressBound(LZ4_MAX_INPUT_SIZE),
        "bound of the maximum input");
  CHECK(hbcn_lz4_max_compressed_length((int64_t) LZ4_MAX_INPUT_SIZE + 1) == HBCN_ERR_TOO_LARGE,
        "above the maximum input");
  CHECK(hbcn_lz4_max_compressed_length(INT64_MAX) == HBCN_ERR_TOO_LARGE, "INT64_MAX length");
}

/* Compresses n bytes of kind with op/level and decompresses them back, at the given offsets. */
static void round_trip(enum op op, int32_t level, int64_t n, int kind, int64_t src_off,
                       int64_t dst_off) {
  int32_t bound = hbcn_lz4_max_compressed_length(n);
  CHECK(bound > 0, "bound for %lld", (long long) n);
  region src = make_region(src_off + n + 13, src_off, n);
  fill(src.base + src_off, n, kind);
  region comp = make_region(dst_off + bound + 7, dst_off, bound);
  int32_t clen = guarded(op, &src, &comp, level);
  CHECK(clen > 0 && clen <= bound, "compress op %d level %d n %lld kind %d: rc %d", op, level,
        (long long) n, kind, clen);
  if (clen > 0) {
    /* Decompress from exactly the compressed bytes into exactly n bytes. */
    region csrc = make_region(5 + clen + 9, 5, clen);
    memcpy(csrc.base + 5, comp.base + dst_off, (size_t) clen);
    region out = make_region(3 + n + 11, 3, n);
    int32_t dlen = guarded(OP_DECOMPRESS, &csrc, &out, 0);
    CHECK(dlen == n, "decompress op %d level %d n %lld kind %d: rc %d", op, level, (long long) n,
          kind, dlen);
    CHECK(dlen != n || memcmp(out.base + 3, src.base + src_off, (size_t) n) == 0,
          "round trip mismatch op %d level %d n %lld kind %d", op, level, (long long) n, kind);
    /* A larger destination region gives the same result. */
    region big = make_region(n + 100, 0, n + 100);
    dlen = guarded(OP_DECOMPRESS, &csrc, &big, 0);
    CHECK(dlen == n && memcmp(big.base, src.base + src_off, (size_t) n) == 0,
          "decompress into larger region n %lld: rc %d", (long long) n, dlen);
    free_region(&big);
    free_region(&out);
    free_region(&csrc);
  }
  free_region(&comp);
  free_region(&src);
}

static void test_round_trips(void) {
  static const int64_t sizes[] = {0, 1, 2, 15, 16, 17, 100, 4096, 65535, 65536, 65547, 200000,
                                  1 << 20};
  for (size_t i = 0; i < sizeof(sizes) / sizeof(sizes[0]); i++) {
    for (int kind = 0; kind < 4; kind++) {
      int64_t n = sizes[i];
      round_trip(OP_COMPRESS, 0, n, kind, 8, 16);
      round_trip(OP_COMPRESS, 0, n, kind, 3, 5);
      round_trip(OP_HC, 1, n, kind, 8, 16);
      round_trip(OP_HC, 9, n, kind, 3, 5);
      if (n <= 200000) {
        round_trip(OP_HC, 2, n, kind, 0, 0);
        round_trip(OP_HC, 12, n, kind, 8, 16);
      }
    }
  }
}

/* Calls op with both 64-byte buffers fully poisoned; it must return want without touching them. */
static void expect_rejected(enum op op, const char *what, const uint8_t *src, int64_t src_cap,
                            int64_t src_off, int64_t src_len, uint8_t *dst, int64_t dst_cap,
                            int64_t dst_off, int64_t dst_len, int32_t level, int32_t want,
                            region *sbuf, region *dbuf) {
  memset(sbuf->base, CANARY, (size_t) sbuf->cap);
  memset(dbuf->base, CANARY, (size_t) dbuf->cap);
  POISON(sbuf->base, sbuf->cap);
  POISON(dbuf->base, dbuf->cap);
  int32_t rc = call_op(op, src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len, level);
  UNPOISON(sbuf->base, sbuf->cap);
  UNPOISON(dbuf->base, dbuf->cap);
  CHECK(rc == want, "op %d %s: rc %d, expected %d", op, what, rc, want);
  for (int64_t i = 0; i < dbuf->cap; i++) {
    if (dbuf->base[i] != CANARY || sbuf->base[i] != CANARY) {
      CHECK(0, "op %d %s: memory touched at %lld", op, what, (long long) i);
      break;
    }
  }
}

static void test_rejections(void) {
  region sb = make_region(64, 0, 64);
  region db = make_region(64, 0, 64);
  uint8_t *s = sb.base;
  uint8_t *d = db.base;
  enum op ops[] = {OP_COMPRESS, OP_HC, OP_DECOMPRESS};
  for (size_t k = 0; k < 3; k++) {
    enum op op = ops[k];
    int32_t lv = op == OP_HC ? 9 : 0;
#define REJ(what, sp, sc, so, sl, dp, dc, dof, dl, want) \
  expect_rejected(op, what, sp, sc, so, sl, dp, dc, dof, dl, lv, want, &sb, &db)
    REJ("null src", NULL, 64, 0, 16, d, 64, 0, 64, HBCN_ERR_NULL);
    REJ("null dst", s, 64, 0, 16, NULL, 64, 0, 64, HBCN_ERR_NULL);
    REJ("null src, zero length", NULL, 0, 0, 0, d, 64, 0, 64, HBCN_ERR_NULL);
    REJ("negative src cap", s, -1, 0, 0, d, 64, 0, 64, HBCN_ERR_BOUNDS);
    REJ("negative src off", s, 64, -1, 16, d, 64, 0, 64, HBCN_ERR_BOUNDS);
    REJ("negative src len", s, 64, 0, -1, d, 64, 0, 64, HBCN_ERR_BOUNDS);
    REJ("src off past cap", s, 64, 65, 0, d, 64, 0, 64, HBCN_ERR_BOUNDS);
    REJ("src len past cap", s, 64, 0, 65, d, 64, 0, 64, HBCN_ERR_BOUNDS);
    REJ("src off + len past cap", s, 64, 60, 5, d, 64, 0, 64, HBCN_ERR_BOUNDS);
    REJ("src off + len overflow", s, 64, INT64_MAX, 1, d, 64, 0, 64, HBCN_ERR_BOUNDS);
    REJ("src len overflow", s, INT64_MAX, 1, INT64_MAX, d, 64, 0, 64, HBCN_ERR_BOUNDS);
    REJ("src INT64_MIN off", s, 64, INT64_MIN, 1, d, 64, 0, 64, HBCN_ERR_BOUNDS);
    REJ("negative dst cap", s, 64, 0, 16, d, -1, 0, 0, HBCN_ERR_BOUNDS);
    REJ("negative dst off", s, 64, 0, 16, d, 64, -1, 16, HBCN_ERR_BOUNDS);
    REJ("negative dst len", s, 64, 0, 16, d, 64, 0, -1, HBCN_ERR_BOUNDS);
    REJ("dst off past cap", s, 64, 0, 16, d, 64, 65, 0, HBCN_ERR_BOUNDS);
    REJ("dst len past cap", s, 64, 0, 16, d, 64, 0, 65, HBCN_ERR_BOUNDS);
    REJ("dst off + len past cap", s, 64, 0, 16, d, 64, 33, 32, HBCN_ERR_BOUNDS);
    REJ("dst off + len overflow", s, 64, 0, 16, d, 64, INT64_MAX, 1, HBCN_ERR_BOUNDS);
    REJ("dst len overflow", s, 64, 0, 16, d, INT64_MAX, 1, INT64_MAX, HBCN_ERR_BOUNDS);
    REJ("same buffer, overlapping", s, 64, 0, 32, s, 64, 16, 32, HBCN_ERR_OVERLAP);
    REJ("same buffer, identical", s, 64, 8, 8, s, 64, 8, 8, HBCN_ERR_OVERLAP);
    REJ("overlap by one byte", s, 64, 0, 33, s, 64, 32, 32, HBCN_ERR_OVERLAP);
    REJ("dst inside src", s, 64, 0, 64, s + 10, 10, 0, 10, HBCN_ERR_OVERLAP);
    /* The size limits are checked before memory is read: the claimed capacity exceeds the buffer. */
    if (op == OP_DECOMPRESS) {
      REJ("src len above INT_MAX", s, INT64_MAX, 0, (int64_t) INT_MAX + 1, d, 64, 0, 64,
          HBCN_ERR_TOO_LARGE);
    } else {
      REJ("src len above LZ4 maximum", s, INT64_MAX, 0, (int64_t) LZ4_MAX_INPUT_SIZE + 1, d, 64, 0,
          64, HBCN_ERR_TOO_LARGE);
    }
#undef REJ
  }
  /* HC levels outside [1, 12]. */
  static const int32_t bad_levels[] = {0, -1, 13, 100, INT32_MIN, INT32_MAX};
  for (size_t i = 0; i < sizeof(bad_levels) / sizeof(bad_levels[0]); i++) {
    expect_rejected(OP_HC, "bad level", s, 64, 0, 16, d, 64, 0, 64, bad_levels[i], HBCN_ERR_LEVEL,
                    &sb, &db);
  }
  free_region(&sb);
  free_region(&db);
}

/* Compression into destinations smaller than the output must fail and stay in the region. */
static void test_compress_dst_too_small(void) {
  enum op ops[] = {OP_COMPRESS, OP_HC};
  for (size_t k = 0; k < 2; k++) {
    for (int kind = 0; kind < 4; kind++) {
      int64_t n = 3000;
      region src = make_region(n + 16, 8, n);
      fill(src.base + 8, n, kind);
      int32_t bound = hbcn_lz4_max_compressed_length(n);
      region full = make_region(bound, 0, bound);
      int32_t clen = guarded(ops[k], &src, &full, 9);
      CHECK(clen > 0, "compress for size");
      int64_t lens[] = {0, 1, clen / 2, clen - 1};
      for (size_t i = 0; i < 4; i++) {
        region dst = make_region(lens[i] + 24, 8, lens[i]);
        int32_t rc = guarded(ops[k], &src, &dst, 9);
        CHECK(rc == HBCN_ERR_DST_TOO_SMALL, "op %d kind %d dst %lld of %d: rc %d", ops[k], kind,
              (long long) lens[i], clen, rc);
        free_region(&dst);
      }
      free_region(&full);
      free_region(&src);
    }
  }
}

/* Builds a compressed block of n bytes of kind; returns its length and sets *orig and *comp. */
static int32_t make_block(int64_t n, int kind, uint8_t **orig, uint8_t **comp) {
  *orig = (uint8_t *) malloc((size_t) n);
  int32_t bound = hbcn_lz4_max_compressed_length(n);
  *comp = (uint8_t *) malloc((size_t) bound);
  if (*orig == NULL || *comp == NULL) {
    fprintf(stderr, "out of memory\n");
    exit(2);
  }
  fill(*orig, n, kind);
  int32_t clen = hbcn_lz4_compress(*orig, n, 0, n, *comp, bound, 0, bound);
  CHECK(clen > 0, "make_block");
  return clen;
}

static void test_decompress_dst_too_small(void) {
  for (int kind = 0; kind < 4; kind++) {
    int64_t n = 5000;
    uint8_t *orig;
    uint8_t *comp;
    int32_t clen = make_block(n, kind, &orig, &comp);
    region src = make_region(clen + 16, 8, clen);
    memcpy(src.base + 8, comp, (size_t) clen);
    int64_t lens[] = {0, 1, n / 2, n - 1};
    for (size_t i = 0; i < 4; i++) {
      region dst = make_region(lens[i] + 24, 16, lens[i]);
      int32_t rc = guarded(OP_DECOMPRESS, &src, &dst, 0);
      CHECK(rc == HBCN_ERR_MALFORMED, "kind %d dst %lld of %lld: rc %d", kind, (long long) lens[i],
            (long long) n, rc);
      free_region(&dst);
    }
    free_region(&src);
    free(orig);
    free(comp);
  }
}

static void test_empty_input(void) {
  region src = make_region(16, 8, 0);
  region dst = make_region(64, 8, 32);
  CHECK(guarded(OP_DECOMPRESS, &src, &dst, 0) == HBCN_ERR_MALFORMED, "empty input");
  free_region(&src);
  free_region(&dst);
}

/* Every proper prefix of a block either fails or decodes to a strict prefix of the original. */
static void test_truncated(void) {
  for (int kind = 0; kind < 4; kind++) {
    int64_t n = 4096;
    uint8_t *orig;
    uint8_t *comp;
    int32_t clen = make_block(n, kind, &orig, &comp);
    for (int32_t p = 0; p < clen; p++) {
      region src = make_region(p + 16, 8, p);
      memcpy(src.base + 8, comp, (size_t) p);
      region dst = make_region(n + 32, 16, n);
      int32_t rc = guarded(OP_DECOMPRESS, &src, &dst, 0);
      CHECK(rc < 0 || (rc < n && memcmp(dst.base + 16, orig, (size_t) rc) == 0),
            "kind %d prefix %d of %d: rc %d", kind, p, clen, rc);
      if (rc < 0) {
        CHECK(rc == HBCN_ERR_MALFORMED, "kind %d prefix %d: status %d", kind, p, rc);
      }
      free_region(&dst);
      free_region(&src);
    }
    free(orig);
    free(comp);
  }
}

/* Decodes a hand-written block into a 4 KiB destination; returns the status. */
static int32_t decode_vector(const uint8_t *block, int64_t len) {
  region src = make_region(len + 16, 8, len);
  memcpy(src.base + 8, block, (size_t) len);
  region dst = make_region(4096 + 32, 16, 4096);
  int32_t rc = guarded(OP_DECOMPRESS, &src, &dst, 0);
  free_region(&dst);
  free_region(&src);
  return rc;
}

/*
 * The block format rules: a match offset is never zero, and a block with a match ends with at
 * least five literals. Each rule is broken on the safe loop's paths and on the fast loop's.
 */
static void test_format_rules(void) {
  /* Offset zero, safe loop: 4 literals, a match at offset 0, 5 last literals. */
  static const uint8_t offset_zero_safe[] = {0x40, 'a', 'b', 'c', 'd', 0x00, 0x00,
                                             0x50, 'e', 'f', 'g', 'h', 'i'};
  CHECK(decode_vector(offset_zero_safe, sizeof(offset_zero_safe)) == HBCN_ERR_MALFORMED,
        "offset zero, safe loop");
  /* Offset zero, fast loop: 4 literals, a match of 8 at offset 0, 40 last literals. */
  uint8_t offset_zero_fast[49] = {0x44, 'a', 'b', 'c', 'd', 0x00, 0x00, 0xF0, 25};
  memset(offset_zero_fast + 9, 'z', 40);
  CHECK(decode_vector(offset_zero_fast, sizeof(offset_zero_fast)) == HBCN_ERR_MALFORMED,
        "offset zero, fast loop");
  /* The same block at offset 4 is valid. */
  offset_zero_fast[5] = 4;
  CHECK(decode_vector(offset_zero_fast, sizeof(offset_zero_fast)) == 4 + 8 + 40,
        "offset four, fast loop");
  /* 14 literals, a match of 4 at offset 8, then 3 last literals: too few. */
  uint8_t short_tail[21] = {0xE0};
  memset(short_tail + 1, 'q', 14);
  short_tail[15] = 8;
  short_tail[16] = 0;
  short_tail[17] = 0x30;
  memcpy(short_tail + 18, "xyz", 3);
  CHECK(decode_vector(short_tail, sizeof(short_tail)) == HBCN_ERR_MALFORMED,
        "three last literals after a match");
  /* With five last literals the block is valid. */
  uint8_t five_tail[23];
  memcpy(five_tail, short_tail, 17);
  five_tail[17] = 0x50;
  memcpy(five_tail + 18, "vwxyz", 5);
  CHECK(decode_vector(five_tail, sizeof(five_tail)) == 14 + 4 + 5, "five last literals");
  /* A long match whose length bytes leave room for only 3 last literals. */
  static const uint8_t long_match_tail[] = {0x1F, 'a', 0x01, 0x00, 0xFF, 0x00, 0x30, 'x', 'y', 'z'};
  CHECK(decode_vector(long_match_tail, sizeof(long_match_tail)) == HBCN_ERR_MALFORMED,
        "three last literals after a long match");
  /* A block of literals only may be shorter than five bytes. */
  static const uint8_t literals_only[] = {0x30, 'a', 'b', 'c'};
  CHECK(decode_vector(literals_only, sizeof(literals_only)) == 3, "three literals only");
}

/*
 * Fills n bytes that repeat with period per, with an occasional random byte: many short matches
 * at small and large distances.
 */
static void fill_periodic(uint8_t *p, int64_t n, int64_t per, int noise) {
  for (int64_t i = 0; i < n; i++) {
    p[i] = (i < per || random_below(noise) == 0) ? (uint8_t) next_random() : p[i - per];
  }
}

/*
 * Compresses src (n bytes) into a guarded region of cap bytes; returns the status and copies the
 * output to out (at least cap bytes).
 */
static int32_t compress_into(const uint8_t *src, int64_t n, int64_t cap, uint8_t *out) {
  region s = make_region(n + 16, 8, n);
  memcpy(s.base + 8, src, (size_t) n);
  region d = make_region(cap + 24, 8, cap);
  int32_t rc = guarded(OP_COMPRESS, &s, &d, 0);
  if (rc > 0) {
    memcpy(out, d.base + 8, (size_t) rc);
  }
  free_region(&d);
  free_region(&s);
  return rc;
}

/*
 * The fast compressor's output: a valid block that decodes to the input, no larger than the bound,
 * and the same for the same input whatever the thread compressed before. With less room than the
 * bound it either fits, with the same output, or fails with nothing written outside the region:
 * checked one byte inside, at and past the output size and the bound, and at every capacity from
 * 40 bytes below to 40 bytes above the output size (the room checks keep up to 20 bytes of slack
 * for the literal copy, so 20 bytes above always fit).
 */
static void compress_checks(const uint8_t *src, int64_t n, const char *what) {
  int32_t bound = hbcn_lz4_max_compressed_length(n);
  uint8_t *a = (uint8_t *) malloc((size_t) bound + 64);
  uint8_t *b = (uint8_t *) malloc((size_t) bound + 64);
  uint8_t *back = (uint8_t *) malloc((size_t) n + 1);
  if (a == NULL || b == NULL || back == NULL) {
    fprintf(stderr, "out of memory\n");
    exit(2);
  }
  int32_t clen = compress_into(src, n, bound, a);
  CHECK(clen > 0 && clen <= bound, "%s n %lld: compress rc %d bound %d", what, (long long) n, clen,
        bound);
  if (clen > 0) {
    int dlen = LZ4_decompress_safe((const char *) a, (char *) back, clen, (int) n);
    CHECK(dlen == n && memcmp(back, src, (size_t) n) == 0, "%s n %lld: output decodes to %d",
          what, (long long) n, dlen);
    /* Deterministic, whatever the thread compressed before (here: random bytes). */
    uint8_t junk[3000];
    uint8_t junk_out[3100];
    fill(junk, (int64_t) sizeof(junk), 0);
    CHECK(compress_into(junk, (int64_t) sizeof(junk), LZ4_compressBound(3000), junk_out) > 0,
          "junk");
    int32_t again = compress_into(src, n, bound, b);
    CHECK(again == clen && memcmp(a, b, (size_t) clen) == 0, "%s n %lld: not deterministic", what,
          (long long) n);
    /* Capacities around the output size and the bound. */
    int64_t caps[] = {clen - 1, clen, clen + 1, bound - 1, bound, bound + 1};
    for (size_t i = 0; i < sizeof(caps) / sizeof(caps[0]); i++) {
      if (caps[i] < 0) {
        continue;
      }
      int32_t rc = compress_into(src, n, caps[i], b);
      if (caps[i] < clen) {
        CHECK(rc == HBCN_ERR_DST_TOO_SMALL, "%s n %lld cap %lld of %d: rc %d", what,
              (long long) n, (long long) caps[i], clen, rc);
      } else if (caps[i] >= bound) {
        CHECK(rc == clen && memcmp(a, b, (size_t) clen) == 0, "%s n %lld cap %lld: rc %d", what,
              (long long) n, (long long) caps[i], rc);
      } else {
        CHECK(rc == HBCN_ERR_DST_TOO_SMALL || (rc == clen && memcmp(a, b, (size_t) clen) == 0),
              "%s n %lld cap %lld of %d: rc %d", what, (long long) n, (long long) caps[i], clen,
              rc);
      }
    }
    for (int64_t extra = -40; extra <= 40 && clen + extra < bound; extra++) {
      if (clen + extra < 0) {
        continue;
      }
      int32_t rc = compress_into(src, n, clen + extra, b);
      CHECK(rc == HBCN_ERR_DST_TOO_SMALL || (extra >= 0 && rc == clen &&
                                             memcmp(a, b, (size_t) clen) == 0),
            "%s n %lld cap %d + %lld: rc %d", what, (long long) n, clen, (long long) extra, rc);
      if (extra >= 20) {
        CHECK(rc == clen, "%s n %lld cap %d + %lld: rc %d", what, (long long) n, clen,
              (long long) extra, rc);
      }
    }
  }
  free(back);
  free(b);
  free(a);
}

static void test_compress_output(void) {
  enum { MAX = 270000 };
  uint8_t *src = (uint8_t *) malloc(MAX);
  if (src == NULL) {
    fprintf(stderr, "out of memory\n");
    exit(2);
  }
  /* Sizes at the format and table limits: all literals, the near/far and step thresholds. */
  static const int64_t sizes[] = {0,     1,     12,    13,    14,    100,   255,   256,
                                  4095,  4096,  16383, 16384, 16385, 65535, 65536, 65545,
                                  65546, 65547, 65548, 66667, 131072, 262144};
  for (size_t i = 0; i < sizeof(sizes) / sizeof(sizes[0]); i++) {
    for (int kind = 0; kind < 4; kind++) {
      fill(src, sizes[i], kind);
      compress_checks(src, sizes[i], "sizes");
    }
  }
  /* Repeats at distances around the 64 KiB window, so candidates out of reach are offered. */
  static const int64_t periods[] = {65534, 65535, 65536, 65537};
  static const int64_t long_sizes[] = {65546, 65547, 65548, 70000, 140000};
  for (size_t i = 0; i < 4; i++) {
    for (size_t j = 0; j < 5; j++) {
      fill_periodic(src, long_sizes[j], periods[i], 1 << 30);
      compress_checks(src, long_sizes[j], "window");
    }
  }
  /* Long matches: many match length bytes, written close to the end of the destination. */
  static const int64_t runs[] = {300, 4000, 70000, 200000};
  for (size_t i = 0; i < 4; i++) {
    fill(src, 50, 0);
    memset(src + 50, 0, (size_t) runs[i]);
    fill(src + 50 + runs[i], 7 + (int64_t) i, 0);
    compress_checks(src, 57 + (int64_t) i + runs[i], "long match");
  }
  /* Random sizes and structures. */
  for (int round = 0; round < 300; round++) {
    int64_t n = random_below(round % 4 == 0 ? MAX : 5000);
    if (round % 3 == 0) {
      fill_periodic(src, n, 1 + random_below(round % 2 ? 24 : 4000), 2 + (int) random_below(60));
    } else {
      fill(src, n, round % 4);
    }
    compress_checks(src, n, "random");
  }
  free(src);
}

/*
 * Mutated blocks from the fast compressor: each must fail or decode within the destination
 * region. HBCN_TEST_FUZZ sets the number of blocks (default 20000).
 */
static void test_decompress_fuzz(void) {
  const char *env = getenv("HBCN_TEST_FUZZ");
  long iterations = env != NULL ? atol(env) : 20000;
  enum { N = 6000 };
  uint8_t *orig = (uint8_t *) malloc(N);
  int32_t bound = hbcn_lz4_max_compressed_length(N);
  uint8_t *comp = (uint8_t *) malloc((size_t) bound);
  if (orig == NULL || comp == NULL) {
    fprintf(stderr, "out of memory\n");
    exit(2);
  }
  int32_t clen = 0;
  int64_t n = 0;
  for (long iter = 0; iter < iterations; iter++) {
    if (iter % 500 == 0) {
      n = random_below(N + 1);
      if (iter % 1000 == 0) {
        fill_periodic(orig, n, 1 + random_below(40), 2 + (int) random_below(30));
      } else {
        fill(orig, n, (int) (iter / 500) % 4);
      }
      clen = hbcn_lz4_compress(orig, n, 0, n, comp, bound, 0, bound);
      CHECK(clen > 0, "fuzz block");
      if (clen <= 0) {
        break;
      }
    }
    int64_t slen = random_below(8) == 0 ? random_below(clen + 1) : clen;
    region src = make_region(slen + 16, 8, slen);
    memcpy(src.base + 8, comp, (size_t) slen);
    int flips = 1 + (int) random_below(4);
    for (int f = 0; f < flips && slen > 0; f++) {
      uint8_t *at = src.base + 8 + random_below(slen);
      switch (random_below(4)) {
        case 0:
          *at = (uint8_t) next_random();
          break;
        case 1:
          *at ^= (uint8_t) (1u << random_below(8));
          break;
        case 2:
          *at = 0xFF;
          break;
        default:
          *at = (uint8_t) (*at + 1);
          break;
      }
    }
    int64_t dlen;
    switch (random_below(4)) {
      case 0:
        dlen = n;
        break;
      case 1:
        dlen = n + random_below(64);
        break;
      case 2:
        dlen = n - random_below(64);
        dlen = dlen < 0 ? 0 : dlen;
        break;
      default:
        dlen = random_below(n + 1);
        break;
    }
    region dst = make_region(dlen + 32, 16, dlen);
    int32_t rc = guarded(OP_DECOMPRESS, &src, &dst, 0);
    CHECK(rc == HBCN_ERR_MALFORMED || (rc >= 0 && rc <= dlen), "fuzz iter %ld: rc %d", iter, rc);
    free_region(&dst);
    free_region(&src);
  }
  printf("decompress fuzz: %ld mutated blocks\n", iterations);
  free(orig);
  free(comp);
}

/* Corrupted blocks and random inputs must fail or decode within the destination region. */
static void test_corrupt(void) {
  for (int kind = 0; kind < 4; kind++) {
    int64_t n = 2048;
    uint8_t *orig;
    uint8_t *comp;
    int32_t clen = make_block(n, kind, &orig, &comp);
    for (int iter = 0; iter < 3000; iter++) {
      region src = make_region(clen + 16, 8, clen);
      memcpy(src.base + 8, comp, (size_t) clen);
      int flips = 1 + (int) random_below(4);
      for (int f = 0; f < flips; f++) {
        src.base[8 + random_below(clen)] = (uint8_t) next_random();
      }
      int64_t dlen = iter % 3 == 0 ? n : random_below(n + 256);
      region dst = make_region(dlen + 32, 16, dlen);
      int32_t rc = guarded(OP_DECOMPRESS, &src, &dst, 0);
      CHECK(rc == HBCN_ERR_MALFORMED || (rc >= 0 && rc <= dlen), "kind %d iter %d: rc %d", kind,
            iter, rc);
      free_region(&dst);
      free_region(&src);
    }
    free(orig);
    free(comp);
  }
  for (int iter = 0; iter < 20000; iter++) {
    int64_t slen = random_below(300);
    region src = make_region(slen + 16, 8, slen);
    fill(src.base + 8, slen, iter % 2 ? 0 : 3);
    int64_t dlen = random_below(1024);
    region dst = make_region(dlen + 32, 16, dlen);
    int32_t rc = guarded(OP_DECOMPRESS, &src, &dst, 0);
    CHECK(rc == HBCN_ERR_MALFORMED || (rc >= 0 && rc <= dlen), "random iter %d: rc %d", iter, rc);
    free_region(&dst);
    free_region(&src);
  }
}

int main(void) {
  test_build_info();
  test_max_compressed_length();
  test_round_trips();
  test_rejections();
  test_compress_dst_too_small();
  test_decompress_dst_too_small();
  test_empty_input();
  test_truncated();
  test_corrupt();
  test_compress_output();
  test_decompress_fuzz();
  test_format_rules();
#ifdef HBCN_TEST_ASAN
  const char *mode = "with AddressSanitizer";
#else
  const char *mode = "without AddressSanitizer";
#endif
  printf("test_lz4 (%s, %s): %ld checks, %ld failures\n", hbcn_build_info(), mode, checks,
         failures);
  return failures == 0 ? 0 : 1;
}
