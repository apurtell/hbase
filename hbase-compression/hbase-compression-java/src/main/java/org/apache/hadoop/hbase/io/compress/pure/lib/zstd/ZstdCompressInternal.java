/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (lib/compress/zstd_compress_internal.h and
 * lib/common/zstd_internal.h).
 * The reference implementation is dual licensed under the BSD license and the
 * GPLv2; this port is derived from it under the terms of the BSD license:
 *
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 *  * Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 *  * Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 *  * Neither the name Facebook, nor Meta, nor the names of its contributors may
 *    be used to endorse or promote products derived from this software without
 *    specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
 * ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Constants and small helpers shared by the ported Zstandard compressor: the format constants of
 * zstd_internal.h, explicit little-endian access to byte arrays, the match length counter and the
 * hash functions of zstd_compress_internal.h. All "pointers" of the reference are int positions in
 * a byte array.
 */
@InterfaceAudience.Private
final class ZstdCompressInternal {

  private ZstdCompressInternal() {
  }

  // ---- format constants (zstd_internal.h) ----

  static final int ZSTD_REP_NUM = 3;
  static final int[] REP_START_VALUE = { 1, 4, 8 };
  static final int ZSTD_BLOCKSIZELOG_MAX = 17;
  static final int ZSTD_BLOCKSIZE_MAX = 1 << ZSTD_BLOCKSIZELOG_MAX;
  static final int ZSTD_BLOCKHEADERSIZE = 3;
  static final int MIN_CBLOCK_SIZE = 1 + 1;
  static final int MIN_LITERALS_FOR_4_STREAMS = 6;
  static final int LONGNBSEQ = 0x7F00;
  static final int MINMATCH = 3;
  static final int LIT_HUF_LOG = 11;
  static final int MAX_ML = 52;
  static final int MAX_LL = 35;
  static final int DEFAULT_MAX_OFF = 28;
  static final int MAX_OFF = 31;
  static final int MAX_SEQ = Math.max(MAX_LL, MAX_ML);
  static final int ML_FSE_LOG = 9;
  static final int LL_FSE_LOG = 9;
  static final int OFF_FSE_LOG = 8;
  static final int MAX_FSE_LOG = 9;
  static final int ZSTD_WINDOWLOG_ABSOLUTEMIN = 10;
  static final int ZSTD_WINDOW_START_INDEX = 2;
  static final int HASH_READ_SIZE = 8;
  static final int K_SEARCH_STRENGTH = 8;
  static final int ZSTD_DUBT_UNSORTED_MARK = 1;
  static final int MAGIC_NUMBER = 0xFD2FB528;

  // block types
  static final int BT_RAW = 0;
  static final int BT_RLE = 1;
  static final int BT_COMPRESSED = 2;

  // SymbolEncodingType_e
  static final int SET_BASIC = 0;
  static final int SET_RLE = 1;
  static final int SET_COMPRESSED = 2;
  static final int SET_REPEAT = 3;

  // FSE_repeat
  static final int FSE_REPEAT_NONE = 0;
  static final int FSE_REPEAT_CHECK = 1;
  static final int FSE_REPEAT_VALID = 2;

  // HUF_repeat
  static final int HUF_REPEAT_NONE = 0;
  static final int HUF_REPEAT_CHECK = 1;
  static final int HUF_REPEAT_VALID = 2;

