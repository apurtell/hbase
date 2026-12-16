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
#include "hbcn_lz4_block.h"

#include <string.h>

#if !defined(__BYTE_ORDER__) || __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
#  error "the LZ4 block compressor assumes a little-endian target"
#endif

typedef char hbcn_lz4_size_t_is_64_bit[sizeof(size_t) >= 8 ? 1 : -1];

#define likely(x) __builtin_expect(!!(x), 1)
#define unlikely(x) __builtin_expect(!!(x), 0)
#define ALWAYS_INLINE inline __attribute__((always_inline))

/* LZ4 block format constants. */
#define MINMATCH 4
#define LASTLITERALS 5 /* a block with a match ends with at least this many literals */
#define MFLIMIT 12     /* the last match starts at least this many bytes before the end */
#define ML_BITS 4
#define ML_MASK 15u
#define RUN_MASK 15u
#define MAX_DISTANCE 65535u
#define MIN_INPUT (MFLIMIT + 1) /* shorter inputs are all literals */

/*
 * Inputs shorter than NEAR_LIMIT are "near": every position the compressor stores or matches
 * at is below search_limit, so at most n - MFLIMIT <= 65534; positions fit 16-bit table entries
 * and every distance is at most MAX_DISTANCE. Longer inputs use 32-bit entries and a distance check.
 */
#define NEAR_LIMIT (65536 + MFLIMIT - 1)

/*
 * Table sizes, log2 of entries. Near inputs use about two entries per input byte, at least
 * 2^HL_NEAR_MIN and at most 2^HL_NEAR_MAX; far inputs 2^HL_FAR. Both fit the state.
 */
#define HL_NEAR_MIN 8
#define HL_NEAR_MAX 14
#define HL_FAR 13
typedef char hbcn_lz4_near_table_fits[(2u << HL_NEAR_MAX) <= HBCN_LZ4_TABLE_BYTES ? 1 : -1];
typedef char hbcn_lz4_far_table_fits[(4u << HL_FAR) <= HBCN_LZ4_TABLE_BYTES ? 1 : -1];

/*
 * The search step grows by one after every 2^skip probes without a match. Inputs of at least
 * SKIP_FAST_MIN bytes (HFile blocks) use SKIP_FAST, the rest (WAL values, RPC cell blocks)
 * SKIP_SMALL, the step of the reference compressor.
 */
#define SKIP_FAST_MIN 16384
#define SKIP_FAST 4
#define SKIP_SMALL 6

/*
 * Room the checked compressor requires before it writes a sequence with ll literals, beyond
 * ll + ll / 255. The token, literal length bytes, literal copy and offset end at most
 * max(17, ll + ll / 255 + 4) bytes past op: 17 for a run of up to 16 literals (the token and the
 * 16-byte copy, which also covers the offset of a run of at most 14), and for a longer run the
 * token, at most ll / 255 + 1 length bytes, ll literals and 2 offset bytes. The unit tests fail
 * with 16.
 */
#define LIT_ROOM 17

static ALWAYS_INLINE uint16_t ld16(const uint8_t *p) {
  uint16_t v;
  memcpy(&v, p, sizeof v);
  return v;
}

static ALWAYS_INLINE uint32_t ld32(const uint8_t *p) {
  uint32_t v;
  memcpy(&v, p, sizeof v);
  return v;
}

static ALWAYS_INLINE uint64_t ld64(const uint8_t *p) {
  uint64_t v;
  memcpy(&v, p, sizeof v);
  return v;
}

static ALWAYS_INLINE void st16(uint8_t *p, uint16_t v) {
  memcpy(p, &v, sizeof v);
}

/* Hash of the five low bytes of v, the 8 bytes at a position (little-endian). */
static ALWAYS_INLINE uint32_t hash5(uint64_t v, unsigned hl) {
  return (uint32_t) (((v << 24) * 889523592379ULL) >> (64 - hl));
}

/*
 * Number of equal bytes at p and m, counting no further than limit. Reads only [p, limit) and the
 * same number of bytes from m (m < p).
 */
static ALWAYS_INLINE size_t count_match(const uint8_t *p, const uint8_t *m, const uint8_t *limit) {
  const uint8_t *const start = p;
  if (likely((size_t) (limit - p) >= 8)) {
    const uint64_t d = ld64(p) ^ ld64(m);
    if (d != 0) {
      return (unsigned) __builtin_ctzll(d) >> 3;
    }
    p += 8;
    m += 8;
  }
  while ((size_t) (limit - p) >= 8) {
    const uint64_t d = ld64(p) ^ ld64(m);
    if (d != 0) {
      return (size_t) (p - start) + ((unsigned) __builtin_ctzll(d) >> 3);
    }
    p += 8;
    m += 8;
  }
  if ((size_t) (limit - p) >= 4 && ld32(p) == ld32(m)) {
    p += 4;
    m += 4;
  }
  if ((size_t) (limit - p) >= 2 && ld16(p) == ld16(m)) {
    p += 2;
    m += 2;
  }
  if (p < limit && *p == *m) {
    p++;
  }
  return (size_t) (p - start);
}

