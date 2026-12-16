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
 * Snappy block decoder. See hbcn_snappy_block.h for the format and the
 * contract.
 *
 * Elements are decoded by one of two routines. The fast loop takes an element
 * when enough input and output remain after its start that every read and
 * write it makes, at full width, stays inside the regions (FAST_IN, FAST_OUT
 * below), and when its kind and offset are ones it takes; it decodes literals
 * and copies with the same instructions, choosing only where the bytes come
 * from. Every other element goes, with nothing consumed, to the careful step,
 * which checks the element against the remaining input and output and copies
 * exactly when there is no room to copy wide. Both apply every rule of the
 * format, so which one decodes an element changes nothing but the speed.
 */
#include "hbcn_snappy_block.h"

#include <string.h>

#if !defined(__BYTE_ORDER__) || __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
#  error "the Snappy decoder assumes a little-endian target"
#endif

#define likely(x) __builtin_expect(!!(x), 1)
#define unlikely(x) __builtin_expect(!!(x), 0)
#define ALWAYS_INLINE inline __attribute__((always_inline))

typedef uint8_t hbcn_v16 __attribute__((vector_size(16)));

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

static ALWAYS_INLINE void st32(uint8_t *p, uint32_t v) {
  memcpy(p, &v, sizeof v);
}

/* Copies 8 bytes from s to d, loading all of them before storing any. */
static ALWAYS_INLINE void move8(uint8_t *d, const uint8_t *s) {
  uint64_t v;
  memcpy(&v, s, sizeof v);
  memcpy(d, &v, sizeof v);
}

/* Copies 16 bytes from s to d, loading all of them before storing any. */
static ALWAYS_INLINE void move16(uint8_t *d, const uint8_t *s) {
  hbcn_v16 v;
  memcpy(&v, s, sizeof v);
  memcpy(d, &v, sizeof v);
}

/*
 * The fast loop's margins. An element starting at ip, writing at op, is taken
 * only when
 *   in_end - ip >= FAST_IN:   the loop reads the tag at ip, four bytes at
 *                             ip + 1, a literal's bytes as up to 64 bytes at
 *                             ip + 1 (a literal it takes has at most 60), and
 *                             the next tag at ip + 2 + 63 at most (a literal's
 *                             tag holds at most 63 there), so up to ip + 65;
 *   out_end - op >= FAST_OUT: it writes up to 64 bytes at op (an element it
 *                             takes is at most 64 bytes long);
 *   op - dst >= FAST_HIST:    see ELEMENTS.
 */
#define FAST_IN 66
#define FAST_OUT 64
#define FAST_HIST 16

/*
 * What the fast loop needs of each tag, so that literals and both short copies
 * decode with one sequence of instructions:
 *   bits 0 to 7    length of the element (1 to 64)
 *   bits 8 to 15   least offset the fast loop takes for it, lo: the length up
 *                  to 16 for a copy, and 16 for a literal
 *   bits 16 to 31  part of the offset the tag holds: bits 8 to 10 of a one
 *                  byte offset copy's offset; 16 for a literal
 *   bits 32 to 63  mask taking the rest of the offset from the four bytes after
 *                  the tag: 0xFF or 0xFFFF for the copies, 0 for a literal
 * The loop takes an element only when lo <= offset <= op - dst. A copy then
 * decodes correctly with 16-byte moves, each loading its bytes before storing
 * them: a copy of at most 16 bytes reads only bytes decoded before it (offset
 * >= length), and a longer one reads at least 16 bytes back, which the
 * previous moves have written. A literal's offset, 16, is always taken, since
 * op - dst >= FAST_HIST = 16; literals read the input instead. The other tags,
 * a literal whose length follows the tag and a copy with a four byte offset,
 * have the entry DECLINE, whose offset 0 is below its lo of 16, so the loop
 * never takes them.
 */
#define ENTRY(len, lo, hi, mask)                                                                   \
  ((uint64_t) (len) | (uint64_t) (lo) << 8 | (uint64_t) (hi) << 16 | (uint64_t) (mask) << 32)
#define DECLINE ENTRY(0, 16, 0, 0)
#define MIN16(n) ((n) < 16 ? (n) : 16)
#define E(t)                                                                                       \
  (((t) & 3) == 0   ? ((t) >> 2) >= 60 ? DECLINE : ENTRY(((t) >> 2) + 1, 16, 16, 0)               \
   : ((t) & 3) == 1 ? ENTRY((((t) >> 2) & 7) + 4, (((t) >> 2) & 7) + 4, ((t) & 0xE0) << 3, 0xFF)  \
   : ((t) & 3) == 2 ? ENTRY(((t) >> 2) + 1, MIN16(((t) >> 2) + 1), 0, 0xFFFF)                    \
                    : DECLINE)
