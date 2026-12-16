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
 * Snappy block encoder. See hbcn_snappy_block.h for the format and the
 * contract.
 *
 * The input is compressed in fragments of at most 64 KiB, each on its own: a
 * fragment's matches lie within it, so its offsets fit 16 bits and its hash
 * table holds 16-bit positions. The search is greedy: each position probes
 * one table entry, hashed from the four bytes there, and takes the candidate
 * when those four bytes are equal. After a copy the next 16 positions are
 * probed one by one; after that the step between probes grows with the
 * misses. A match is extended forward as far as the bytes agree.
 *
 * The matching loop is bound by the latency of one chain: the match length,
 * the bytes after the match, their hash, the table entry, the candidate's
 * bytes. The code keeps that chain short: the match length's loads also yield
 * the bytes after the match, chosen without a branch; the copy's form is
 * chosen without a branch; the first probe after a copy reuses those bytes.
 *
 * The output needs no room checks: the caller provides the bound
 * 32 + n + n / 6 and the encoder never writes past it. Proof: let C be the
 * input consumed so far (all fragments) and F the fragments started.
 *  - A copy element covers at least 4 input bytes in at most 3 output bytes,
 *    and a run of copies of len bytes takes 3 output bytes per 64 or fewer.
 *    So copies never write more than they consume.
 *  - A literal of L bytes takes L plus a header of 1 byte (L <= 60), 2 bytes
 *    (L <= 256) or 3 bytes (L <= 65536). Within a fragment, every literal but
 *    the last is followed by a copy of at least 4 bytes in at most 3. So the
 *    pair writes at most 2 bytes more than it consumes, and only when it
 *    consumes at least 61 + 4 = 65 bytes. The fragment's last literal writes
 *    at most 3 bytes more than it consumes.
 * So after any complete element, output <= 5 (the length header) + C +
 * 2 * C / 65 + 3 * F + 1. The + 1 covers a literal whose copy is still to
 * come. Two kinds of store write past the element they emit: the 16-byte
 * moves of a literal (at most 15 bytes past it) and the copy written as 4
 * bytes (at most 2 bytes past it). So every byte written lies below
 * dst + 5 + C + 2C/65 + 3F + 1 + 15. With C <= n and F <= 1 + n / 65536
 * (F = 0 when n = 0), that is at most 24 + n + 2n/65 + 3n/65536, which is
 * no more than 32 + n + n / 6.
 */
#include "hbcn_snappy_block.h"

#include <string.h>

#if !defined(__BYTE_ORDER__) || __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
#  error "the Snappy encoder assumes a little-endian target"
#endif

#define likely(x) __builtin_expect(!!(x), 1)
#define unlikely(x) __builtin_expect(!!(x), 0)
#define ALWAYS_INLINE inline __attribute__((always_inline))

typedef uint8_t hbcn_v16 __attribute__((vector_size(16)));

/* Fragment size: offsets within a fragment fit the two byte offset copies. */
#define FRAGMENT (1u << 16)
/*
 * Positions this close to a fragment's end start no match. Every load of the
 * search and the match count and every 16-byte literal move stays inside the
 * fragment (each use states its bound).
 */
#define INPUT_MARGIN 16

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

static ALWAYS_INLINE void st32(uint8_t *p, uint32_t v) {
  memcpy(p, &v, sizeof v);
}

static ALWAYS_INLINE void move16(uint8_t *d, const uint8_t *s) {
  hbcn_v16 v;
  memcpy(&v, s, sizeof v);
  memcpy(d, &v, sizeof v);
}

/* Table index of four bytes: the high bits of their product, under mask (table size less one). */
static ALWAYS_INLINE uint32_t hash4(uint32_t v, uint32_t mask) {
  return ((v * 0x1E35A7BDu) >> (32 - HBCN_SNAPPY_TABLE_BITS)) & mask;
}

/*
 * The 8 bytes a and its upper part a4 (the 8 bytes 4 further on) after
 * matched bytes counted by the trailing zero bits of x = a ^ (other bytes),
 * x != 0: the bytes from the first mismatch on, at least five of them valid.
 */
static ALWAYS_INLINE uint64_t bytes_after(uint64_t a, uint64_t a4, uint64_t x, unsigned bits) {
  /*
   * A select, not a branch: whether four bytes matched is not predictable.
   * The empty asm keeps the load of a4 unconditional, so the compiler cannot
   * move it behind a branch.
   */
  __asm__("" : "+r"(a4));
  return ((uint32_t) x == 0 ? a4 : a) >> (bits & 24);
}

/*
 * Number of equal bytes at p and m (m < p), counting no further than limit,
 * where p + 12 <= limit. *next receives the bytes at p + result, at least the
 * low five valid, when p + result + 8 <= limit.
 */