/*
 * The compressor: LZ4's greedy single-probe search with a 5-byte hash. far, limited and skip are
 * compile-time constants at each call.
 *
 * far: zero for near inputs (16-bit table entries, no distance check), nonzero otherwise (32-bit
 * entries; candidates more than MAX_DISTANCE back are skipped).
 *
 * The table holds positions relative to src. It is cleared over its first 1 << hl entries before
 * each call, so a cleared entry names position 0, a valid candidate for every later position, and
 * the output does not depend on earlier calls. Every entry is a position already passed: a lookup
 * at position cur returns a position < cur (positions are inserted in increasing order, and the
 * lookup at cur happens before cur is inserted), so every offset written is at least 1.
 *
 * limited: zero when cap >= COMPRESS_BOUND(n); then no write needs a room check. Proof: a
 * sequence with L literals and a match of M >= MINMATCH bytes takes 1 (token) + ext(L) + L +
 * 2 (offset) + ext(M) bytes, where ext(L) <= L / 255 + 1 and 2 + ext(M) <= M - 2 for every
 * M >= MINMATCH; so at most L + M + L / 255 bytes. Once the sequences have consumed C input bytes,
 * at most C + C / 255 bytes are written. A sequence's token, literal length bytes and 16-byte
 * literal copy end below dst + C + C / 255 + 18 (C = anchor - src <= n - MFLIMIT), its offset
 * and match length bytes within the bound C' + C' / 255 of C' <= n - LASTLITERALS consumed
 * bytes, so all of it below dst + n + n / 255 + 16. The last literals (n - C bytes, after a token
 * and ext(n - C) bytes) end below dst + n + n / 255 + 3. When limited is nonzero every write is
 * checked against oend first. The bound is loose on purpose (it is LZ4's, which callers size
 * buffers by): the unit tests pass with n + n / 255 + 2 in COMPRESS_BOUND and fail with + 1.
 */
static ALWAYS_INLINE int32_t compress_generic(hbcn_lz4_cstate *restrict state,
                                              const uint8_t *src, size_t n,
                                              uint8_t *restrict dst, size_t cap, unsigned hl,
                                              const int far, const int limited,
                                              const unsigned skip) {
  uint16_t *const t16 = state->u16;
  uint32_t *const t32 = state->u32;
#define TGET(h) (far ? t32[h] : (uint32_t) t16[h])
#define TPUT(h, v)                                                                                 \
  do {                                                                                             \
    if (far) {                                                                                     \
      t32[h] = (uint32_t) (v);                                                                     \
    } else {                                                                                       \
      t16[h] = (uint16_t) (v);                                                                     \
    }                                                                                              \
  } while (0)
  const uint8_t *ip = src;
  const uint8_t *anchor = src;
  const uint8_t *const iend = src + n;
  uint8_t *op = dst;
  uint8_t *const oend = dst + cap;

  if (n >= MIN_INPUT) {
    /*
     * A match starts at a position p < search_limit, so p <= n - MFLIMIT, and ends at most at
     * match_limit = n - LASTLITERALS. The search loads 8 bytes at a position <= search_limit,
     * so below n - 3.
     */
    const size_t search_limit = n - MFLIMIT + 1;
    const uint8_t *const match_limit = iend - LASTLITERALS;
    size_t fpos = 1;
    uint64_t fv; /* the 8 bytes at fpos */
    uint32_t fh; /* their hash */
    TPUT(hash5(ld64(src), hl), 0);
    fv = ld64(src + 1);
    fh = hash5(fv, hl);
    for (;;) {
      const uint8_t *match;
      uint8_t *token;
      /* Search: probe fpos, then advance by a step that grows after 2^skip misses. */
      {
        unsigned step = 1;
        unsigned attempts = 1u << skip;
        for (;;) {
          const uint32_t h = fh;
          const uint32_t v = (uint32_t) fv;
          const uint32_t cur = (uint32_t) fpos;
          const uint32_t idx = TGET(h);
          ip = src + fpos;
          fpos += step;
          step = attempts++ >> skip;
          if (unlikely(fpos > search_limit)) {
            goto last_literals;
          }
          fv = ld64(src + fpos);
          fh = hash5(fv, hl);
          TPUT(h, cur);
          if (far && cur - idx > MAX_DISTANCE) {
            continue;
          }
          match = src + idx;
          if (ld32(match) == v) {
            break;
          }
        }
      }
      /* Extend the match backwards over pending literals. */
      while (ip > anchor && match > src && ip[-1] == match[-1]) {
        ip--;
        match--;
      }
      /* Literals. */
      {
        const size_t ll = (size_t) (ip - anchor);
        if (limited && (size_t) (oend - op) < ll + ll / 255 + LIT_ROOM) {
          return 0;
        }
        token = op++;
        if (ll >= RUN_MASK) {
          size_t len = ll - RUN_MASK;
          *token = (uint8_t) (RUN_MASK << ML_BITS);
          for (; len >= 255; len -= 255) {
            *op++ = 255;
          }
          *op++ = (uint8_t) len;
        } else {
          *token = (uint8_t) (ll << ML_BITS);
        }
        /*
         * Up to 16 literals are copied as 16 bytes when 16 bytes of input remain from the anchor:
         * reads stay within the input, writes within LIT_ROOM (limited) or the bound above.
         */
        if (likely(ll <= 16 && (size_t) (iend - anchor) >= 16)) {
          memcpy(op, anchor, 16);
        } else {
          memcpy(op, anchor, ll);
        }
        op += ll;
      }
    next_match:
      /* Offset: 1 <= ip - match <= MAX_DISTANCE (see above). */
      st16(op, (uint16_t) (ip - match));
      op += 2;
      /* Match length. ip + MINMATCH <= n - MFLIMIT + MINMATCH < match_limit. */
      {
        const size_t mc = count_match(ip + MINMATCH, match + MINMATCH, match_limit);
        ip += MINMATCH + mc;
        if (mc >= ML_MASK) {
          size_t len = mc - ML_MASK;
          if (limited && (size_t) (oend - op) < len / 255 + 1) {
            return 0;
          }
          *token = (uint8_t) (*token + ML_MASK);
          for (; len >= 255; len -= 255) {
            *op++ = 255;
          }
          *op++ = (uint8_t) len;
        } else {
          *token = (uint8_t) (*token + mc);
        }
      }
      anchor = ip;
      if ((size_t) (ip - src) >= search_limit) {
        break;
      }
      /*
       * Insert ip - 2, then test ip itself for an immediate match. ip < search_limit here, so the
       * 8-byte loads at ip - 2, ip and ip + 1 end at most at n - 3.
       */
      TPUT(hash5(ld64(ip - 2), hl), ip - 2 - src);
      {
        const uint64_t v = ld64(ip);
        const uint32_t h = hash5(v, hl);
        const uint32_t cur = (uint32_t) (ip - src);
        const uint32_t idx = TGET(h);
        TPUT(h, cur);
        match = src + idx;
        if ((!far || cur - idx <= MAX_DISTANCE) && ld32(match) == (uint32_t) v) {
          if (limited && (size_t) (oend - op) < LIT_ROOM) {
            return 0;
          }
          token = op++;
          *token = 0;
          goto next_match;
        }
      }
      fpos = (size_t) (ip - src) + 1;
      fv = ld64(src + fpos);
      fh = hash5(fv, hl);
    }
  }
last_literals: {
  const size_t last = (size_t) (iend - anchor);
  if (limited && (size_t) (oend - op) < 1 + (last + 255 - RUN_MASK) / 255 + last) {
    return 0;
  }
  if (last >= RUN_MASK) {
    size_t len = last - RUN_MASK;
    *op++ = (uint8_t) (RUN_MASK << ML_BITS);
    for (; len >= 255; len -= 255) {
      *op++ = 255;
    }
    *op++ = (uint8_t) len;
  } else {
    *op++ = (uint8_t) (last << ML_BITS);
  }
  memcpy(op, anchor, last);
  op += last;
}
#undef TGET
#undef TPUT
  return (int32_t) (op - dst);
}

