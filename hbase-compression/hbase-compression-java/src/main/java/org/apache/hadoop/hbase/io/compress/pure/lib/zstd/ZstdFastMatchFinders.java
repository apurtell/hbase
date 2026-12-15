/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (lib/compress/zstd_fast.c and
 * lib/compress/zstd_double_fast.c).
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.HASH_READ_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.K_SEARCH_STRENGTH;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.count;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.hashMultiplier;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.hashWord;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.offsetToOffBase;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.readLE32;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.readLE64;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.repcodeToOffBase;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * The fast (single hash table) and double fast (long and short hash tables) block compressors, for
 * a single segment without dictionary (ZSTD_compressBlock_fast_noDict_generic and
 * ZSTD_compressBlock_doubleFast_noDict_generic). Each returns the number of trailing literals not
 * covered by a stored sequence.
 */
@InterfaceAudience.Private
final class ZstdFastMatchFinders {

  private ZstdFastMatchFinders() {
  }

  /**
   * ZSTD_compressBlock_fast_noDict_generic. Every hash reads the eight bytes at its position (at
   * most ilimit, so within the block) and is computed as {@link ZstdCompressInternal#hashWord}
   * without a dispatch on the hash length; the word read at ip2 also serves the repeat check there,
   * and the words of ip0 and ip1 are kept for the comparisons with their candidates, so each
   * searched position is read once. A table entry below the prefix is never followed: the candidate
   * position is replaced by ip0 + 1, which is within the block, and the result of the comparison is
   * discarded with the entry's validity in the same test, without a branch.
   */
  @SuppressWarnings("checkstyle:MethodLength")
  static int compressBlockFast(ZstdMatchState ms, ZstdSeqStore seqStore, int[] rep, int istart,
    int srcSize) {
    final ZstdCParams cParams = ms.cParams;
    final byte[] b = ms.src;
    final int[] hashTable = ms.hashTable;
    final int hlog = cParams.hashLog;
    final int mls = Math.max(4, Math.min(cParams.minMatch, 7));
    final long multiplier = hashMultiplier(mls);
    final int postShift = 64 - hlog;
    final int stepSize = cParams.targetLength + (cParams.targetLength == 0 ? 1 : 0) + 1;
    final int base = ms.base;
    final int endIndex = istart - base + srcSize;
    final int prefixStartIndex = ms.getLowestPrefixIndex(endIndex, cParams.windowLog);
    final int prefixStart = base + prefixStartIndex;
    final int iend = istart + srcSize;
    final int ilimit = iend - HASH_READ_SIZE;
    final int kStepIncr = 1 << (K_SEARCH_STRENGTH - 1);

    int anchor = istart;
    int ip0 = istart;
    int ip1;
    int ip2;
    int ip3;
    int current0 = 0;
    int repOffset1 = rep[0];
    int repOffset2 = rep[1];
    int offsetSaved1 = 0;
    int offsetSaved2 = 0;
    int hash0;
    int hash1;
    long w0;
    long w1;
    int matchIdx;
    int offcode = 0;
    int match0 = 0;
    int mLength = 0;
    int step;
    int nextStep;

    ip0 += (ip0 == prefixStart) ? 1 : 0;
    {
      int curr = ip0 - base;
      int windowLow = ms.getLowestPrefixIndex(curr, cParams.windowLog);
      int maxRep = curr - windowLow;
      if (repOffset2 > maxRep) {
        offsetSaved2 = repOffset2;
        repOffset2 = 0;
      }
      if (repOffset1 > maxRep) {
        offsetSaved1 = repOffset1;
        repOffset1 = 0;
      }
    }

    outer: while (true) {
      // _start
      step = stepSize;
      nextStep = ip0 + kStepIncr;
      ip1 = ip0 + 1;
      ip2 = ip0 + step;
      ip3 = ip2 + 1;
      if (ip3 >= ilimit) {
        break;
      }
      w0 = readLE64(b, ip0);
      w1 = readLE64(b, ip1);
      hash0 = hashWord(w0, multiplier, postShift);
      hash1 = hashWord(w1, multiplier, postShift);
      matchIdx = hashTable[hash0];

      boolean found = false;
      boolean isRep = false;
      do {
        final long w2 = readLE64(b, ip2);
        int rval = readLE32(b, ip2 - repOffset1);
        current0 = ip0 - base;
        hashTable[hash0] = current0;
        // repcode at ip2
        if (((int) w2 == rval) & (repOffset1 > 0)) {
          ip0 = ip2;
          match0 = ip0 - repOffset1;
          mLength = (b[ip0 - 1] == b[match0 - 1]) ? 1 : 0;
          ip0 -= mLength;
          match0 -= mLength;
          offcode = repcodeToOffBase(1);
          mLength += 4;
          hashTable[hash1] = ip1 - base;
          found = true;
          isRep = true;
          break;
        }
        if (match4Found(b, (int) w0, ip0, base, matchIdx, prefixStartIndex)) {
          hashTable[hash1] = ip1 - base;
          found = true;
          break;
        }
        matchIdx = hashTable[hash1];
        hash0 = hash1;
        hash1 = hashWord(w2, multiplier, postShift);
        w0 = w1;
        w1 = w2;
        ip0 = ip1;
        ip1 = ip2;
        ip2 = ip3;
        current0 = ip0 - base;
        hashTable[hash0] = current0;
        if (match4Found(b, (int) w0, ip0, base, matchIdx, prefixStartIndex)) {
          if (step <= 4) {
            hashTable[hash1] = ip1 - base;
          }
          found = true;
          break;
        }
        matchIdx = hashTable[hash1];
        hash0 = hash1;
        w0 = w1;
        w1 = readLE64(b, ip2);
        hash1 = hashWord(w1, multiplier, postShift);
        ip0 = ip1;
        ip1 = ip2;
        ip2 = ip0 + step;
        ip3 = ip1 + step;
        if (ip2 >= nextStep) {
          step++;
          nextStep += kStepIncr;
        }
      } while (ip3 < ilimit);

      if (!found) {
        break;
      }

      if (!isRep) {
        // _offset
        match0 = base + matchIdx;
        repOffset2 = repOffset1;
        repOffset1 = ip0 - match0;
        offcode = offsetToOffBase(repOffset1);
        mLength = 4;
        while (ip0 > anchor && match0 > prefixStart && b[ip0 - 1] == b[match0 - 1]) {
          ip0--;
          match0--;
          mLength++;
        }
      }

      // _match
      mLength += count(b, ip0 + mLength, match0 + mLength, iend);
      seqStore.storeSeq(ip0 - anchor, b, anchor, offcode, mLength);
      ip0 += mLength;
      anchor = ip0;

      if (ip0 <= ilimit) {
        hashTable[hashWord(readLE64(b, base + current0 + 2), multiplier, postShift)] = current0 + 2;
        hashTable[hashWord(readLE64(b, ip0 - 2), multiplier, postShift)] = ip0 - 2 - base;
        if (repOffset2 > 0) {
          while (ip0 <= ilimit && readLE32(b, ip0) == readLE32(b, ip0 - repOffset2)) {
            int rLength = count(b, ip0 + 4, ip0 + 4 - repOffset2, iend) + 4;
            int tmpOff = repOffset2;
            repOffset2 = repOffset1;
            repOffset1 = tmpOff;
            hashTable[hashWord(readLE64(b, ip0), multiplier, postShift)] = ip0 - base;
            ip0 += rLength;
            seqStore.storeSeq(0, b, anchor, repcodeToOffBase(1), rLength);
            anchor = ip0;
          }
        }
      }
      continue outer;
    }

    // _cleanup
    offsetSaved2 = (offsetSaved1 != 0 && repOffset1 != 0) ? offsetSaved1 : offsetSaved2;
    rep[0] = repOffset1 != 0 ? repOffset1 : offsetSaved1;
    rep[1] = repOffset2 != 0 ? repOffset2 : offsetSaved2;
    return iend - anchor;
  }

