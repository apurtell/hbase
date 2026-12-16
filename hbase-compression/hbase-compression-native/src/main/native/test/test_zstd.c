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
 * Tests of the vendored Zstandard as the library builds it, patches applied:
 * round trips at the levels HBase uses over generated inputs shaped like its
 * data, and decoding of mutated frames. Then tests of the Zstandard entry
 * points of the C core (hbcn_zstd.h): argument validation, round trips with
 * offsets, levels and flags, the frames written, short destinations, frame
 * sequences, independence of calls on one thread, and calls from many threads.
 *
 * Every compressed frame and every output region sits at the very end of its
 * allocation, after which comes a canary region; under AddressSanitizer the
 * canary is poisoned during the call, so a read past the end of the input or
 * a write past the end of the output aborts, and otherwise the canary is
 * checked after the call. Mutated frames are decoded one-shot and streaming;
 * a decode that succeeds must produce the same bytes both ways, and the C
 * core must agree with the one-shot result.
 *
 *   test_zstd [mutations]     (default 200000)
 */
#include <limits.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "hbcn_zstd.h"
#include "zstd.h"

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
#define GUARD 64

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
      if (failures > 20) {                                  \
        exit(1);                                            \
      }                                                     \
    }                                                       \
  } while (0)

static uint64_t rng_state = 0x9E3779B97F4A7C15ull;

static uint64_t rnd(void) {
  /* splitmix64 */
  uint64_t z = (rng_state += 0x9E3779B97F4A7C15ull);
  z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ull;
  z = (z ^ (z >> 27)) * 0x94D049BB133111EBull;
  return z ^ (z >> 31);
}

static void *xmalloc(size_t n) {
  void *p = malloc(n ? n : 1);
  if (!p) {
    fprintf(stderr, "out of memory\n");
    exit(1);
  }
  return p;
}

/* A region of len bytes followed by GUARD canary bytes. */
typedef struct {
  uint8_t *base;
  size_t len;
} guarded_t;

static guarded_t guarded(size_t len) {
  guarded_t g;
  g.base = xmalloc(len + GUARD);
  g.len = len;
  memset(g.base + len, CANARY, GUARD);
  return g;
}

static void guard_on(guarded_t *g) {
  POISON(g->base + g->len, GUARD);
}

static int guard_off(guarded_t *g) {
  UNPOISON(g->base + g->len, GUARD);
  for (size_t i = 0; i < GUARD; i++) {
    if (g->base[g->len + i] != CANARY) {
      return 0;
    }
  }
  return 1;
}

/* Inputs: random, repetitive, and records like HBase key values. */
static size_t gen(uint8_t *b, size_t n, int kind) {
  size_t i = 0;
  switch (kind) {
    case 0:
      for (; i < n; i++) {
        b[i] = (uint8_t) rnd();
      }
      break;
    case 1: {
      const char *rec = "t042/u0000001234,d:status,ACTIVE,1765500000000\n";
      size_t rl = strlen(rec);
      for (; i < n; i++) {
        b[i] = (uint8_t) rec[i % rl];
      }
      break;
    }
    default: {
      /* key length, value length, row, family, qualifier, timestamp, type, value */
      uint64_t row = rnd() % 100000;
      while (i < n) {
        char rec[256];
        int vlen = (int) (rnd() % 64);
        int len = snprintf(rec, sizeof(rec), "%c%crow-%08llu" "cf" "q%02d%c%c%c%c%c%c%c%c",
                           0, 24, (unsigned long long) row, (int) (rnd() % 12), 0, 0, 1, (char) 0x9b,
                           (char) (rnd() & 0xff), (char) (rnd() & 0x3f), 0, 4);
        for (int k = 0; k < vlen && len < (int) sizeof(rec); k++) {
          rec[len++] = (char) ((rnd() % 4) ? 'a' + (int) (rnd() % 6) : (int) (rnd() & 0xff));
        }
        for (int k = 0; k < len && i < n; k++) {
          b[i++] = (uint8_t) rec[k];
        }
        row += rnd() % 3;
      }
      break;
    }
  }
  return n;
}

/* One-shot decode into an exact-length guarded region; returns the result code. */
static size_t decode_oneshot(ZSTD_DCtx *dctx, guarded_t *out, const uint8_t *frame, size_t flen,
                             guarded_t *in) {
  memcpy(in->base, frame, flen);
  in->len = flen;
  memset(in->base + flen, CANARY, GUARD);
  guard_on(in);
  guard_on(out);
  size_t r = ZSTD_decompressDCtx(dctx, out->base, out->len, in->base, flen);
  int ok_out = guard_off(out);
  int ok_in = guard_off(in);
  CHECK(ok_out, "one-shot decode wrote past the output");
  CHECK(ok_in, "one-shot decode changed bytes after the input");
  return r;
}