  static final int[] LL_BITS = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2,
    3, 3, 4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 };
  static final short[] LL_DEFAULT_NORM = { 4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2,
    2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1, -1, -1, -1, -1 };
  static final int LL_DEFAULT_NORM_LOG = 6;

  static final int[] ML_BITS =
    { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
      0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 };
  static final short[] ML_DEFAULT_NORM =
    { 1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
      1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1 };
  static final int ML_DEFAULT_NORM_LOG = 6;

  static final short[] OF_DEFAULT_NORM =
    { 1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1 };
  static final int OF_DEFAULT_NORM_LOG = 5;

  private static final int[] LL_CODE = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
    16, 17, 17, 18, 18, 19, 19, 20, 20, 20, 20, 21, 21, 21, 21, 22, 22, 22, 22, 22, 22, 22, 22, 23,
    23, 23, 23, 23, 23, 23, 23, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24 };

  private static final int[] ML_CODE = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
    17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 32, 33, 33, 34, 34, 35, 35, 36,
    36, 36, 36, 37, 37, 37, 37, 38, 38, 38, 38, 38, 38, 38, 38, 39, 39, 39, 39, 39, 39, 39, 39, 40,
    40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 41, 41, 41, 41, 41, 41, 41, 41, 41,
    41, 41, 41, 41, 41, 41, 41, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42,
    42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42, 42 };

  /** ZSTD_LLcode */
  static int llCode(int litLength) {
    return (litLength > 63) ? highbit32(litLength) + 19 : LL_CODE[litLength];
  }

  /** ZSTD_MLcode: mlBase = matchLength - MINMATCH */
  static int mlCode(int mlBase) {
    return (mlBase > 127) ? highbit32(mlBase) + 36 : ML_CODE[mlBase];
  }

  // offBase sum type helpers
  static int repcodeToOffBase(int r) {
    return r;
  }

  static int offsetToOffBase(int o) {
    return o + ZSTD_REP_NUM;
  }

  static boolean offBaseIsOffset(int o) {
    return o > ZSTD_REP_NUM;
  }

  static int offBaseToOffset(int o) {
    return o - ZSTD_REP_NUM;
  }

  /** ZSTD_updateRep */
  static void updateRep(int[] rep, int offBase, int ll0) {
    if (offBaseIsOffset(offBase)) {
      rep[2] = rep[1];
      rep[1] = rep[0];
      rep[0] = offBaseToOffset(offBase);
    } else {
      int repCode = offBase - 1 + ll0;
      if (repCode > 0) {
        int currentOffset = (repCode == ZSTD_REP_NUM) ? (rep[0] - 1) : rep[repCode];
        rep[2] = (repCode >= 2) ? rep[1] : rep[2];
        rep[1] = rep[0];
        rep[0] = currentOffset;
      }
    }
  }

  /** ZSTD_minGain */
  static int minGain(int srcSize, int strat) {
    int minlog = (strat >= ZstdCParams.ZSTD_BTULTRA) ? strat - 1 : 6;
    return (srcSize >>> minlog) + 2;
  }

  // ---- bit helpers (bits.h) ----

  static int highbit32(int val) {
    return 31 - Integer.numberOfLeadingZeros(val);
  }

  // ---- little-endian memory access (mem.h) ----

  /** The memory access of the selected tier, in a static final field so that calls inline. */
  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  static int readLE16(byte[] b, int pos) {
    return MEM.getShort(b, pos) & 0xFFFF;
  }

  static int readLE32(byte[] b, int pos) {
    return MEM.getInt(b, pos);
  }

  static long readLE64(byte[] b, int pos) {
    return MEM.getLong(b, pos);
  }

  static void writeLE16(byte[] b, int pos, int v) {
    MEM.putShort(b, pos, (short) v);
  }

  static void writeLE24(byte[] b, int pos, int v) {
    b[pos] = (byte) v;
    b[pos + 1] = (byte) (v >>> 8);
    b[pos + 2] = (byte) (v >>> 16);
  }

  static void writeLE32(byte[] b, int pos, int v) {
    MEM.putInt(b, pos, v);
  }

  static void writeLE64(byte[] b, int pos, long v) {
    MEM.putLong(b, pos, v);
  }

  // ---- match length counter ----

  /**
   * ZSTD_count: number of equal bytes at pIn and pMatch, not going beyond pInLimit (exclusive).
   * pMatch is always below pIn.
   */
  static int count(byte[] b, int pIn, int pMatch, int pInLimit) {
    final int pStart = pIn;
    final int pInLoopLimit = pInLimit - 7;
    if (pIn < pInLoopLimit) {
      long diff = readLE64(b, pMatch) ^ readLE64(b, pIn);
      if (diff != 0) {
        return Long.numberOfTrailingZeros(diff) >>> 3;
      }
      pIn += 8;
      pMatch += 8;
      while (pIn < pInLoopLimit) {
        diff = readLE64(b, pMatch) ^ readLE64(b, pIn);
        if (diff == 0) {
          pIn += 8;
          pMatch += 8;
          continue;
        }
        pIn += Long.numberOfTrailingZeros(diff) >>> 3;
        return pIn - pStart;
      }
    }
    if ((pIn < (pInLimit - 3)) && (readLE32(b, pMatch) == readLE32(b, pIn))) {
      pIn += 4;
      pMatch += 4;
    }
    if ((pIn < (pInLimit - 1)) && (readLE16(b, pMatch) == readLE16(b, pIn))) {
      pIn += 2;
      pMatch += 2;
    }
    if ((pIn < pInLimit) && (b[pMatch] == b[pIn])) {
      pIn++;
    }
    return pIn - pStart;
  }

  // ---- hashes ----

  private static final int PRIME3BYTES = 506832829;
  private static final int PRIME4BYTES = (int) 2654435761L;
  private static final long PRIME5BYTES = 889523592379L;
  private static final long PRIME6BYTES = 227718039650203L;
  private static final long PRIME7BYTES = 58295818150454627L;
  private static final long PRIME8BYTES = 0xCF1BBCDCB7A56463L;

  static int hash3(int u, int h, int s) {
    return (((u << (32 - 24)) * PRIME3BYTES) ^ s) >>> (32 - h);
  }

  static int hash3Ptr(byte[] b, int p, int h) {
    return hash3(readLE32(b, p), h, 0);
  }

  static int hash4(int u, int h, int s) {
    return ((u * PRIME4BYTES) ^ s) >>> (32 - h);
  }

  static int hash5(long u, int h, long s) {
    return (int) ((((u << (64 - 40)) * PRIME5BYTES) ^ s) >>> (64 - h));
  }

  static int hash6(long u, int h, long s) {
    return (int) ((((u << (64 - 48)) * PRIME6BYTES) ^ s) >>> (64 - h));
  }

  static int hash7(long u, int h, long s) {
    return (int) ((((u << (64 - 56)) * PRIME7BYTES) ^ s) >>> (64 - h));
  }

  static int hash8(long u, int h, long s) {
    return (int) (((u * PRIME8BYTES) ^ s) >>> (64 - h));
  }

  /**
   * The multiplier of {@link #hashWord} for a hash of mls bytes, mls in [4, 8]: the prime of the
   * hash shifted left by 64 - 8 * mls bits, so that the product with the little-endian word of
   * eight bytes is the product of the prime with the mls low bytes at the top of the word. For four
   * bytes the prime is the 32 bit one as an unsigned value: the low 32 bits of its product with the
   * bytes are those of the 32 bit hash, so the top bits are the same.
   */
  static long hashMultiplier(int mls) {
    switch (mls) {
      case 5:
        return PRIME5BYTES << (64 - 40);
      case 6:
        return PRIME6BYTES << (64 - 48);
      case 7:
        return PRIME7BYTES << (64 - 56);
      case 8:
        return PRIME8BYTES;
      default:
        return (PRIME4BYTES & 0xFFFFFFFFL) << 32;
    }
  }

  /**
   * The unsalted hash of mls bytes read as the little-endian word w, in hBits bits: equal to
   * {@link #hashPtr} of those bytes, given multiplier = {@link #hashMultiplier}(mls) and postShift
   * = 64 - hBits.
   */
  static int hashWord(long w, long multiplier, int postShift) {
    return (int) ((w * multiplier) >>> postShift);
  }

  /** ZSTD_hashPtr */
  static int hashPtr(byte[] b, int p, int hBits, int mls) {
    return hashPtrSalted(b, p, hBits, mls, 0);
  }

  /** ZSTD_hashPtrSalted */
  static int hashPtrSalted(byte[] b, int p, int hBits, int mls, long hashSalt) {
    switch (mls) {
      case 5:
        return hash5(readLE64(b, p), hBits, hashSalt);
      case 6:
        return hash6(readLE64(b, p), hBits, hashSalt);
      case 7:
        return hash7(readLE64(b, p), hBits, hashSalt);
      case 8:
        return hash8(readLE64(b, p), hBits, hashSalt);
      default:
        return hash4(readLE32(b, p), hBits, (int) hashSalt);
    }
  }

  /** ZSTD_index_overlap_check: 1 if repIndex does not straddle the prefix start */
  static boolean indexOverlapCheck(int prefixLowestIndex, int repIndex) {
    return Integer.compareUnsigned((prefixLowestIndex - 1) - repIndex, 3) >= 0;
  }
}