#define E4(t) E(t), E((t) + 1), E((t) + 2), E((t) + 3)
#define E16(t) E4(t), E4((t) + 4), E4((t) + 8), E4((t) + 12)
#define E64(t) E16(t), E16((t) + 16), E16((t) + 32), E16((t) + 48)
static const uint64_t ELEMENTS[256] = { E64(0), E64(64), E64(128), E64(192) };

/*
 * For a copy at an offset below 8: how far to move the source after the first
 * four bytes, and back after the next four, so that the distance from the
 * source to the destination becomes a multiple of the pattern's length of at
 * least 8.
 */
static const uint8_t INCREMENT_32[8] = { 4, 1, 2, 1, 4, 4, 4, 4 };
static const int8_t DECREMENT_64[8] = { 0, 0, 0, -1, 0, 1, 2, 3 };

/*
 * Reads the uncompressed length, a little-endian base 128 varint of at most 5
 * bytes, from [p, end). Like the Java decoder it rejects a value that does not
 * fit 32 bits (a fifth byte with any bit set above its low four, which hold
 * bits 28 to 31, the continuation bit included) and a value above INT32_MAX.
 * Returns the position after it, or NULL.
 */
static const uint8_t *read_length(const uint8_t *p, const uint8_t *end, uint32_t *length) {
  uint32_t v = 0;
  for (unsigned shift = 0;; shift += 7) {
    if (p >= end) {
      return NULL;
    }
    const uint32_t b = *p++;
    if (shift == 28 && b > 0x0F) {
      return NULL;
    }
    v |= (b & 0x7F) << shift;
    if ((b & 0x80) == 0) {
      break;
    }
  }
  if (v > (uint32_t) INT32_MAX) {
    return NULL;
  }
  *length = v;
  return p;
}

int64_t hbcn_snappy_uncompressed_length(const uint8_t *src, size_t src_len) {
  uint32_t length;
  return read_length(src, src + src_len, &length) != NULL ? (int64_t) length
                                                          : HBCN_SNAPPY_MALFORMED;
}

/*
 * Copies len bytes from off bytes back, 1 <= off <= op - dst, into
 * [op, op + len) with op + len <= out_end, for any overlap. Writes nothing at or
 * after out_end.
 */
static ALWAYS_INLINE void copy_match(uint8_t *op, size_t off, size_t len, uint8_t *out_end) {
  const uint8_t *m = op - off;
  uint8_t *const end = op + len;
  const size_t room = (size_t) (out_end - op);
  if (off >= 16 && room >= ((len + 15) & ~(size_t) 15)) {
    /* Moves of 16 bytes end at op + len rounded up to 16 <= out_end; each reads written bytes. */
    do {
      move16(op, m);
      op += 16;
      m += 16;
    } while (op < end);
    return;
  }
  if (off >= 8 && room >= ((len + 7) & ~(size_t) 7)) {
    do {
      move8(op, m);
      op += 8;
      m += 8;
    } while (op < end);
    return;
  }
  if (off < 8 && room >= len + 7) {
    /*
     * A pattern shorter than 8 bytes: write its first 8 bytes, after which the
     * source is a multiple of the pattern's length, at least 8, back, and
     * continue 8 bytes at a time. The last move starts before end, so every
     * write ends before end + 7 <= out_end.
     */
    op[0] = m[0];
    op[1] = m[1];
    op[2] = m[2];
    op[3] = m[3];
    m += INCREMENT_32[off];
    st32(op + 4, ld32(m));
    op += 8;
    m -= DECREMENT_64[off];
    while (op < end) {
      move8(op, m);
      op += 8;
      m += 8;
    }
    return;
  }
  /* Close to the end of the output: exactly, a byte at a time. */
  while (op < end) {
    *op++ = *m++;
  }
}