static ALWAYS_INLINE size_t match_length(const uint8_t *p, const uint8_t *m, const uint8_t *limit,
                                         uint64_t *next) {
  const uint8_t *const start = p;
  /* The first word needs no check: p + 12 <= limit. */
  {
    const uint64_t a = ld64(p);
    const uint64_t x = a ^ ld64(m);
    const uint64_t a4 = ld64(p + 4);
    if (likely(x != 0)) {
      const unsigned bits = (unsigned) __builtin_ctzll(x);
      *next = bytes_after(a, a4, x, bits);
      return bits >> 3;
    }
    p += 8;
    m += 8;
  }
  while (likely((size_t) (limit - p) >= 16)) {
    const uint64_t a = ld64(p);
    const uint64_t x = a ^ ld64(m);
    const uint64_t a4 = ld64(p + 4);
    if (likely(x != 0)) {
      const unsigned bits = (unsigned) __builtin_ctzll(x);
      *next = bytes_after(a, a4, x, bits);
      return (size_t) (p - start) + (bits >> 3);
    }
    p += 8;
    m += 8;
  }
  /* Within 16 bytes of the limit. */
  while ((size_t) (limit - p) >= 8) {
    const uint64_t x = ld64(p) ^ ld64(m);
    if (x != 0) {
      p += (unsigned) __builtin_ctzll(x) >> 3;
      *next = (size_t) (limit - p) >= 8 ? ld64(p) : 0;
      return (size_t) (p - start);
    }
    p += 8;
    m += 8;
  }
  while (p < limit && *p == *m) {
    p++;
    m++;
  }
  *next = (size_t) (limit - p) >= 8 ? ld64(p) : 0;
  return (size_t) (p - start);
}

/* Literal tag and length bytes for a literal of len >= 1 bytes; returns the position after them. */
static ALWAYS_INLINE uint8_t *literal_header(uint8_t *op, size_t len) {
  const size_t n = len - 1;
  if (n < 60) {
    *op++ = (uint8_t) (n << 2);
    return op;
  }
  /* n < 2^16 within a fragment: one or two length bytes. */
  if (n < 256) {
    *op++ = 60 << 2;
    *op++ = (uint8_t) n;
    return op;
  }
  *op++ = 61 << 2;
  st16(op, (uint16_t) n);
  return op + 2;
}

/* Copies of len >= 4 bytes at 1 <= off <= 65535; returns the position after them. */
static ALWAYS_INLINE uint8_t *emit_copy(uint8_t *op, size_t off, size_t len) {
  if (unlikely(len > 64)) {
    /* 64-byte copies while at least 68 remain, so the last copy has at least 4 bytes. */
    while (len >= 68) {
      *op = (uint8_t) (2 | (63 << 2));
      st16(op + 1, (uint16_t) off);
      op += 3;
      len -= 64;
    }
    if (len > 64) {
      *op = (uint8_t) (2 | (59 << 2));
      st16(op + 1, (uint16_t) off);
      op += 3;
      len -= 60;
    }
  }
  /*
   * The last copy: two bytes (1 byte offset form) when len < 12 and
   * off < 2048, else three (2 byte offset form), chosen without a branch and
   * written as 4 bytes. The bytes past it are overwritten by what follows or
   * lie within the bound (see the proof above).
   */
  const uint32_t one = (uint32_t) (1 | ((len - 4) << 2) | ((off >> 8) << 5) | ((off & 0xFF) << 8));
  const uint32_t two = (uint32_t) (2 | ((len - 1) << 2) | (off << 8));
  const int short_form = (len < 12) & (off < 2048);
  uint32_t w = two;
  __asm__("" : "+r"(w));
  w = short_form ? one : w;
  st32(op, w);
  return op + 3 - short_form;
}

/*
 * Compresses one fragment [src, src + n), n <= FRAGMENT, into op; returns the
 * end of its output. table has mask + 1 entries, a power of two.
 */