/* Streaming decode with small steps; returns bytes written or (size_t)-1 on any failure. */
static size_t decode_stream(ZSTD_DCtx *dctx, uint8_t *dst, size_t cap, const uint8_t *frame,
                            size_t flen) {
  ZSTD_DCtx_reset(dctx, ZSTD_reset_session_only);
  ZSTD_outBuffer out = { dst, 0, 0 };
  ZSTD_inBuffer in = { frame, 0, 0 };
  size_t r = 1;
  while (in.pos < flen || r != 0) {
    size_t step = 1 + (size_t) (rnd() % 4096);
    in.size = in.pos + step < flen ? in.pos + step : flen;
    out.size = out.pos + step < cap ? out.pos + step : cap;
    size_t before_in = in.pos, before_out = out.pos;
    r = ZSTD_decompressStream(dctx, &out, &in);
    if (ZSTD_isError(r)) {
      return (size_t) -1;
    }
    if (r == 0) {
      break;
    }
    if (in.pos == before_in && out.pos == before_out && in.size == flen) {
      /* No progress with all the input given: truncated, or larger than cap. */
      return (size_t) -1;
    }
  }
  if (in.pos != flen) {
    return (size_t) -1; /* trailing bytes after the frame */
  }
  return out.pos;
}

static const int levels[] = { 1, 2, 3, 4, 5, 7 };

static void test_round_trips(void) {
  static const size_t sizes[] = { 0,     1,     7,     64,     129,    1000,   4096,
                                  65535, 65536, 65537, 131071, 131072, 131073, 262144,
                                  300001 };
  ZSTD_CCtx *cctx = ZSTD_createCCtx();
  ZSTD_DCtx *dctx = ZSTD_createDCtx();
  for (size_t si = 0; si < sizeof(sizes) / sizeof(sizes[0]); si++) {
    for (int kind = 0; kind < 3; kind++) {
      size_t n = sizes[si];
      uint8_t *src = xmalloc(n);
      gen(src, n, kind);
      size_t cap = ZSTD_compressBound(n);
      for (size_t li = 0; li < sizeof(levels) / sizeof(levels[0]); li++) {
        guarded_t c = guarded(cap);
        guard_on(&c);
        size_t clen = ZSTD_compressCCtx(cctx, c.base, cap, src, n, levels[li]);
        CHECK(guard_off(&c), "compress wrote past its capacity");
        CHECK(!ZSTD_isError(clen), "compress %zu bytes kind %d level %d: %s", n, kind,
              levels[li], ZSTD_getErrorName(clen));
        if (ZSTD_isError(clen)) {
          free(c.base);
          continue;
        }
        /* Exactly the compressed size: a destination one byte short must fail cleanly. */
        if (clen > 0) {
          guarded_t c2 = guarded(clen - 1);
          guard_on(&c2);
          size_t r = ZSTD_compressCCtx(cctx, c2.base, clen - 1, src, n, levels[li]);
          CHECK(guard_off(&c2), "compress wrote past a short destination");
          CHECK(ZSTD_isError(r), "compress into %zu bytes succeeded", clen - 1);
          free(c2.base);
        }
        guarded_t in = guarded(clen);
        guarded_t out = guarded(n);
        size_t d = decode_oneshot(dctx, &out, c.base, clen, &in);
        CHECK(d == n && memcmp(out.base, src, n) == 0, "round trip %zu kind %d level %d", n,
              kind, levels[li]);
        if (n > 0) {
          /* One byte short of the output must fail, without writing past it. */
          guarded_t out2 = guarded(n - 1);
          size_t d2 = decode_oneshot(dctx, &out2, c.base, clen, &in);
          CHECK(ZSTD_isError(d2), "decode into %zu bytes succeeded", n - 1);
          free(out2.base);
        }
        uint8_t *s = xmalloc(n + 1);
        size_t ds = decode_stream(dctx, s, n + 1, c.base, clen);
        CHECK(ds == n && memcmp(s, src, n) == 0, "streaming round trip %zu kind %d level %d", n,
              kind, levels[li]);
        free(s);
        free(in.base);
        free(out.base);
        free(c.base);
      }
      free(src);
    }
  }
  ZSTD_freeCCtx(cctx);
  ZSTD_freeDCtx(dctx);
}

/* Frames to mutate: several sizes and kinds at levels 1 and 3. */
typedef struct {
  uint8_t *frame;
  size_t flen;
  uint8_t *src;
  size_t n;
} corpus_t;

static void mutate(uint8_t *f, size_t *flen, size_t maxlen) {
  int ops = 1 + (int) (rnd() % 4);
  for (int k = 0; k < ops && *flen > 0; k++) {
    size_t at = (size_t) (rnd() % *flen);
    switch (rnd() % 6) {
      case 0:
        f[at] ^= (uint8_t) (1u << (rnd() % 8));
        break;
      case 1:
        f[at] = (uint8_t) rnd();
        break;
      case 2:
        *flen = at; /* truncate */
        break;
      case 3:
        if (*flen < maxlen) { /* insert a byte */
          memmove(f + at + 1, f + at, *flen - at);
          f[at] = (uint8_t) rnd();
          (*flen)++;
        }
        break;
      case 4:
        memmove(f + at, f + at + 1, *flen - at - 1); /* delete a byte */
        (*flen)--;
        break;
      default: {
        /* Mutate near the end, where the bitstreams of the last block start. */
        size_t back = 1 + (size_t) (rnd() % 16);
        if (back <= *flen) {
          f[*flen - back] = (uint8_t) rnd();
        }
        break;
      }
    }
  }
}

