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
 * Tests of the Snappy block decoder.
 *
 * The oracle is a port of HBase's Java Snappy decoder (its checked element
 * routine, without the fast paths): every block is decoded by both, which must
 * agree on the status and, on success, on every output byte. Blocks come from
 * a generator of valid streams that uses every element kind and encoding,
 * including the non-canonical ones the format allows, and from mutations of
 * them.
 *
 * Every decode runs in guarded memory: the input ends where an inaccessible
 * page starts, and so does the output region (its capacity, or the declared
 * length when the capacity is larger), so a read or write past either end
 * faults in any build; bytes before both regions, and between the declared
 * length and the capacity, hold a canary that is checked after the call, and
 * are poisoned under AddressSanitizer for the call's duration.
 *
 * With HBCN_SNAPPY_TEST_BINDING defined, also tests the region entry points
 * of the C core over the encoder and decoder: argument validation, status
 * codes, writes only within the destination region, and calls from many
 * threads at once.
 *
 *   test_snappy [mutations]   (default 200000)
 */
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#include "hbcn_snappy_block.h"
#ifdef HBCN_SNAPPY_TEST_BINDING
#  include <pthread.h>

#  include "hbcn_snappy.h"
#endif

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
/* Canary bytes checked before each region. */
#define PRE 64

static long checks;
static long failures;

#define CHECK(cond, ...)                                                                           \
  do {                                                                                             \
    checks++;                                                                                      \
    if (!(cond)) {                                                                                 \
      failures++;                                                                                  \
      if (failures <= 50) {                                                                        \
        fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__);                                       \
        fprintf(stderr, __VA_ARGS__);                                                              \
        fputc('\n', stderr);                                                                       \
      }                                                                                            \
    }                                                                                              \
  } while (0)

static uint64_t rng_state = 0x9E3779B97F4A7C15ULL;

static uint64_t next_random(void) {
  /* xorshift64* */
  rng_state ^= rng_state >> 12;
  rng_state ^= rng_state << 25;
  rng_state ^= rng_state >> 27;
  return rng_state * 0x2545F4914F6CDD1DULL;
}

static size_t below(size_t n) {
  return n == 0 ? 0 : (size_t) (next_random() % n);
}

static void *xmalloc(size_t n) {
  void *p = malloc(n > 0 ? n : 1);
  if (p == NULL) {
    fprintf(stderr, "out of memory\n");
    exit(2);
  }
  return p;
}

/* ---- Oracle: the Java decoder's rules, element by element, every byte checked ---- */

static int32_t oracle_decompress(const uint8_t *in, size_t n, uint8_t *out, size_t cap) {
  size_t ip = 0;
  int32_t expected = 0;
  for (int shift = 0;; shift += 7) {
    if (ip >= n) {
      return HBCN_SNAPPY_MALFORMED; /* Input is truncated */
    }
    int32_t b = (int8_t) in[ip++];
    if (shift == 28 && (b & 0xf0) != 0) {
      return HBCN_SNAPPY_MALFORMED; /* compressed length does not fit in 32 bits */
    }
    expected = (int32_t) ((uint32_t) expected | ((uint32_t) (b & 0x7f) << shift));
    if ((b & 0x80) == 0) {
      break;
    }
  }
  if (expected < 0) {
    return HBCN_SNAPPY_MALFORMED;
  }
  if ((size_t) expected > cap) {
    return HBCN_SNAPPY_DST_TOO_SMALL;
  }
  const size_t limit = (size_t) expected;
  size_t op = 0;
  while (ip < n) {
    int tag = in[ip++];
    int kind = tag & 3;
    if (kind == 0) {
      int64_t length = (tag >> 2) + 1;
      if (length > 60) {
        size_t extra = (size_t) (length - 60);
        if (n - ip < extra) {
          return HBCN_SNAPPY_MALFORMED;
        }
        int32_t value = in[ip];
        for (size_t i = 1; i < extra; i++) {
          value = (int32_t) ((uint32_t) value | ((uint32_t) in[ip + i] << (i * 8)));
        }
        ip += extra;
        length = (int32_t) ((uint32_t) value + 1);
        if (length <= 0) {
          return HBCN_SNAPPY_MALFORMED;
        }
      }
      if ((size_t) length > n - ip || (size_t) length > limit - op) {
        return HBCN_SNAPPY_MALFORMED;
      }
      for (int64_t i = 0; i < length; i++) {
        out[op++] = in[ip++];
      }
      continue;
    }
    int64_t length;
    int64_t offset;
    if (kind == 1) {
      if (ip >= n) {
        return HBCN_SNAPPY_MALFORMED;
      }
      length = ((tag >> 2) & 7) + 4;
      offset = ((tag & 0xE0) << 3) | in[ip++];
    } else if (kind == 2) {
      if (n - ip < 2) {
        return HBCN_SNAPPY_MALFORMED;
      }
      length = (tag >> 2) + 1;
      offset = in[ip] | (in[ip + 1] << 8);
      ip += 2;
    } else {
      if (n - ip < 4) {
        return HBCN_SNAPPY_MALFORMED;
      }
      length = (tag >> 2) + 1;
      offset = (int32_t) ((uint32_t) in[ip] | (uint32_t) in[ip + 1] << 8
                          | (uint32_t) in[ip + 2] << 16 | (uint32_t) in[ip + 3] << 24);
      ip += 4;
    }
    if (offset <= 0 || (size_t) offset > op || (size_t) length > limit - op) {
      return HBCN_SNAPPY_MALFORMED;
    }
    for (int64_t i = 0; i < length; i++, op++) {
      out[op] = out[op - (size_t) offset];
    }
  }
  return op == limit ? expected : HBCN_SNAPPY_MALFORMED;
}

/* ---- Guarded memory ---- */

/*
 * A mapping of whole pages followed by an inaccessible page. A region of n
 * bytes placed at its tail ends exactly where the inaccessible page starts.
 */
typedef struct {
  uint8_t *data;
  size_t size;
} guarded;