/* Table size for a near input of n bytes: the smallest 2^b >= n, doubled, within the bounds. */
static unsigned hash_log_near(size_t n) {
  unsigned bits = 0;
  while (bits < HL_NEAR_MAX && ((size_t) 1 << bits) < n) {
    bits++;
  }
  bits++;
  if (bits < HL_NEAR_MIN) {
    bits = HL_NEAR_MIN;
  }
  return bits > HL_NEAR_MAX ? HL_NEAR_MAX : bits;
}

/* The output size for which the compressor needs no room checks (LZ4_COMPRESSBOUND). */
#define COMPRESS_BOUND(n) ((n) + (n) / 255 + 16)

int32_t hbcn_lz4_block_compress(hbcn_lz4_cstate *state, const uint8_t *src, size_t src_len,
                                uint8_t *dst, size_t dst_cap) {
  const int unlimited = dst_cap >= COMPRESS_BOUND(src_len);
  if (src_len < SKIP_FAST_MIN) {
    /* small inputs are near */
    const unsigned hl = hash_log_near(src_len);
    memset(state->u16, 0, sizeof(uint16_t) << hl);
    return unlimited
               ? compress_generic(state, src, src_len, dst, dst_cap, hl, 0, 0, SKIP_SMALL)
               : compress_generic(state, src, src_len, dst, dst_cap, hl, 0, 1, SKIP_SMALL);
  }
  if (src_len < NEAR_LIMIT) {
    const unsigned hl = hash_log_near(src_len);
    memset(state->u16, 0, sizeof(uint16_t) << hl);
    return unlimited
               ? compress_generic(state, src, src_len, dst, dst_cap, hl, 0, 0, SKIP_FAST)
               : compress_generic(state, src, src_len, dst, dst_cap, hl, 0, 1, SKIP_FAST);
  }
  memset(state->u32, 0, sizeof(uint32_t) << HL_FAR);
  return unlimited
             ? compress_generic(state, src, src_len, dst, dst_cap, HL_FAR, 1, 0, SKIP_FAST)
             : compress_generic(state, src, src_len, dst, dst_cap, HL_FAR, 1, 1, SKIP_FAST);
}