static ALWAYS_INLINE uint8_t *compress_fragment(uint16_t *restrict table, uint32_t mask,
                                                const uint8_t *src, size_t n,
                                                uint8_t *restrict op) {
  const uint8_t *const end = src + n;
  const uint8_t *next_emit = src;
  if (n >= INPUT_MARGIN + 1) {
    const uint8_t *const ip_limit = end - INPUT_MARGIN;
    const uint8_t *ip = src + 1;
    /* The four bytes at ip, for the first probe of each search. */
    uint32_t first = ld32(ip);
    for (;;) {
      /* Here next_emit == ip - 1 and ip <= ip_limit. */
      const uint8_t *candidate;
      uint64_t data = ld64(ip);
      uint32_t skip = 32;
      if (likely(ip_limit - ip >= 16)) {
        /*
         * The next 16 positions, one by one, from words loaded 4 bytes apart:
         * the loads end at ip + 24 <= ip_limit + 8 < end.
         */
        const uint32_t at = (uint32_t) (ip - src);
        for (int j = 0; j < 4; j++) {
          for (int k = 0; k < 4; k++) {
            const int i = 4 * j + k;
            const uint32_t cur = i == 0 ? first : (uint32_t) data;
            const uint32_t h = hash4(cur, mask);
            candidate = src + table[h];
            table[h] = (uint16_t) (at + (uint32_t) i);
            if (unlikely(ld32(candidate) == cur)) {
              /*
               * The literal [next_emit, ip + i) has i + 1 <= 16 bytes and a
               * one byte header. Its 16-byte move reads up to
               * next_emit + 16 = ip + 15 < end and writes at most 15 bytes past
               * it (see the proof above).
               */
              *op = (uint8_t) (i << 2);
              move16(op + 1, next_emit);
              op += i + 2;
              ip += i;
              goto copies;
            }
            data >>= 8;
          }
          data = ld64(ip + 4 * j + 4);
        }
        ip += 16;
        skip += 16;
      }
      /*
       * Then probes a step apart: the step is skip / 32, and every miss adds
       * the step to skip, so the step grows the longer no match is found.
       */
      for (;;) {
        const uint32_t h = hash4((uint32_t) data, mask);
        const uint32_t step = skip >> 5;
        skip += step;
        const uint8_t *const next = ip + step;
        candidate = src + table[h];
        table[h] = (uint16_t) (ip - src);
        if (ld32(candidate) == (uint32_t) data) {
          break;
        }
        if (unlikely(next > ip_limit)) {
          goto remainder;
        }
        ip = next;
        data = ld64(ip);
      }
      /* The literal [next_emit, ip), at least one byte. */
      {
        const size_t len = (size_t) (ip - next_emit);
        op = literal_header(op, len);
        /*
         * 16-byte moves: they read up to next_emit + len + 15 <= ip_limit + 15
         * < end and write at most 15 bytes past the literal (see the proof
         * above).
         */
        if (len <= 16) {
          move16(op, next_emit);
        } else {
          for (size_t i = 0; i < len; i += 16) {
            move16(op + i, next_emit + i);
          }
        }
        op += len;
      }
    copies:
      /* Copies, for as long as the bytes after one match again. */
      for (;;) {
        /* ip <= ip_limit, so ip + 4 + 12 <= end. */
        uint64_t after;
        const size_t len = 4 + match_length(ip + 4, candidate + 4, end, &after);
        op = emit_copy(op, (size_t) (ip - candidate), len);
        ip += len;
        next_emit = ip;
        if (unlikely(ip >= ip_limit)) {
          goto remainder;
        }
        /* Insert ip - 1, then probe ip with its bytes from the match count. */
        table[hash4(ld32(ip - 1), mask)] = (uint16_t) (ip - 1 - src);
        const uint32_t v = (uint32_t) after;
        const uint32_t h = hash4(v, mask);
        candidate = src + table[h];
        table[h] = (uint16_t) (ip - src);
        if (ld32(candidate) != v) {
          first = (uint32_t) (after >> 8);
          break;
        }
      }
      ip++;
    }
  }
remainder:
  if (next_emit < end) {
    const size_t len = (size_t) (end - next_emit);
    op = literal_header(op, len);
    memcpy(op, next_emit, len);
    op += len;
  }
  return op;
}

/* Table size for a fragment of n bytes: the smallest power of two >= n, from 2^8 to 2^14. */
static unsigned table_bits(size_t n) {
  unsigned bits = 8;
  while (bits < HBCN_SNAPPY_TABLE_BITS && ((size_t) 1 << bits) < n) {
    bits++;
  }
  return bits;
}

size_t hbcn_snappy_max_compressed_length(size_t src_len) {
  return 32 + src_len + src_len / 6;
}

int32_t hbcn_snappy_block_compress(hbcn_snappy_cstate *state, const uint8_t *src, size_t src_len,
                                   uint8_t *dst, size_t dst_cap) {
  if (src_len > (size_t) HBCN_SNAPPY_MAX_INPUT
      || dst_cap < hbcn_snappy_max_compressed_length(src_len)) {
    return HBCN_SNAPPY_DST_TOO_SMALL;
  }
  uint8_t *op = dst;
  uint32_t v = (uint32_t) src_len;
  while (v >= 0x80) {
    *op++ = (uint8_t) (v | 0x80);
    v >>= 7;
  }
  *op++ = (uint8_t) v;
  for (size_t pos = 0; pos < src_len; pos += FRAGMENT) {
    const size_t n = src_len - pos < FRAGMENT ? src_len - pos : FRAGMENT;
    const unsigned bits = table_bits(n);
    memset(state->table, 0, sizeof(uint16_t) << bits);
    op = compress_fragment(state->table, (1u << bits) - 1, src + pos, n, op);
  }
  return (int32_t) (op - dst);
}