  /**
   * ZSTD_match4Found_cmov: whether matchIdx is at least idxLowLimit and the four bytes there equal
   * current, the four bytes at currentPtr. An index below the limit is replaced by the position
   * currentPtr + 1, so nothing outside the block is read, and is rejected in the same test as the
   * comparison.
   */
  private static boolean match4Found(byte[] b, int current, int currentPtr, int base, int matchIdx,
    int idxLowLimit) {
    // all ones when matchIdx < idxLowLimit; indexes are below 2^30, so the difference cannot wrap
    final int invalid = (matchIdx - idxLowLimit) >> 31;
    final int address = ((base + matchIdx) & ~invalid) | ((currentPtr + 1) & invalid);
    return ((current ^ readLE32(b, address)) | invalid) == 0;
  }

  /**
   * ZSTD_compressBlock_doubleFast_noDict_generic. Each searched position reads its eight bytes once
   * (at most ilimit, so within the block); both hashes and the comparisons at that position use
   * that word, and the word read at ip1 is carried to the next step. A table entry below the prefix
   * is never followed: the candidate position is replaced by ip + 1, which is within the block, and
   * the comparison result is discarded with the entry's validity in the same test.
   */
  @SuppressWarnings("checkstyle:MethodLength")
  static int compressBlockDoubleFast(ZstdMatchState ms, ZstdSeqStore seqStore, int[] rep,
    int istart, int srcSize) {
    final ZstdCParams cParams = ms.cParams;
    final byte[] b = ms.src;
    final int[] hashLong = ms.hashTable;
    final int hBitsL = cParams.hashLog;
    final int[] hashSmall = ms.chainTable;
    final int hBitsS = cParams.chainLog;
    final int mls = Math.max(4, Math.min(cParams.minMatch, 7));
    final long multiplierS = hashMultiplier(mls);
    final int postShiftS = 64 - hBitsS;
    final long multiplierL = hashMultiplier(8);
    final int postShiftL = 64 - hBitsL;
    final int base = ms.base;
    final int endIndex = istart - base + srcSize;
    final int prefixLowestIndex = ms.getLowestPrefixIndex(endIndex, cParams.windowLog);
    final int prefixLowest = base + prefixLowestIndex;
    final int iend = istart + srcSize;
    final int ilimit = iend - HASH_READ_SIZE;
    final int kStepIncr = 1 << K_SEARCH_STRENGTH;

    int anchor = istart;
    int offset1 = rep[0];
    int offset2 = rep[1];
    int offsetSaved1 = 0;
    int offsetSaved2 = 0;
    int mLength;
    int offset;
    int curr = 0;
    int nextStep;
    int step;
    int hl0;
    int hl1 = 0;
    int idxl0;
    int idxl1 = 0;
    int matchl0;
    int matchs0 = 0;
    int matchl1 = 0;
    int ip = istart;
    int ip1;

    ip += (ip == prefixLowest) ? 1 : 0;
    {
      int current = ip - base;
      int windowLow = ms.getLowestPrefixIndex(current, cParams.windowLog);
      int maxRep = current - windowLow;
      if (offset2 > maxRep) {
        offsetSaved2 = offset2;
        offset2 = 0;
      }
      if (offset1 > maxRep) {
        offsetSaved1 = offset1;
        offset1 = 0;
      }
    }

    while (true) {
      step = 1;
      nextStep = ip + kStepIncr;
      ip1 = ip + step;
      if (ip1 > ilimit) {
        break;
      }
      long w0 = readLE64(b, ip);
      hl0 = hashWord(w0, multiplierL, postShiftL);
      idxl0 = hashLong[hl0];
      matchl0 = base + idxl0;

      // 0: nothing found, 1: repcode stored, 2: long match at ip, 3: short match at ip
      int outcome = 0;
      do {
        int hs0 = hashWord(w0, multiplierS, postShiftS);
        int idxs0 = hashSmall[hs0];
        curr = ip - base;
        matchs0 = base + idxs0;
        hashLong[hl0] = curr;
        hashSmall[hs0] = curr;

        if (offset1 > 0 && readLE32(b, ip + 1 - offset1) == (int) (w0 >>> 8)) {
          outcome = 1;
          break;
        }
        final long w1 = readLE64(b, ip1);
        hl1 = hashWord(w1, multiplierL, postShiftL);
        {
          // all ones when the entry is below the prefix; indexes are below 2^30
          final int invalid = (idxl0 - prefixLowestIndex) >> 31;
          final int address = (matchl0 & ~invalid) | ((ip + 1) & invalid);
          if (((readLE64(b, address) ^ w0) | invalid) == 0) {
            outcome = 2;
            break;
          }
        }
        idxl1 = hashLong[hl1];
        matchl1 = base + idxl1;
        {
          final int invalid = (idxs0 - prefixLowestIndex) >> 31;
          final int address = (matchs0 & ~invalid) | ((ip + 1) & invalid);
          if (((readLE32(b, address) ^ (int) w0) | invalid) == 0) {
            outcome = 3;
            break;
          }
        }
        if (ip1 >= nextStep) {
          step++;
          nextStep += kStepIncr;
        }
        ip = ip1;
        ip1 += step;
        w0 = w1;
        hl0 = hl1;
        idxl0 = idxl1;
        matchl0 = matchl1;
      } while (ip1 <= ilimit);

      if (outcome == 0) {
        break;
      }
      if (outcome == 1) {
        mLength = count(b, ip + 1 + 4, ip + 1 + 4 - offset1, iend) + 4;
        ip++;
        seqStore.storeSeq(ip - anchor, b, anchor, repcodeToOffBase(1), mLength);
      } else {
        if (outcome == 2) {
          mLength = count(b, ip + 8, matchl0 + 8, iend) + 8;
          offset = ip - matchl0;
          while (ip > anchor && matchl0 > prefixLowest && b[ip - 1] == b[matchl0 - 1]) {
            ip--;
            matchl0--;
            mLength++;
          }
        } else {
          // _search_next_long
          mLength = count(b, ip + 4, matchs0 + 4, iend) + 4;
          offset = ip - matchs0;
          if (idxl1 > prefixLowestIndex && readLE64(b, matchl1) == readLE64(b, ip1)) {
            int l1len = count(b, ip1 + 8, matchl1 + 8, iend) + 8;
            if (l1len > mLength) {
              ip = ip1;
              mLength = l1len;
              offset = ip - matchl1;
              matchs0 = matchl1;
            }
          }
          while (ip > anchor && matchs0 > prefixLowest && b[ip - 1] == b[matchs0 - 1]) {
            ip--;
            matchs0--;
            mLength++;
          }
        }
        // _match_found
        offset2 = offset1;
        offset1 = offset;
        if (step < 4) {
          hashLong[hl1] = ip1 - base;
        }
        seqStore.storeSeq(ip - anchor, b, anchor, offsetToOffBase(offset), mLength);
      }

      // _match_stored
      ip += mLength;
      anchor = ip;
      if (ip <= ilimit) {
        int indexToInsert = curr + 2;
        final long wi = readLE64(b, base + indexToInsert);
        hashLong[hashWord(wi, multiplierL, postShiftL)] = indexToInsert;
        hashLong[hashWord(readLE64(b, ip - 2), multiplierL, postShiftL)] = ip - 2 - base;
        hashSmall[hashWord(wi, multiplierS, postShiftS)] = indexToInsert;
        hashSmall[hashWord(readLE64(b, ip - 1), multiplierS, postShiftS)] = ip - 1 - base;
        while (ip <= ilimit && offset2 > 0 && readLE32(b, ip) == readLE32(b, ip - offset2)) {
          int rLength = count(b, ip + 4, ip + 4 - offset2, iend) + 4;
          int tmpOff = offset2;
          offset2 = offset1;
          offset1 = tmpOff;
          final long wr = readLE64(b, ip);
          hashSmall[hashWord(wr, multiplierS, postShiftS)] = ip - base;
          hashLong[hashWord(wr, multiplierL, postShiftL)] = ip - base;
          seqStore.storeSeq(0, b, anchor, repcodeToOffBase(1), rLength);
          ip += rLength;
          anchor = ip;
        }
      }
    }

    // _cleanup
    offsetSaved2 = (offsetSaved1 != 0 && offset1 != 0) ? offsetSaved1 : offsetSaved2;
    rep[0] = offset1 != 0 ? offset1 : offsetSaved1;
    rep[1] = offset2 != 0 ? offset2 : offsetSaved2;
    return iend - anchor;
  }
}