static void test_mutations(long count) {
  enum { NCORPUS = 24 };
  corpus_t corp[NCORPUS];
  ZSTD_CCtx *cctx = ZSTD_createCCtx();
  ZSTD_DCtx *dctx = ZSTD_createDCtx();
  ZSTD_DCtx *sctx = ZSTD_createDCtx();
  size_t maxn = 0, maxf = 0;
  for (int i = 0; i < NCORPUS; i++) {
    static const size_t sz[] = { 60, 300, 4096, 20000, 65536, 140000 };
    size_t n = sz[i % 6];
    corp[i].n = n;
    corp[i].src = xmalloc(n);
    gen(corp[i].src, n, (i / 6) % 2 == 0 ? 2 : (i / 6) % 4 == 1 ? 1 : 0);
    corp[i].frame = xmalloc(ZSTD_compressBound(n));
    corp[i].flen = ZSTD_compressCCtx(cctx, corp[i].frame, ZSTD_compressBound(n), corp[i].src, n,
                                     i < 12 ? 1 : 3);
    CHECK(!ZSTD_isError(corp[i].flen), "corpus compress");
    if (n > maxn) {
      maxn = n;
    }
    if (corp[i].flen > maxf) {
      maxf = corp[i].flen;
    }
  }
  uint8_t *f = xmalloc(maxf + 64);
  guarded_t in = guarded(maxf + 64);
  uint8_t *s = xmalloc(maxn + 1);
  long ok = 0, both = 0;
  for (long it = 0; it < count; it++) {
    corpus_t *c = &corp[rnd() % NCORPUS];
    size_t flen = c->flen;
    memcpy(f, c->frame, flen);
    mutate(f, &flen, maxf + 64);
    /* Exact capacity, as HBase knows the decompressed size. */
    guarded_t out = guarded(c->n);
    size_t r = decode_oneshot(dctx, &out, f, flen, &in);
    size_t rs = decode_stream(sctx, s, c->n, f, flen);
    /* The C core, from the guarded input into a fresh guarded output of the same capacity. */
    {
      guarded_t out3 = guarded(c->n);
      guard_on(&out3);
      guard_on(&in);
      int32_t r3 = hbcn_zstd_decompress(in.base, (int64_t) flen, 0, (int64_t) flen, out3.base,
                                        (int64_t) c->n, 0, (int64_t) c->n);
      CHECK(guard_off(&in), "core decode changed bytes after the input");
      CHECK(guard_off(&out3), "core decode wrote past the output");
      if (ZSTD_isError(r)) {
        CHECK(r3 == HBCN_ERR_MALFORMED, "core decode of a rejected frame returned %d", r3);
      } else {
        CHECK(r3 >= 0 && (size_t) r3 == r && memcmp(out3.base, out.base, r) == 0,
              "core decode of a mutated frame differs from one-shot (%d)", r3);
      }
      free(out3.base);
    }
    if (!ZSTD_isError(r)) {
      ok++;
      if (rs != (size_t) -1) {
        both++;
        CHECK(rs == r && memcmp(s, out.base, r) == 0,
              "one-shot and streaming decodes of a mutated frame differ");
      }
    }
    free(out.base);
  }
  printf("mutations: %ld decoded, %ld decoded without error one-shot, %ld both ways\n", count, ok,
         both);
  for (int i = 0; i < NCORPUS; i++) {
    free(corp[i].src);
    free(corp[i].frame);
  }
  free(f);
  free(in.base);
  free(s);
  ZSTD_freeCCtx(cctx);
  ZSTD_freeDCtx(dctx);
  ZSTD_freeDCtx(sctx);
}

/* ---- Tests of the C core entry points ---- */

/*
 * Expects a call to be rejected with the given status, touching nothing: the
 * watched bytes, all CANARY before the call, must be unchanged after it.
 */