static guarded guarded_new(size_t size) {
  const size_t page = (size_t) sysconf(_SC_PAGESIZE);
  const size_t data = (size + PRE + page - 1) / page * page;
  uint8_t *m = mmap(NULL, data + page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
  if (m == MAP_FAILED || mprotect(m + data, page, PROT_NONE) != 0) {
    fprintf(stderr, "mmap failed\n");
    exit(2);
  }
  guarded g = { m, data };
  return g;
}

static uint8_t *tail(guarded *g, size_t n) {
  if (n + PRE > g->size) {
    fprintf(stderr, "guarded region too small\n");
    exit(2);
  }
  return g->data + g->size - n;
}

static guarded gin;
static guarded gout;
static uint8_t *expect_buf;

/*
 * Decodes block[0, n) with the decoder, from input that ends at a guard page,
 * into a region of cap bytes that ends at a guard page (or, when the block
 * declares less, whose declared part does). Checks the canaries before both
 * regions and between the declared length and the capacity. Returns the
 * status; the output is at *out.
 */
static int32_t guarded_decode(const uint8_t *block, size_t n, size_t cap, uint8_t **out) {
  uint8_t *in = tail(&gin, n);
  memcpy(in, block, n);
  int64_t declared = hbcn_snappy_uncompressed_length(block, n);
  /* The output's guard page follows the declared bytes when they fit, else the capacity. */
  size_t end = declared >= 0 && (size_t) declared <= cap ? (size_t) declared : cap;
  uint8_t *dst = tail(&gout, end);
  memset(in - PRE, CANARY, PRE);
  memset(dst - PRE, CANARY, PRE);
  POISON(in - PRE, PRE);
  POISON(dst - PRE, PRE);
  /*
   * When the declared length is valid and fits, the guard page follows it, so
   * any write past it faults. Otherwise the decoder may not write at all: the
   * whole output holds the canary and is poisoned until it returns.
   */
  const int no_writes = declared < 0 || (size_t) declared > cap;
  if (no_writes) {
    memset(dst, CANARY, end);
    POISON(dst, end);
  }
  int32_t rc = hbcn_snappy_block_decompress(in, n, dst, cap);
  UNPOISON(in - PRE, PRE);
  UNPOISON(dst - PRE, PRE + (no_writes ? end : 0));
  for (size_t i = 0; i < PRE; i++) {
    if ((in - PRE)[i] != CANARY || (dst - PRE)[i] != CANARY) {
      CHECK(0, "canary before a region changed");
      break;
    }
  }
  if (no_writes) {
    for (size_t i = 0; i < end; i++) {
      if (dst[i] != CANARY) {
        CHECK(0, "output written although the header is invalid or too large");
        break;
      }
    }
  }
  *out = dst;
  return rc;
}

/*
 * Decodes with both decoders (the decoder guarded, cap bytes of output) and
 * checks that they agree. Returns the status.
 */
static int32_t differential(const uint8_t *block, size_t n, size_t cap, const char *what) {
  uint8_t *dst;
  int32_t want = oracle_decompress(block, n, expect_buf, cap);
  int32_t rc = guarded_decode(block, n, cap, &dst);
  CHECK(rc == want, "%s: status %d, oracle %d (n %zu cap %zu)", what, rc, want, n, cap);
  if (rc == want && rc > 0) {
    CHECK(memcmp(dst, expect_buf, (size_t) rc) == 0, "%s: output differs (n %zu)", what, n);
  }
  return rc;
}

/* ---- Valid stream generator ---- */

typedef struct {
  uint8_t *comp;
  size_t clen;
  size_t ccap;
  uint8_t *plain;
  size_t plen;
  size_t pcap;
} stream;

static void put(stream *s, uint8_t b) {
  if (s->clen == s->ccap) {
    s->ccap = s->ccap * 2 + 64;
    s->comp = realloc(s->comp, s->ccap);
    if (s->comp == NULL) {
      exit(2);
    }
  }
  s->comp[s->clen++] = b;
}

static void grow_plain(stream *s, size_t more) {
  if (s->plen + more > s->pcap) {
    s->pcap = (s->plen + more) * 2;
    s->plain = realloc(s->plain, s->pcap);
    if (s->plain == NULL) {
      exit(2);
    }
  }
}

/*
 * Literal of len bytes, with the length in the tag, or in extra bytes: at least
 * the given number (1 to 4), more when the length needs them.
 */
static void put_literal(stream *s, size_t len, int extra, int fill) {
  if (extra == 0 && len <= 60) {
    put(s, (uint8_t) ((len - 1) << 2));
  } else {
    int need = len - 1 < 256 ? 1 : len - 1 < 65536 ? 2 : len - 1 < (1u << 24) ? 3 : 4;
    if (extra < need) {
      extra = need;
    }
    put(s, (uint8_t) ((59 + extra) << 2));
    for (int i = 0; i < extra; i++) {
      put(s, (uint8_t) ((len - 1) >> (8 * i)));
    }
  }
  grow_plain(s, len);
  for (size_t i = 0; i < len; i++) {
    uint8_t b = fill == 0 ? (uint8_t) next_random() : fill == 1 ? (uint8_t) (i % 7) : 0;
    put(s, b);
    s->plain[s->plen++] = b;
  }
}

/* Copy of len bytes at off; kind 1, 2 or 4 (offset bytes), valid for the arguments. */
static void put_copy(stream *s, size_t off, size_t len, int kind) {
  if (kind == 1) {
    put(s, (uint8_t) (1 | ((len - 4) << 2) | ((off >> 8) << 5)));
    put(s, (uint8_t) off);
  } else if (kind == 2) {
    put(s, (uint8_t) (2 | ((len - 1) << 2)));
    put(s, (uint8_t) off);
    put(s, (uint8_t) (off >> 8));
  } else {
    put(s, (uint8_t) (3 | ((len - 1) << 2)));
    for (int i = 0; i < 4; i++) {
      put(s, (uint8_t) (off >> (8 * i)));
    }
  }
  grow_plain(s, len);
  for (size_t i = 0; i < len; i++, s->plen++) {
    s->plain[s->plen] = s->plain[s->plen - off];
  }
}

/* A random valid element; a literal when nothing is decoded yet. */
static void put_random_element(stream *s) {
  if (s->plen == 0 || below(3) == 0) {
    size_t r = below(100);
    size_t len = r < 60 ? 1 + below(16) : r < 85 ? 17 + below(44) : r < 97 ? 61 + below(300)
                                                                           : 1 + below(70000);
    put_literal(s, len, below(8) == 0 ? 1 + (int) below(4) : 0, (int) below(3));
    return;
  }
  size_t r = below(100);
  size_t hist = s->plen;
  size_t off = r < 30 ? 1 + below(20) : r < 70 ? 1 + below(2048) : 1 + below(70000);
  if (off > hist) {
    off = 1 + below(hist);
  }
  int kind = off < 2048 && below(2) == 0 ? 1 : off <= 65535 && below(8) != 0 ? 2 : 4;
  size_t len = kind == 1 ? 4 + below(8) : 1 + below(64);
  put_copy(s, off, len, kind);
}

/* Header (the length of plain) followed by the elements in body. */
static size_t finish(const stream *s, uint8_t *block) {
  size_t n = 0;
  uint32_t v = (uint32_t) s->plen;
  while (v >= 0x80) {
    block[n++] = (uint8_t) (v | 0x80);
    v >>= 7;
  }
  block[n++] = (uint8_t) v;
  memcpy(block + n, s->comp, s->clen);
  return n + s->clen;
}

static void reset(stream *s) {
  s->clen = 0;
  s->plen = 0;
}

/* ---- Tests ---- */

static uint8_t *block;
static uint8_t *scratch;
#define MAX_BLOCK (1u << 20)

static void decode_vector(const uint8_t *v, size_t n, size_t cap, int32_t want, const char *what) {
  int32_t rc = differential(v, n, cap, what);
  CHECK(rc == want, "%s: status %d, want %d", what, rc, want);
}

static void test_header(void) {
  static const uint8_t empty[1] = { 0 };
  decode_vector(empty, 0, 0, HBCN_SNAPPY_MALFORMED, "no header");
  decode_vector(empty, 1, 0, 0, "empty block");
  decode_vector(empty, 1, 100, 0, "empty block, larger capacity");
  static const uint8_t one[] = { 1, 0, 'x' };
  decode_vector(one, 3, 1, 1, "one literal byte");
  decode_vector(one, 3, 0, HBCN_SNAPPY_DST_TOO_SMALL, "one byte, no room");
  decode_vector(one, 2, 1, HBCN_SNAPPY_MALFORMED, "literal truncated");
  static const uint8_t cont[] = { 0x80 };
  decode_vector(cont, 1, 10, HBCN_SNAPPY_MALFORMED, "header truncated");
  /* Five byte lengths: the fifth byte gives bits 28 to 31 and may have no other bit set. */
  static const uint8_t max[] = { 0xFF, 0xFF, 0xFF, 0xFF, 0x07 };
  CHECK(hbcn_snappy_uncompressed_length(max, 5) == INT32_MAX, "INT32_MAX length");
  decode_vector(max, 5, 1000, HBCN_SNAPPY_DST_TOO_SMALL, "INT32_MAX declared");
  static const uint8_t neg[] = { 0x80, 0x80, 0x80, 0x80, 0x08 };
  CHECK(hbcn_snappy_uncompressed_length(neg, 5) == HBCN_SNAPPY_MALFORMED, "2^31 length");
  decode_vector(neg, 5, 1000, HBCN_SNAPPY_MALFORMED, "length 2^31");
  static const uint8_t hi[] = { 0x80, 0x80, 0x80, 0x80, 0x80, 0x00 };
  decode_vector(hi, 6, 1000, HBCN_SNAPPY_MALFORMED, "fifth length byte continues");
  /* Every fifth byte: 0x00 to 0x07 declare 2^28 times it, 0x08 to 0x0F are negative ints, and
   * above 0x0F the length does not fit 32 bits. */
  for (unsigned fifth = 0; fifth < 256; fifth++) {
    uint8_t v[5] = { 0x80, 0x80, 0x80, 0x80, (uint8_t) fifth };
    const int64_t want = fifth < 8 ? (int64_t) fifth << 28 : HBCN_SNAPPY_MALFORMED;
    CHECK(hbcn_snappy_uncompressed_length(v, 5) == want, "fifth length byte 0x%02x", fifth);
    decode_vector(v, 5, 0, fifth == 0 ? 0 : fifth < 8 ? HBCN_SNAPPY_DST_TOO_SMALL
                                                     : HBCN_SNAPPY_MALFORMED,
                  "fifth length byte");
    v[0] = v[1] = v[2] = v[3] = 0xFF;
    CHECK(hbcn_snappy_uncompressed_length(v, 5)
              == (fifth < 8 ? (int64_t) ((fifth << 28) | 0x0FFFFFFF) : HBCN_SNAPPY_MALFORMED),
          "fifth length byte 0x%02x after 0xFF", fifth);
  }
  static const uint8_t nonmin[] = { 0x81, 0x00, 0x00, 'y' };
  decode_vector(nonmin, 4, 1, 1, "non-minimal length encoding");
  /* Elements past the declared length, and fewer than declared. */
  static const uint8_t over[] = { 1, 4, 'a', 'b' };
  decode_vector(over, 4, 10, HBCN_SNAPPY_MALFORMED, "literal past the declared length");
  static const uint8_t under[] = { 3, 4, 'a', 'b' };
  decode_vector(under, 4, 10, HBCN_SNAPPY_MALFORMED, "fewer bytes than declared");
  /* Offsets: 0, beyond the output, negative four byte offset. */
  static const uint8_t off0[] = { 5, 0, 'a', 0x01, 0x00 };
  decode_vector(off0, 5, 5, HBCN_SNAPPY_MALFORMED, "offset 0");
  static const uint8_t off2[] = { 5, 0, 'a', 0x01, 0x02 };
  decode_vector(off2, 5, 5, HBCN_SNAPPY_MALFORMED, "offset past the start");
  static const uint8_t off1[] = { 5, 0, 'a', 0x01, 0x01 };
  decode_vector(off1, 5, 5, 5, "offset 1, overlapping");
  static const uint8_t c4neg[] = { 2, 0, 'a', 0x03, 0xFF, 0xFF, 0xFF, 0xFF };
  decode_vector(c4neg, 8, 2, HBCN_SNAPPY_MALFORMED, "negative four byte offset");
  static const uint8_t c4[] = { 2, 0, 'a', 0x03, 0x01, 0x00, 0x00, 0x00 };
  decode_vector(c4, 8, 2, 2, "four byte offset");
  /* Literal lengths in extra bytes: 0xFFFFFFFF + 1 and 0x7FFFFFFF + 1 are not positive ints. */
  static const uint8_t l4a[] = { 1, 0xFC, 0xFF, 0xFF, 0xFF, 0xFF, 'x' };
  decode_vector(l4a, 7, 1, HBCN_SNAPPY_MALFORMED, "literal length 2^32");
  static const uint8_t l4b[] = { 1, 0xFC, 0xFF, 0xFF, 0xFF, 0x7F, 'x' };
  decode_vector(l4b, 7, 1, HBCN_SNAPPY_MALFORMED, "literal length 2^31");
  static const uint8_t l4c[] = { 1, 0xFC, 0x00, 0x00, 0x00, 0x00, 'x' };
  decode_vector(l4c, 7, 1, 1, "literal length 1 in four extra bytes");
  static const uint8_t l1t[] = { 1, 0xF0 };
  decode_vector(l1t, 2, 1, HBCN_SNAPPY_MALFORMED, "literal length byte missing");
}

/* Generated blocks of random sizes, decoded into exact and larger capacities. */
static void test_round_trips(void) {
  stream s = { 0 };
  for (int round = 0; round < 3000; round++) {
    reset(&s);
    size_t target = round < 1000 ? below(300) : round < 2900 ? below(20000) : below(300000);
    while (s.plen < target) {
      put_random_element(&s);
    }
    if (s.plen + 16 > MAX_BLOCK || s.clen + 16 > MAX_BLOCK) {
      continue;
    }
    size_t n = finish(&s, block);
    int32_t rc = differential(block, n, s.plen, "round trip");
    CHECK(rc == (int32_t) s.plen, "round trip: status %d for %zu bytes", rc, s.plen);
    uint8_t *dst;
    rc = guarded_decode(block, n, s.plen, &dst);
    CHECK(rc == (int32_t) s.plen && memcmp(dst, s.plain, s.plen) == 0, "round trip content");
    size_t cap = s.plen + 1 + below(100);
    rc = differential(block, n, cap, "round trip, larger capacity");
    CHECK(rc == (int32_t) s.plen, "larger capacity: status %d", rc);
    if (s.plen > 0) {
      rc = differential(block, n, s.plen - 1, "capacity one short");
      CHECK(rc == HBCN_SNAPPY_DST_TOO_SMALL, "capacity one short: status %d", rc);
    }
  }
  free(s.comp);
  free(s.plain);
}

/*
 * Elements taking tail_len input bytes (one less when a single byte would
 * remain): one literal (style 0), one byte offset copies (style 1), or two
 * byte offset copies of up to 64 bytes (style 2), so that the output after
 * them is shorter than, longer than or much longer than the input.
 */
static void put_tail(stream *s, size_t tail_len, int style) {
  size_t left = tail_len;
  if (style == 0) {
    if (left >= 2) {
      put_literal(s, left - 1, 0, 0);
    }
    return;
  }
  while (left >= 2) {
    if (style == 1 || left < 3) {
      size_t h = s->plen < 2047 ? s->plen : 2047;
      put_copy(s, 1 + below(h), 4 + below(8), 1);
      left -= 2;
    } else {
      size_t h = s->plen < 65535 ? s->plen : 65535;
      put_copy(s, 1 + below(h), 1 + below(64), 2);
      left -= 3;
    }
  }
}

/*
 * The fast loop's margins: an element of each kind placed so that it starts
 * every distance from 0 to 90 bytes before the end of the input and of the
 * output (one byte inside, at and past FAST_IN = 66 and FAST_OUT = 64), and
 * at every history from 1 to 40 bytes (FAST_HIST = 16), each block also
 * truncated at every length.
 */
static void test_margins(void) {
  stream s = { 0 };
  for (int kindsel = 0; kindsel < 10; kindsel++) {
    for (size_t hist = 1; hist <= 40; hist++) {
      for (size_t tail_len = 0; tail_len <= 90; tail_len++) {
        for (int style = 0; style < 3; style++) {
          reset(&s);
          put_literal(&s, hist, 0, (int) (hist % 3));
          switch (kindsel) {
            case 0: put_literal(&s, 1 + tail_len % 16, 0, 0); break;
            case 1: put_literal(&s, 17 + tail_len % 44, 0, 0); break;
            case 2: put_literal(&s, 1 + tail_len % 60, 1, 0); break;
            case 3: put_copy(&s, 1 + (tail_len % hist), 4 + tail_len % 8, 1); break;
            case 4: put_copy(&s, 1 + (tail_len % hist), 1 + tail_len % 64, 2); break;
            case 5: put_copy(&s, hist, 64, 2); break;
            case 6: put_copy(&s, 1 + (tail_len % hist), 1 + tail_len % 64, 4); break;
            case 7: put_copy(&s, hist < 16 ? hist : 16, 17 + tail_len % 48, 2); break;
            case 8: put_literal(&s, 61 + tail_len, 0, 0); break;
            default: put_copy(&s, 1, 64, 2); break;
          }
          put_tail(&s, tail_len, style);
          size_t n = finish(&s, block);
          int32_t rc = differential(block, n, s.plen, "margin");
          CHECK(rc == (int32_t) s.plen, "margin: status %d, kind %d hist %zu tail %zu style %d", rc,
                kindsel, hist, tail_len, style);
          if (hist % 8 == 0 || (hist >= 15 && hist <= 17)) {
            for (size_t cut = n > 100 ? n - 100 : 0; cut < n; cut++) {
              differential(block, cut, s.plen, "margin, truncated");
            }
          }
        }
      }
    }
  }
  free(s.comp);
  free(s.plain);
}

/* Copies at every offset from 1 to 40 and length from 1 to 64, with and without room after. */
static void test_overlap(void) {
  stream s = { 0 };
  for (size_t off = 1; off <= 40; off++) {
    for (size_t len = 1; len <= 64; len++) {
      for (int after = 0; after < 3; after++) {
        reset(&s);
        put_literal(&s, off + below(3), 0, 0);
        put_copy(&s, off, len, len >= 4 && len <= 11 && after == 0 ? 1 : 2);
        if (after == 1) {
          put_literal(&s, 80, 0, 0);
        } else if (after == 2) {
          put_copy(&s, 1 + below(s.plen), 64, 2);
          put_literal(&s, 70, 0, 2);
        }
        size_t n = finish(&s, block);
        int32_t rc = differential(block, n, s.plen, "overlap");
        CHECK(rc == (int32_t) s.plen, "overlap off %zu len %zu", off, len);
        uint8_t *dst;
        rc = guarded_decode(block, n, s.plen, &dst);
        CHECK(rc == (int32_t) s.plen && memcmp(dst, s.plain, s.plen) == 0,
              "overlap content off %zu len %zu", off, len);
      }
    }
  }
  free(s.comp);
  free(s.plain);
}

/* Mutated blocks: the decoder must agree with the oracle on every one. */
static void test_mutations(long count) {
  stream s = { 0 };
  long decoded = 0;
  size_t n = 0;
  size_t plen = 0;
  for (long i = 0; i < count; i++) {
    if (i % 64 == 0) {
      reset(&s);
      size_t target = below(4) == 0 ? below(70000) : below(2000);
      while (s.plen < target) {
        put_random_element(&s);
      }
      n = finish(&s, block);
      plen = s.plen;
    }
    memcpy(scratch, block, n);
    size_t m = n;
    int edits = 1 + (int) below(4);
    for (int e = 0; e < edits; e++) {
      size_t at = below(m + 1);
      switch (below(8)) {
        case 0: if (m > 0) scratch[below(m)] ^= (uint8_t) (1u << below(8)); break;
        case 1: if (m > 0) scratch[below(m)] = (uint8_t) next_random(); break;
        case 2: m = below(m + 1); break; /* truncate */
        case 3: /* delete a byte */
          if (m > 0 && at < m) {
            memmove(scratch + at, scratch + at + 1, m - at - 1);
            m--;
          }
          break;
        case 4: /* insert a byte */
          if (m < MAX_BLOCK) {
            memmove(scratch + at + 1, scratch + at, m - at);
            scratch[at] = (uint8_t) next_random();
            m++;
          }
          break;
        case 5: if (m > 0) scratch[0] = (uint8_t) next_random(); break; /* header */
        case 6: if (m > 1) scratch[below(m)] |= 3; break; /* make a tag a copy-4 */
        default: if (m > 2) scratch[below(m)] &= 0xFC; break; /* make a tag a literal */
      }
    }
    size_t cap = below(4) == 0 ? plen + below(70) : plen;
    if (differential(scratch, m, cap, "mutation") >= 0) {
      decoded++;
    }
  }
  printf("mutations: %ld blocks, %ld decoded without error\n", count, decoded);
  free(s.comp);
  free(s.plain);
}

/* ---- Encoder ---- */

static hbcn_snappy_cstate cstate;

/*
 * Fills p with n bytes of a kind: random, text-like, runs, zeros, a period of
 * per bytes, or random with short repeats.
 */
static void fill_kind(uint8_t *p, size_t n, int kind, size_t per) {
  static const char *words[] = { "row", "family", "qualifier", "value", "0001", "timestamp",
                                 "\x00\x00\x00", "put", "hbase" };
  size_t i = 0;
  switch (kind) {
    case 0:
      for (; i < n; i++) {
        p[i] = (uint8_t) next_random();
      }
      break;
    case 1:
      while (i < n) {
        const char *w = words[below(9)];
        size_t l = strlen(w) > 0 ? strlen(w) : 3;
        for (size_t k = 0; k < l && i < n; k++) {
          p[i++] = (uint8_t) w[k];
        }
        if (below(4) == 0 && i < n) {
          p[i++] = (uint8_t) next_random();
        }
      }
      break;
    case 2:
      while (i < n) {
        uint8_t b = (uint8_t) below(4);
        for (size_t k = below(300); k > 0 && i < n; k--) {
          p[i++] = b;
        }
      }
      break;
    case 3:
      memset(p, 0, n);
      break;
    case 5:
      /*
       * Random bytes with short repeats (4 to 20 bytes) from offsets anywhere
       * in the last 64 KiB, often next to the 1 byte offset form's limit 2048.
       */
      while (i < n) {
        for (size_t k = 1 + below(12); k > 0 && i < n; k--) {
          p[i++] = (uint8_t) next_random();
        }
        if (i < 8) {
          continue;
        }
        const size_t most = i < 65535 ? i : 65535;
        size_t off;
        switch (below(3)) {
          case 0:
            off = 1 + below(most);
            break;
          case 1:
            off = 2040 + below(17);
            break;
          default:
            off = 1 + below(most < 64 ? most : 64);
            break;
        }
        if (off > most) {
          off = most;
        }
        for (size_t k = 4 + below(17); k > 0 && i < n; k--, i++) {
          p[i] = p[i - off];
        }
      }
      break;
    default:
      for (; i < n; i++) {
        p[i] = i < per ? (uint8_t) next_random() : p[i - per];
      }
      if (n > 0 && below(2) == 0) {
        p[below(n)] ^= 1; /* one difference */
      }
      break;
  }
}

/*
 * Compresses n bytes of input ending at a guard page into exactly the bound,
 * also ending at a guard page, and checks: the output fits, the decoder and
 * the oracle read it back, the encoder's output does not depend on earlier
 * calls, and one byte less than the bound is refused without a write.
 */
static void compress_check(const uint8_t *data, size_t n, const char *what) {
  const size_t bound = hbcn_snappy_max_compressed_length(n);
  uint8_t *in = tail(&gin, n);
  memcpy(in, data, n);
  uint8_t *out = tail(&gout, bound);
  memset(in - PRE, CANARY, PRE);
  memset(out - PRE, CANARY, PRE);
  POISON(in - PRE, PRE);
  POISON(out - PRE, PRE);
  int32_t c = hbcn_snappy_block_compress(&cstate, in, n, out, bound);
  UNPOISON(in - PRE, PRE);
  UNPOISON(out - PRE, PRE);
  for (size_t i = 0; i < PRE; i++) {
    if ((in - PRE)[i] != CANARY || (out - PRE)[i] != CANARY) {
      CHECK(0, "%s: canary before a region changed", what);
      break;
    }
  }
  CHECK(c > 0 && (size_t) c <= bound, "%s: compress status %d for %zu bytes", what, c, n);
  if (c <= 0) {
    return;
  }
  memcpy(scratch, out, (size_t) c);
  /* Both decoders read it back (the oracle's output is in expect_buf). */
  int32_t d = differential(scratch, (size_t) c, n, what);
  CHECK(d == (int32_t) n && memcmp(expect_buf, data, n) == 0, "%s: round trip of %zu bytes", what,
        n);
  /* Again after a call on other data: the same bytes. */
  static uint8_t noise[4096];
  fill_kind(noise, sizeof noise, 1, 0);
  int32_t c0 = hbcn_snappy_block_compress(&cstate, noise, sizeof noise, expect_buf,
                                          hbcn_snappy_max_compressed_length(sizeof noise));
  CHECK(c0 > 0, "%s: noise", what);
  memcpy(in, data, n);
  int32_t c2 = hbcn_snappy_block_compress(&cstate, in, n, out, bound);
  CHECK(c2 == c && memcmp(out, scratch, (size_t) c) == 0, "%s: output depends on history", what);
  /* One byte short of the bound: refused, nothing written. */
  uint8_t *short_out = tail(&gout, bound - 1);
  memset(short_out, CANARY, bound - 1);
  POISON(short_out, bound - 1);
  int32_t s = hbcn_snappy_block_compress(&cstate, in, n, short_out, bound - 1);
  UNPOISON(short_out, bound - 1);
  CHECK(s == HBCN_SNAPPY_DST_TOO_SMALL, "%s: short output status %d", what, s);
}

static void test_compress(void) {
  uint8_t *data = xmalloc(MAX_BLOCK);
  static const size_t sizes[] = { 0, 1, 2, 3, 4, 5, 15, 16, 17, 18, 19, 20, 31, 32, 33, 63, 64, 65,
                                  255, 256, 1000, 4096, 16383, 16384, 16385, 65535, 65536, 65537,
                                  65551, 65552, 65770, 131071, 131072, 131073, 196623, 300000 };
  char what[64];
  for (size_t si = 0; si < sizeof sizes / sizeof sizes[0]; si++) {
    for (int kind = 0; kind < 6; kind++) {
      for (size_t per = 1; per <= (kind == 4 ? 70000u : 1u); per = per < 20 ? per + 1 : per * 3) {
        fill_kind(data, sizes[si], kind, per);
        snprintf(what, sizeof what, "compress n %zu kind %d per %zu", sizes[si], kind, per);
        compress_check(data, sizes[si], what);
      }
    }
  }
  /* Every size up to 300 bytes, and random sizes and mixtures. */
  for (size_t n = 0; n <= 300; n++) {
    fill_kind(data, n, (int) (n % 6), 1 + n % 13);
    compress_check(data, n, "compress small");
  }
  for (int round = 0; round < 400; round++) {
    size_t n = below(4) == 0 ? below(200000) : below(5000);
    size_t pos = 0;
    while (pos < n) {
      size_t l = 1 + below(n - pos < 3000 ? n - pos : 3000);
      fill_kind(data + pos, l, (int) below(6), 1 + below(100));
      pos += l;
    }
    compress_check(data, n, "compress mixed");
  }
  /* Refused inputs: larger than the encoder takes (no memory is touched). */
  CHECK(hbcn_snappy_block_compress(&cstate, data, (size_t) HBCN_SNAPPY_MAX_INPUT + 1, data,
                                   SIZE_MAX) == HBCN_SNAPPY_DST_TOO_SMALL,
        "input above the limit");
  CHECK(hbcn_snappy_max_compressed_length(HBCN_SNAPPY_MAX_INPUT) <= (size_t) INT32_MAX,
        "bound of the largest input fits an int32");
  free(data);
}

#ifdef HBCN_SNAPPY_TEST_BINDING

/* ---- The region entry points of the C core ---- */

static void test_binding_bound(void) {
  CHECK(hbcn_snappy_bound(-1) == HBCN_ERR_BOUNDS, "bound of -1");
  CHECK(hbcn_snappy_bound(INT64_MIN) == HBCN_ERR_BOUNDS, "bound of INT64_MIN");
  CHECK(hbcn_snappy_bound((int64_t) HBCN_SNAPPY_MAX_INPUT_SIZE + 1) == HBCN_ERR_TOO_LARGE,
        "bound above the limit");
  CHECK(hbcn_snappy_bound(INT64_MAX) == HBCN_ERR_TOO_LARGE, "bound of INT64_MAX");
  CHECK(hbcn_snappy_bound(0) == 32, "bound of 0");
  CHECK(hbcn_snappy_bound(600) == 732, "bound of 600");
  CHECK(hbcn_snappy_bound(HBCN_SNAPPY_MAX_INPUT_SIZE) > 0, "bound of the limit fits an int32");
}

static void test_binding_rejections(void) {
  static uint8_t a[256];
  static uint8_t b[512];
  typedef int32_t (*fn)(const uint8_t *, int64_t, int64_t, int64_t, uint8_t *, int64_t, int64_t,
                        int64_t);
  static const fn fns[] = { hbcn_snappy_compress, hbcn_snappy_decompress };
  for (int f = 0; f < 2; f++) {
    fn op = fns[f];
    memset(b, CANARY, sizeof b);
    CHECK(op(NULL, 0, 0, 0, b, 512, 0, 512) == HBCN_ERR_NULL, "op %d NULL src", f);
    CHECK(op(a, 256, 0, 10, NULL, 0, 0, 0) == HBCN_ERR_NULL, "op %d NULL dst", f);
    CHECK(op(a, -1, 0, 0, b, 512, 0, 512) == HBCN_ERR_BOUNDS, "op %d negative src cap", f);
    CHECK(op(a, 256, -1, 10, b, 512, 0, 512) == HBCN_ERR_BOUNDS, "op %d negative src off", f);
    CHECK(op(a, 256, 0, -1, b, 512, 0, 512) == HBCN_ERR_BOUNDS, "op %d negative src len", f);
    CHECK(op(a, 256, 250, 7, b, 512, 0, 512) == HBCN_ERR_BOUNDS, "op %d src past cap", f);
    CHECK(op(a, 256, 257, 0, b, 512, 0, 512) == HBCN_ERR_BOUNDS, "op %d src off past cap", f);
    CHECK(op(a, 256, 0, 10, b, 512, 1, 512) == HBCN_ERR_BOUNDS, "op %d dst past cap", f);
    CHECK(op(a, 256, 0, 10, b, 512, 0, -1) == HBCN_ERR_BOUNDS, "op %d negative dst len", f);
    CHECK(op(a, 256, INT64_MAX, INT64_MAX, b, 512, 0, 512) == HBCN_ERR_BOUNDS,
          "op %d src range overflow", f);
    /* One buffer: overlapping ranges are refused, adjacent ones are not. */
    CHECK(op(b, 512, 0, 100, b, 512, 99, 200) == HBCN_ERR_OVERLAP, "op %d overlap after", f);
    CHECK(op(b, 512, 200, 100, b, 512, 0, 201) == HBCN_ERR_OVERLAP, "op %d overlap before", f);
    int32_t adj = op(b, 512, 0, 100, b, 512, 100, 412);
    CHECK(adj != HBCN_ERR_OVERLAP, "op %d adjacent ranges refused", f);
  }
  memset(b, CANARY, sizeof b);
  CHECK(hbcn_snappy_compress(a, INT64_MAX, 0, (int64_t) HBCN_SNAPPY_MAX_INPUT_SIZE + 1, b, 512, 0,
                             512) == HBCN_ERR_TOO_LARGE,
        "compress input above the limit");
  int untouched = 1;
  for (size_t i = 0; i < sizeof b; i++) {
    untouched &= b[i] == CANARY;
  }
  CHECK(untouched, "a refused call wrote to the destination");
}

/* Checks that dst holds the canary outside [off, off + len). */
static int outside_untouched(const uint8_t *dst, size_t cap, size_t off, size_t len) {
  for (size_t i = 0; i < cap; i++) {
    if ((i < off || i >= off + len) && dst[i] != CANARY) {
      return 0;
    }
  }
  return 1;
}

static void test_binding_round_trips(void) {
  uint8_t *data = xmalloc(MAX_BLOCK);
  uint8_t *comp = xmalloc(MAX_BLOCK + MAX_BLOCK / 6 + 64);
  uint8_t *dst = xmalloc(MAX_BLOCK + MAX_BLOCK / 6 + 256);
  static const size_t sizes[] = { 0, 1, 17, 100, 4096, 65536, 65537, 200000 };
  for (size_t si = 0; si < sizeof sizes / sizeof sizes[0]; si++) {
    for (int kind = 0; kind < 6; kind++) {
      const size_t n = sizes[si];
      const size_t src_off = below(64);
      fill_kind(data + src_off, n, kind, 1 + below(100));
      const int32_t bound = hbcn_snappy_bound((int64_t) n);
      /* Compression through the core: the encoder's output, only within the region. */
      const size_t dst_off = below(64);
      const size_t cap = dst_off + (size_t) bound + below(64);
      memset(dst, CANARY, cap);
      int32_t c = hbcn_snappy_compress(data, (int64_t) (src_off + n + below(8)), (int64_t) src_off,
                                       (int64_t) n, dst, (int64_t) cap, (int64_t) dst_off,
                                       bound);
      int32_t want = hbcn_snappy_block_compress(&cstate, data + src_off, n, comp,
                                                (size_t) bound);
      CHECK(c == want && c > 0 && memcmp(dst + dst_off, comp, (size_t) c) == 0,
            "core compress n %zu kind %d: %d, want %d", n, kind, c, want);
      CHECK(outside_untouched(dst, cap, dst_off, (size_t) bound),
            "core compress n %zu kind %d wrote outside its region", n, kind);
      /* One byte short of the bound: refused, nothing written. */
      memset(dst, CANARY, cap);
      CHECK(hbcn_snappy_compress(data, (int64_t) (src_off + n), (int64_t) src_off, (int64_t) n,
                                 dst, (int64_t) cap, (int64_t) dst_off, bound - 1)
                == HBCN_ERR_DST_TOO_SMALL,
            "core compress n %zu below the bound", n);
      CHECK(outside_untouched(dst, cap, 0, 0), "core compress n %zu below the bound wrote", n);
      if (want <= 0) {
        continue;
      }
      /* Decompression through the core, into exactly n bytes and into more. */
      for (size_t extra = 0; extra <= 1; extra++) {
        const size_t dcap = dst_off + n + extra * 40;
        memset(dst, CANARY, dcap + 1);
        int32_t d = hbcn_snappy_decompress(comp, want, 0, want, dst, (int64_t) dcap,
                                           (int64_t) dst_off, (int64_t) (n + extra * 40));
        CHECK(d == (int32_t) n && memcmp(dst + dst_off, data + src_off, n) == 0,
              "core decompress n %zu kind %d: %d", n, kind, d);
        CHECK(outside_untouched(dst, dcap + 1, dst_off, n),
              "core decompress n %zu wrote outside its output", n);
      }
      /* A block declaring more than the region holds: refused, nothing written. */
      if (n > 0) {
        memset(dst, CANARY, n);
        CHECK(hbcn_snappy_decompress(comp, want, 0, want, dst, (int64_t) n, 0, (int64_t) n - 1)
                  == HBCN_ERR_DST_TOO_SMALL,
              "core decompress n %zu into n - 1", n);
        CHECK(outside_untouched(dst, n, 0, 0), "core decompress n %zu into n - 1 wrote", n);
      }
      /* Truncated: malformed. */
      if (n > 0) {
        CHECK(hbcn_snappy_decompress(comp, want, 0, want - 1, dst, (int64_t) n, 0, (int64_t) n)
                  == HBCN_ERR_MALFORMED,
              "core decompress n %zu truncated", n);
      }
    }
  }
  static const uint8_t empty_input[1] = { 0 };
  CHECK(hbcn_snappy_decompress(empty_input, 1, 0, 0, dst, 1, 0, 1) == HBCN_ERR_MALFORMED,
        "core decompress of no input");
  static const uint8_t too_wide[5] = { 0x80, 0x80, 0x80, 0x80, 0x10 };
  CHECK(hbcn_snappy_decompress(too_wide, 5, 0, 5, dst, 1, 0, 1) == HBCN_ERR_MALFORMED,
        "core decompress of a length past 32 bits");
  free(data);
  free(comp);
  free(dst);
}

#  define NTHREADS 8
#  define THREAD_ROUNDS 200

typedef struct {
  const uint8_t *inputs[4];
  size_t lens[4];
  const uint8_t *expected[4];
  int32_t expected_lens[4];
  long bad;
} thread_arg;

/* Each thread compresses and decompresses the shared inputs in its own order. */
static void *thread_main(void *p) {
  thread_arg *a = (thread_arg *) p;
  uint8_t *out = malloc(300000);
  uint8_t *back = malloc(250000);
  if (out == NULL || back == NULL) {
    a->bad = -1;
    free(out);
    free(back);
    return NULL;
  }
  uint64_t r = (uint64_t) (uintptr_t) p;
  for (int round = 0; round < THREAD_ROUNDS; round++) {
    r = r * 6364136223846793005ULL + 1442695040888963407ULL;
    const int k = (int) ((r >> 33) % 4);
    const size_t n = a->lens[k];
    int32_t c = hbcn_snappy_compress(a->inputs[k], (int64_t) n, 0, (int64_t) n, out, 300000, 0,
                                     hbcn_snappy_bound((int64_t) n));
    if (c != a->expected_lens[k] || memcmp(out, a->expected[k], (size_t) c) != 0) {
      a->bad++;
      continue;
    }
    int32_t d = hbcn_snappy_decompress(out, c, 0, c, back, 250000, 0, 250000);
    if (d != (int32_t) n || memcmp(back, a->inputs[k], n) != 0) {
      a->bad++;
    }
  }
  free(out);
  free(back);
  return NULL;
}

static void test_binding_threads(void) {
  static const size_t lens[4] = { 1000, 65536, 70000, 200000 };
  uint8_t *in[4];
  uint8_t *want_out[4];
  int32_t want_lens[4];
  for (int k = 0; k < 4; k++) {
    in[k] = xmalloc(lens[k]);
    fill_kind(in[k], lens[k], k + 1, 7);
    want_out[k] = xmalloc(hbcn_snappy_max_compressed_length(lens[k]));
    want_lens[k] = hbcn_snappy_block_compress(&cstate, in[k], lens[k], want_out[k],
                                             hbcn_snappy_max_compressed_length(lens[k]));
  }
  pthread_t t[NTHREADS];
  thread_arg args[NTHREADS];
  for (int i = 0; i < NTHREADS; i++) {
    for (int k = 0; k < 4; k++) {
      args[i].inputs[k] = in[k];
      args[i].lens[k] = lens[k];
      args[i].expected[k] = want_out[k];
      args[i].expected_lens[k] = want_lens[k];
    }
    args[i].bad = 0;
    CHECK(pthread_create(&t[i], NULL, thread_main, &args[i]) == 0, "pthread_create");
  }
  for (int i = 0; i < NTHREADS; i++) {
    pthread_join(t[i], NULL);
    CHECK(args[i].bad == 0, "thread %d: %ld bad round trips", i, args[i].bad);
  }
  for (int k = 0; k < 4; k++) {
    free(in[k]);
    free(want_out[k]);
  }
}

#endif /* HBCN_SNAPPY_TEST_BINDING */

int main(int argc, char **argv) {
  long mutations = argc > 1 ? atol(argv[1]) : 200000;
  gin = guarded_new(MAX_BLOCK + 64);
  gout = guarded_new(MAX_BLOCK + 64);
  block = xmalloc(MAX_BLOCK + 64);
  scratch = xmalloc(MAX_BLOCK + 64);
  expect_buf = xmalloc(MAX_BLOCK + 64);
  test_header();
  test_round_trips();
  test_margins();
  test_overlap();
  test_compress();
#ifdef HBCN_SNAPPY_TEST_BINDING
  test_binding_bound();
  test_binding_rejections();
  test_binding_round_trips();
  test_binding_threads();
#endif
  test_mutations(mutations);
  printf("test_snappy: %ld checks, %ld failures\n", checks, failures);
  return failures == 0 ? 0 : 1;
}
