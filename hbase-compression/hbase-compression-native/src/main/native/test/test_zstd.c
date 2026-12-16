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
 * data, and decoding of mutated frames.
 *
 * Every compressed frame and every output region sits at the very end of its
 * allocation, after which comes a canary region; under AddressSanitizer the
 * canary is poisoned during the call, so a read past the end of the input or
 * a write past the end of the output aborts, and otherwise the canary is
 * checked after the call. Mutated frames are decoded one-shot and streaming;
 * a decode that succeeds must produce the same bytes both ways.
 *
 *   test_zstd [mutations]     (default 200000)
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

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

int main(int argc, char **argv) {
  long mutations = argc > 1 ? atol(argv[1]) : 200000;
  test_round_trips();
  test_mutations(mutations);
  printf("test_zstd: %ld checks, %ld failures\n", checks, failures);
  return failures == 0 ? 0 : 1;
}