static void expect_rejected(int compress, const char *what, const uint8_t *src, int64_t src_cap,
                            int64_t src_off, int64_t src_len, uint8_t *dst, int64_t dst_cap,
                            int64_t dst_off, int64_t dst_len, int32_t level, int32_t flags,
                            int32_t want, uint8_t *watch, size_t watch_len) {
  memset(watch, CANARY, watch_len);
  int32_t rc = compress
      ? hbcn_zstd_compress(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len, level,
                           flags)
      : hbcn_zstd_decompress(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
  CHECK(rc == want, "%s %s: rc %d, expected %d", compress ? "compress" : "decompress", what, rc,
        want);
  for (size_t i = 0; i < watch_len; i++) {
    if (watch[i] != CANARY) {
      CHECK(0, "%s %s: memory touched at %zu", compress ? "compress" : "decompress", what, i);
      break;
    }
  }
}

static void test_core_rejections(void) {
  uint8_t *buf = xmalloc(128);
  uint8_t *s = buf;
  uint8_t *d = buf + 64;
  CHECK(hbcn_zstd_max_compressed_length(-1) == HBCN_ERR_BOUNDS, "negative length");
  CHECK(hbcn_zstd_max_compressed_length(INT64_MIN) == HBCN_ERR_BOUNDS, "INT64_MIN length");
  CHECK(hbcn_zstd_max_compressed_length(0) == (int32_t) ZSTD_compressBound(0), "bound of 0");
  CHECK(hbcn_zstd_max_compressed_length(HBCN_ZSTD_MAX_INPUT_SIZE)
            == (int32_t) ZSTD_compressBound(HBCN_ZSTD_MAX_INPUT_SIZE),
        "bound of the largest input");
  CHECK(hbcn_zstd_max_compressed_length((int64_t) HBCN_ZSTD_MAX_INPUT_SIZE + 1)
            == HBCN_ERR_TOO_LARGE,
        "length above the largest input");
  CHECK(hbcn_zstd_max_compressed_length(INT64_MAX) == HBCN_ERR_TOO_LARGE, "INT64_MAX length");
  for (int compress = 0; compress < 2; compress++) {
#define REJ(what, sp, sc, so, sl, dp, dc, dof, dl, want) \
  expect_rejected(compress, what, sp, sc, so, sl, dp, dc, dof, dl, 3, 0, want, buf, 128)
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
    if (compress) {
      REJ("src len above the maximum", s, INT64_MAX, 0, (int64_t) HBCN_ZSTD_MAX_INPUT_SIZE + 1, d,
          64, 0, 64, HBCN_ERR_TOO_LARGE);
    } else {
      REJ("src len above INT_MAX", s, INT64_MAX, 0, (int64_t) INT_MAX + 1, d, 64, 0, 64,
          HBCN_ERR_TOO_LARGE);
    }
#undef REJ
  }
  static const int32_t bad_levels[] = { HBCN_ZSTD_LEVEL_MIN - 1, HBCN_ZSTD_LEVEL_MAX + 1, 100,
                                        INT32_MIN, INT32_MAX };
  for (size_t i = 0; i < sizeof(bad_levels) / sizeof(bad_levels[0]); i++) {
    expect_rejected(1, "bad level", s, 64, 0, 16, d, 64, 0, 64, bad_levels[i], 0, HBCN_ERR_LEVEL,
                    d, 64);
  }
  static const int32_t bad_flags[] = { 2, 4, -1, INT32_MIN, HBCN_ZSTD_FLAG_CHECKSUM | 8 };
  for (size_t i = 0; i < sizeof(bad_flags) / sizeof(bad_flags[0]); i++) {
    expect_rejected(1, "bad flags", s, 64, 0, 16, d, 64, 0, 64, 3, bad_flags[i], HBCN_ERR_LEVEL,
                    d, 64);
  }
  free(buf);
}

/* A compression context set up as the core sets up its own, fresh. */
static ZSTD_CCtx *reference_cctx(int32_t level, int32_t flags) {
  ZSTD_CCtx *cctx = ZSTD_createCCtx();
  ZSTD_CCtx_setParameter(cctx, ZSTD_c_compressionLevel, level);
  ZSTD_CCtx_setParameter(cctx, ZSTD_c_checksumFlag, flags & HBCN_ZSTD_FLAG_CHECKSUM);
  ZSTD_CCtx_setParameter(cctx, ZSTD_c_contentSizeFlag, 1);
  ZSTD_CCtx_setParameter(cctx, ZSTD_c_dictIDFlag, 0);
  return cctx;
}

static const int32_t core_levels[] = { -5, -1, 0, 1, 3, 6, 9, 19 };

static void test_core_round_trips(void) {
  static const size_t sizes[] = { 0, 1, 7, 100, 4096, 65536, 131073, 300001 };
  ZSTD_DCtx *dctx = ZSTD_createDCtx();
  for (size_t si = 0; si < sizeof(sizes) / sizeof(sizes[0]); si++) {
    for (int kind = 0; kind < 3; kind++) {
      size_t n = sizes[si];
      uint8_t *src = xmalloc(n + 17);
      gen(src + 17, n, kind);
      int32_t bound = hbcn_zstd_max_compressed_length((int64_t) n);
      CHECK(bound > 0, "bound");
      for (size_t li = 0; li < sizeof(core_levels) / sizeof(core_levels[0]); li++) {
        for (int32_t flags = 0; flags <= HBCN_ZSTD_FLAGS_ALL; flags++) {
          int32_t level = core_levels[li];
          if (n > 65536 && level >= 19) {
            continue;
          }
          /* Compress at an offset into a region of exactly the bound, followed by a guard. */
          guarded_t c = guarded((size_t) bound + 8);
          guard_on(&c);
          int32_t clen = hbcn_zstd_compress(src, (int64_t) n + 17, 17, (int64_t) n, c.base,
                                            (int64_t) c.len, 8, bound, level, flags);
          CHECK(guard_off(&c), "core compress wrote past its region");
          CHECK(clen > 0 && clen <= bound, "core compress %zu kind %d level %d flags %d: %d", n,
                kind, level, flags, clen);
          if (clen <= 0) {
            free(c.base);
            continue;
          }
          const uint8_t *frame = c.base + 8;
          uint8_t fhd = frame[4];
          CHECK(ZSTD_getFrameContentSize(frame, (size_t) clen) == n,
                "frame records its content size");
          CHECK((fhd & 3) == 0, "frame has no dictionary id");
          CHECK(((fhd >> 2) & 1) == (flags & HBCN_ZSTD_FLAG_CHECKSUM), "frame checksum flag %d",
                flags);
          CHECK(ZSTD_findFrameCompressedSize(frame, (size_t) clen) == (size_t) clen,
                "one frame, nothing after it");
          /* The same frame as a fresh context with the same parameters writes. */
          {
            ZSTD_CCtx *ref = reference_cctx(level, flags);
            uint8_t *rf = xmalloc((size_t) bound);
            size_t rlen = ZSTD_compress2(ref, rf, (size_t) bound, src + 17, n);
            CHECK(rlen == (size_t) clen && memcmp(rf, frame, rlen) == 0,
                  "core output differs from a fresh context, %zu kind %d level %d flags %d", n,
                  kind, level, flags);
            free(rf);
            ZSTD_freeCCtx(ref);
          }
          /* Decode with the core at an offset, with exactly the capacity, guarded. */
          guarded_t out = guarded(n + 5);
          guard_on(&out);
          int32_t d = hbcn_zstd_decompress(c.base, (int64_t) c.len, 8, clen, out.base,
                                           (int64_t) out.len, 5, (int64_t) n);
          CHECK(guard_off(&out), "core decompress wrote past its region");
          CHECK(d >= 0 && (size_t) d == n && memcmp(out.base + 5, src + 17, n) == 0,
                "core round trip %zu kind %d level %d flags %d: %d", n, kind, level, flags, d);
          /* And with the library's own one-shot decoder. */
          uint8_t *o2 = xmalloc(n);
          size_t d2 = ZSTD_decompressDCtx(dctx, o2, n, frame, (size_t) clen);
          CHECK(d2 == n && memcmp(o2, src + 17, n) == 0, "library decode of a core frame");
          free(o2);
          if (n > 0) {
            /* One byte short of the output: malformed, nothing written past the region. */
            guarded_t s1 = guarded(n - 1);
            guard_on(&s1);
            int32_t ds = hbcn_zstd_decompress(frame, clen, 0, clen, s1.base, (int64_t) n - 1, 0,
                                              (int64_t) n - 1);
            CHECK(guard_off(&s1), "short decompress wrote past its region");
            CHECK(ds == HBCN_ERR_MALFORMED, "decompress into %zu bytes: %d", n - 1, ds);
            free(s1.base);
          }
          /* One byte short of the compressed size: too small, nothing written past the region. */
          {
            guarded_t s2 = guarded((size_t) clen - 1);
            guard_on(&s2);
            int32_t cs = hbcn_zstd_compress(src, (int64_t) n + 17, 17, (int64_t) n, s2.base,
                                            clen - 1, 0, clen - 1, level, flags);
            CHECK(guard_off(&s2), "short compress wrote past its region");
            CHECK(cs == HBCN_ERR_DST_TOO_SMALL, "compress into %d bytes: %d", clen - 1, cs);
            free(s2.base);
          }
          /* A truncated frame is malformed. */
          if (clen > 1) {
            guarded_t t = guarded(n);
            guard_on(&t);
            int32_t dt = hbcn_zstd_decompress(frame, clen - 1, 0, clen - 1, t.base, (int64_t) n,
                                              0, (int64_t) n);
            CHECK(guard_off(&t), "truncated decompress wrote past its region");
            CHECK(dt == HBCN_ERR_MALFORMED, "truncated frame: %d", dt);
            free(t.base);
          }
          free(out.base);
          free(c.base);
        }
      }
      free(src);
    }
  }
  ZSTD_freeDCtx(dctx);
}

/* Frame sequences: frames one after another, skippable frames, and frames the core rejects. */
static void test_core_frame_sequences(void) {
  size_t n1 = 5000, n2 = 70000;
  uint8_t *a = xmalloc(n1);
  uint8_t *b = xmalloc(n2);
  gen(a, n1, 2);
  gen(b, n2, 1);
  size_t cap = 16 + ZSTD_compressBound(n1) + ZSTD_compressBound(n2) + 64;
  uint8_t *seq = xmalloc(cap);
  size_t pos = 0;
  /* A skippable frame with 8 bytes of content. */
  static const uint8_t skip[] = { 0x50, 0x2A, 0x4D, 0x18, 8, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8 };
  memcpy(seq, skip, sizeof(skip));
  pos += sizeof(skip);
  int32_t c1 = hbcn_zstd_compress(a, (int64_t) n1, 0, (int64_t) n1, seq, (int64_t) cap,
                                  (int64_t) pos, (int64_t) (cap - pos), 3, HBCN_ZSTD_FLAG_CHECKSUM);
  CHECK(c1 > 0, "first frame");
  pos += (size_t) c1;
  int32_t c2 = hbcn_zstd_compress(b, (int64_t) n2, 0, (int64_t) n2, seq, (int64_t) cap,
                                  (int64_t) pos, (int64_t) (cap - pos), 1, 0);
  CHECK(c2 > 0, "second frame");
  pos += (size_t) c2;
  uint8_t *out = xmalloc(n1 + n2);
  int32_t d = hbcn_zstd_decompress(seq, (int64_t) pos, 0, (int64_t) pos, out, (int64_t) (n1 + n2),
                                   0, (int64_t) (n1 + n2));
  CHECK(d >= 0 && (size_t) d == n1 + n2 && memcmp(out, a, n1) == 0 && memcmp(out + n1, b, n2) == 0,
        "skippable frame and two frames: %d", d);
  /* Too little output for the second frame. */
  d = hbcn_zstd_decompress(seq, (int64_t) pos, 0, (int64_t) pos, out, (int64_t) (n1 + n2), 0,
                           (int64_t) (n1 + n2 - 1));
  CHECK(d == HBCN_ERR_MALFORMED, "two frames into too little output: %d", d);
  /* A corrupted checksum. */
  size_t ck = sizeof(skip) + (size_t) c1 - 1;
  seq[ck] ^= 0x40;
  d = hbcn_zstd_decompress(seq, (int64_t) pos, 0, (int64_t) pos, out, (int64_t) (n1 + n2), 0,
                           (int64_t) (n1 + n2));
  CHECK(d == HBCN_ERR_MALFORMED, "bad checksum: %d", d);
  seq[ck] ^= 0x40;
  /* Trailing bytes too short for a frame header. */
  memset(seq + pos, 0, 3);
  d = hbcn_zstd_decompress(seq, (int64_t) pos + 3, 0, (int64_t) pos + 3, out,
                           (int64_t) (n1 + n2), 0, (int64_t) (n1 + n2));
  CHECK(d == HBCN_ERR_MALFORMED, "trailing bytes: %d", d);
  /* Empty input decodes to nothing. */
  d = hbcn_zstd_decompress(seq, (int64_t) pos, 0, 0, out, (int64_t) (n1 + n2), 0, 0);
  CHECK(d == 0, "empty input: %d", d);
  /* A frame that names a dictionary is rejected. */
  {
    ZSTD_CCtx *cctx = ZSTD_createCCtx();
    uint8_t dict[2048];
    gen(dict, sizeof(dict), 1);
    uint8_t *df = xmalloc(ZSTD_compressBound(n1));
    size_t dl = ZSTD_compress_usingDict(cctx, df, ZSTD_compressBound(n1), a, n1, dict,
                                        sizeof(dict), 3);
    CHECK(!ZSTD_isError(dl) && (df[4] & 3) == 0, "dictionary frame");
    /*
     * A raw content dictionary has no id: give the frame one, a four byte
     * field after the window descriptor, if any.
     */
    size_t at = 5 + ((df[4] & 0x20) ? 0 : 1);
    uint8_t *named = xmalloc(dl + 4);
    memcpy(named, df, at);
    named[4] = (uint8_t) (df[4] | 3);
    memcpy(named + at, "\x01\x02\x03\x04", 4);
    memcpy(named + at + 4, df + at, dl - at);
    d = hbcn_zstd_decompress(named, (int64_t) dl + 4, 0, (int64_t) dl + 4, out, (int64_t) n1, 0,
                             (int64_t) n1);
    CHECK(d == HBCN_ERR_MALFORMED, "dictionary frame: %d", d);
    free(named);
    free(df);
    ZSTD_freeCCtx(cctx);
  }
  free(out);
  free(seq);
  free(a);
  free(b);
}

/*
 * Calls on one thread do not depend on each other: alternate levels, flags,
 * lengths and failing calls, and compare each frame with a fresh context's.
 */
static void test_core_independence(void) {
  size_t n = 200000;
  uint8_t *src = xmalloc(n);
  gen(src, n, 2);
  int32_t bound = hbcn_zstd_max_compressed_length((int64_t) n);
  uint8_t *dst = xmalloc((size_t) bound);
  uint8_t *ref = xmalloc((size_t) bound);
  for (int i = 0; i < 300; i++) {
    int32_t level = core_levels[rnd() % (sizeof(core_levels) / sizeof(core_levels[0]))];
    if (level >= 19) {
      level = 7;
    }
    int32_t flags = (int32_t) (rnd() % 2);
    size_t len = (size_t) (rnd() % n);
    if (rnd() % 8 == 0) {
      /* A failing call in between. */
      int32_t f = hbcn_zstd_compress(src, (int64_t) n, 0, (int64_t) len, dst, bound, 0, 1, level,
                                     flags);
      CHECK(f == HBCN_ERR_DST_TOO_SMALL, "failing call: %d", f);
      continue;
    }
    int32_t c = hbcn_zstd_compress(src, (int64_t) n, 0, (int64_t) len, dst, bound, 0, bound, level,
                                   flags);
    ZSTD_CCtx *cctx = reference_cctx(level, flags);
    size_t r = ZSTD_compress2(cctx, ref, (size_t) bound, src, len);
    ZSTD_freeCCtx(cctx);
    CHECK(c > 0 && (size_t) c == r && memcmp(dst, ref, r) == 0,
          "call %d (level %d flags %d len %zu) depends on earlier calls", i, level, flags, len);
  }
  free(src);
  free(dst);
  free(ref);
}

typedef struct {
  uint64_t seed;
  long failures;
} thread_arg;

/* Each thread round trips its own inputs through the core, then exits, freeing its contexts. */
static void *thread_main(void *p) {
  thread_arg *a = (thread_arg *) p;
  uint64_t st = a->seed;
  size_t n = 30000;
  size_t cap = ZSTD_compressBound(n);
  uint8_t *src = xmalloc(n);
  uint8_t *c = xmalloc(cap);
  uint8_t *out = xmalloc(n);
  for (int i = 0; i < 200; i++) {
    st = st * 6364136223846793005ull + 1442695040888963407ull;
    size_t len = (size_t) (st >> 33) % n;
    for (size_t k = 0; k < len; k++) {
      src[k] = (uint8_t) ("abcdefgh"[(k * 7 + (st >> 40)) % 8] ^ ((k % 97) == 0 ? (st & 0xff) : 0));
    }
    int32_t level = (int32_t) ((st >> 20) % 6) + 1;
    int32_t cl = hbcn_zstd_compress(src, (int64_t) n, 0, (int64_t) len, c, (int64_t) cap, 0,
                                    (int64_t) cap, level, (int32_t) (st & 1));
    int32_t dl = cl > 0 ? hbcn_zstd_decompress(c, cl, 0, cl, out, (int64_t) n, 0, (int64_t) len)
                        : -100;
    if (dl < 0 || (size_t) dl != len || memcmp(out, src, len) != 0) {
      a->failures++;
    }
  }
  free(src);
  free(c);
  free(out);
  return NULL;
}

/* Threads that come and go, several at once; LeakSanitizer checks their contexts are freed. */
static void test_core_threads(void) {
  enum { NTHREADS = 8, ROUNDS = 4 };
  for (int round = 0; round < ROUNDS; round++) {
    pthread_t t[NTHREADS];
    thread_arg args[NTHREADS];
    for (int i = 0; i < NTHREADS; i++) {
      args[i].seed = rnd();
      args[i].failures = 0;
      CHECK(pthread_create(&t[i], NULL, thread_main, &args[i]) == 0, "pthread_create");
    }
    for (int i = 0; i < NTHREADS; i++) {
      pthread_join(t[i], NULL);
      CHECK(args[i].failures == 0, "thread %d round %d: %ld failures", i, round,
            args[i].failures);
    }
  }
}

/* One compression and decompression through the core on the calling thread. Returns 1 if both work. */
static int core_round_trip(void) {
  uint8_t src[4096];
  uint8_t c[4096 + 512];
  uint8_t out[4096];
  for (size_t i = 0; i < sizeof(src); i++) {
    src[i] = (uint8_t) "unload "[i % 7];
  }
  int32_t cl = hbcn_zstd_compress(src, sizeof(src), 0, sizeof(src), c, sizeof(c), 0, sizeof(c), 3,
                                  0);
  if (cl <= 0) {
    return 0;
  }
  int32_t dl = hbcn_zstd_decompress(c, cl, 0, cl, out, sizeof(out), 0, sizeof(out));
  return dl == (int32_t) sizeof(src) && memcmp(src, out, sizeof(src)) == 0;
}

/* Steps a worker of test_core_unload runs; the main thread sets phase to let it go on. */
typedef struct {
  int mode;
  int ok;
  int64_t live_after_first;
  int64_t live_after_unload;
  int phase;
  pthread_mutex_t lock;
  pthread_cond_t cond;
} unload_arg;

enum { UNLOAD_THEN_CALL, UNLOAD_THEN_EXIT, CALL_AFTER_OTHER_UNLOADS };

static void unload_wait_phase(unload_arg *a, int phase) {
  pthread_mutex_lock(&a->lock);
  while (a->phase < phase) {
    pthread_cond_wait(&a->cond, &a->lock);
  }
  pthread_mutex_unlock(&a->lock);
}

static void unload_set_phase(unload_arg *a, int phase) {
  pthread_mutex_lock(&a->lock);
  a->phase = phase;
  pthread_cond_broadcast(&a->cond);
  pthread_mutex_unlock(&a->lock);
}

static void *unload_main(void *p) {
  unload_arg *a = (unload_arg *) p;
  a->ok = core_round_trip();
  a->live_after_first = hbcn_zstd_live_contexts();
  switch (a->mode) {
    case UNLOAD_THEN_CALL:
      hbcn_zstd_unload();
      a->live_after_unload = hbcn_zstd_live_contexts();
      a->ok = a->ok && core_round_trip();
      break;
    case UNLOAD_THEN_EXIT:
      hbcn_zstd_unload();
      a->live_after_unload = hbcn_zstd_live_contexts();
      break;
    default:
      unload_set_phase(a, 1);
      unload_wait_phase(a, 2);
      a->ok = a->ok && core_round_trip();
      break;
  }
  return NULL;
}

static void unload_init(unload_arg *a, int mode) {
  memset(a, 0, sizeof(*a));
  a->mode = mode;
  pthread_mutex_init(&a->lock, NULL);
  pthread_cond_init(&a->cond, NULL);
}

static void unload_destroy(unload_arg *a) {
  pthread_mutex_destroy(&a->lock);
  pthread_cond_destroy(&a->cond);
}

/*
 * hbcn_zstd_unload: idempotent and harmless before any context exists; frees
 * the calling thread's contexts; the next call creates the key and contexts
 * again, and a thread's exit after the unload frees exactly what it holds then
 * (LeakSanitizer and AddressSanitizer check that nothing leaks and nothing is
 * freed twice). Runs first, before any other test creates a context.
 */
static void test_core_unload(void) {
  CHECK(hbcn_zstd_live_contexts() == 0, "contexts before any call: %lld",
        (long long) hbcn_zstd_live_contexts());
  hbcn_zstd_unload();
  hbcn_zstd_unload();
  CHECK(hbcn_zstd_live_contexts() == 0, "contexts after unload without a key");

  /* Contexts created, unloaded on the same thread, created again, freed at thread exit. */
  unload_arg a;
  pthread_t t;
  unload_init(&a, UNLOAD_THEN_CALL);
  CHECK(pthread_create(&t, NULL, unload_main, &a) == 0, "pthread_create");
  pthread_join(t, NULL);
  CHECK(a.ok, "round trips around an unload failed");
  CHECK(a.live_after_first == 1 && a.live_after_unload == 0,
        "unload on the thread: live %lld then %lld, expected 1 then 0",
        (long long) a.live_after_first, (long long) a.live_after_unload);
  CHECK(hbcn_zstd_live_contexts() == 0,
        "contexts created after an unload were not freed at thread exit: %lld",
        (long long) hbcn_zstd_live_contexts());
  unload_destroy(&a);

  /* Unloaded on the thread, which then exits: nothing is left and nothing is freed twice. */
  unload_init(&a, UNLOAD_THEN_EXIT);
  CHECK(pthread_create(&t, NULL, unload_main, &a) == 0, "pthread_create");
  pthread_join(t, NULL);
  CHECK(a.ok && a.live_after_first == 1 && a.live_after_unload == 0,
        "unload then exit: ok %d, live %lld then %lld", a.ok, (long long) a.live_after_first,
        (long long) a.live_after_unload);
  CHECK(hbcn_zstd_live_contexts() == 0, "contexts left after unload and exit");
  unload_destroy(&a);

  /*
   * Another thread unloads while this one holds contexts: they stay allocated,
   * the next call registers them under the new key, and the thread's exit frees
   * them.
   */
  unload_init(&a, CALL_AFTER_OTHER_UNLOADS);
  CHECK(pthread_create(&t, NULL, unload_main, &a) == 0, "pthread_create");
  unload_wait_phase(&a, 1);
  hbcn_zstd_unload();
  CHECK(hbcn_zstd_live_contexts() == 1, "another thread's contexts after unload: %lld",
        (long long) hbcn_zstd_live_contexts());
  unload_set_phase(&a, 2);
  pthread_join(t, NULL);
  CHECK(a.ok, "round trips on a thread around another thread's unload failed");
  CHECK(hbcn_zstd_live_contexts() == 0,
        "contexts registered again after an unload were not freed at thread exit: %lld",
        (long long) hbcn_zstd_live_contexts());
  unload_destroy(&a);

  /* The calling thread: created again after the unloads, kept until it exits. */
  CHECK(core_round_trip(), "round trip on the main thread after unloads failed");
  CHECK(hbcn_zstd_live_contexts() == 1, "main thread contexts: %lld",
        (long long) hbcn_zstd_live_contexts());
  hbcn_zstd_unload();
  CHECK(hbcn_zstd_live_contexts() == 0, "main thread contexts after unload");
}

int main(int argc, char **argv) {
  long mutations = argc > 1 ? atol(argv[1]) : 200000;
  test_core_unload();
  test_round_trips();
  test_core_rejections();
  test_core_round_trips();
  test_core_frame_sequences();
  test_core_independence();
  test_core_threads();
  test_mutations(mutations);
  printf("test_zstd: %ld checks, %ld failures\n", checks, failures);
  return failures == 0 ? 0 : 1;
}