int32_t hbcn_snappy_block_decompress(const uint8_t *src, size_t src_len, uint8_t *dst,
                                     size_t dst_cap) {
  const uint8_t *const in_end = src + src_len;
  uint32_t expected;
  const uint8_t *ip = read_length(src, in_end, &expected);
  if (ip == NULL) {
    return HBCN_SNAPPY_MALFORMED;
  }
  if (expected > dst_cap) {
    return HBCN_SNAPPY_DST_TOO_SMALL;
  }
  uint8_t *const out_end = dst + expected;
  uint8_t *op = dst;

  for (;;) {
    if ((size_t) (in_end - ip) >= FAST_IN && (size_t) (out_end - op) >= FAST_OUT
        && (size_t) (op - dst) >= FAST_HIST) {
      size_t tag = *ip;
      do {
        const uint64_t e = ELEMENTS[tag];
        const size_t kind = tag & 3;
        /*
         * The next tag's position comes from this tag alone, so that loading
         * it does not wait for the table: a literal's length is in its tag,
         * and a short copy's offset takes kind bytes. Wrong only for the
         * declined tags, which leave the loop before ip moves.
         */
        const size_t adv = kind != 0 ? kind + 1 : (tag >> 2) + 2;
        const size_t next = ip[adv];
        const size_t len = (size_t) (e & 0xFF);
        const size_t lo = (size_t) ((e >> 8) & 0xFF);
        const size_t off =
          (size_t) ((ld32(ip + 1) & (uint32_t) (e >> 32)) + (uint32_t) ((e >> 16) & 0xFFFF));
        /* lo <= off <= op - dst, written unsigned; op - dst >= FAST_HIST >= lo. */
        if (unlikely(off - lo > (size_t) (op - dst) - lo)) {
          goto careful;
        }
        const uint8_t *const from = kind != 0 ? op - off : ip + 1;
        move16(op, from);
        if (len > 16) {
          move16(op + 16, from + 16);
          if (len > 32) {
            move16(op + 32, from + 32);
            move16(op + 48, from + 48);
          }
        }
        op += len;
        ip += adv;
        tag = next;
      } while ((size_t) (in_end - ip) >= FAST_IN && (size_t) (out_end - op) >= FAST_OUT);
    }
    if (ip >= in_end) {
      break;
    }
  careful: {
    /* One element at ip < in_end, every length checked before it is used. */
    const size_t tag = *ip++;
    const size_t kind = tag & 3;
    size_t len;
    if (kind == 0) {
      len = (tag >> 2) + 1;
      if (len > 60) {
        /* Length - 1 in the next len - 60 bytes, little-endian. */
        const size_t extra = len - 60;
        if ((size_t) (in_end - ip) < extra) {
          return HBCN_SNAPPY_MALFORMED;
        }
        uint32_t v = 0;
        for (size_t i = 0; i < extra; i++) {
          v |= (uint32_t) ip[i] << (8 * i);
        }
        ip += extra;
        /* As in Java the length, v + 1, must be a positive int. */
        if (v >= (uint32_t) INT32_MAX) {
          return HBCN_SNAPPY_MALFORMED;
        }
        len = (size_t) v + 1;
      }
      const size_t in_room = (size_t) (in_end - ip);
      const size_t out_room = (size_t) (out_end - op);
      if (len > in_room || len > out_room) {
        return HBCN_SNAPPY_MALFORMED;
      }
      if (len <= 16 && in_room >= 16 && out_room >= 16) {
        move16(op, ip);
      } else {
        memcpy(op, ip, len);
      }
      ip += len;
      op += len;
    } else {
      size_t off;
      if (kind == 1) {
        if (ip >= in_end) {
          return HBCN_SNAPPY_MALFORMED;
        }
        len = ((tag >> 2) & 7) + 4;
        off = ((tag & 0xE0) << 3) | *ip;
        ip += 1;
      } else if (kind == 2) {
        if ((size_t) (in_end - ip) < 2) {
          return HBCN_SNAPPY_MALFORMED;
        }
        len = (tag >> 2) + 1;
        off = ld16(ip);
        ip += 2;
      } else {
        if ((size_t) (in_end - ip) < 4) {
          return HBCN_SNAPPY_MALFORMED;
        }
        len = (tag >> 2) + 1;
        /* As in Java the offset is a signed int; a negative one is out of range. */
        const uint32_t o = ld32(ip);
        if (o > (uint32_t) INT32_MAX) {
          return HBCN_SNAPPY_MALFORMED;
        }
        off = o;
        ip += 4;
      }
      if (off == 0 || off > (size_t) (op - dst) || len > (size_t) (out_end - op)) {
        return HBCN_SNAPPY_MALFORMED;
      }
      copy_match(op, off, len, out_end);
      op += len;
    }
  }
  }
  return op == out_end ? (int32_t) expected : HBCN_SNAPPY_MALFORMED;
}
