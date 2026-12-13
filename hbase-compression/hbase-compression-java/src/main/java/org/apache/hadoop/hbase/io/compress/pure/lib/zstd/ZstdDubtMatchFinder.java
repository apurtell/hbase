/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (the deferred-sort binary tree of
 * lib/compress/zstd_lazy.c).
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_DUBT_UNSORTED_MARK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.count;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.hashPtr;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.highbit32;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.offsetToOffBase;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * The match finder of btlazy2 (ZSTD_BtFindBestMatch, noDict): a binary tree over the window whose
 * insertions are deferred. Positions are first added to their hash bucket as a chain marked
 * unsorted (ZSTD_updateDUBT); a search sorts the unsorted candidates of its bucket into the tree
 * (ZSTD_insertDUBT1) and then descends the tree for the longest match (ZSTD_DUBT_findBestMatch).
 * The tree lives in the chain table, two entries per position: the smaller and the larger subtrees,
 * or for an unsorted position, the next candidate and the unsorted mark.
 * <p>
 * Indexes are relative to {@link ZstdMatchState#base}. A tree link is an index into the chain
 * table, with -1 standing for the dummy target of the reference.
 */
@InterfaceAudience.Private
final class ZstdDubtMatchFinder {

  private static final int DUMMY = -1;

  private ZstdDubtMatchFinder() {
  }

  /**
   * ZSTD_BtFindBestMatch: returns the length of the best match at position ip, and its offBase in
   * offBasePtr[0], which on entry holds the offBase that a match must beat; 0 if none.
   */
  static int btFindBestMatch(ZstdMatchState ms, int ip, int iLimit, int[] offBasePtr, int mls) {
    if (ip < ms.base + ms.nextToUpdate) {
      // skipped area
      return 0;
    }
    updateDubt(ms, ip, mls);
    return findBestMatch(ms, ip, iLimit, offBasePtr, mls);
  }

  /** ZSTD_updateDUBT: adds the positions up to ip to their hash chains, unsorted */
  private static void updateDubt(ZstdMatchState ms, int ip, int mls) {
    final byte[] b = ms.src;
    final int[] hashTable = ms.hashTable;
    final int hashLog = ms.cParams.hashLog;
    final int[] bt = ms.chainTable;
    final int btMask = (1 << (ms.cParams.chainLog - 1)) - 1;
    final int base = ms.base;
    final int target = ip - base;
    for (int idx = ms.nextToUpdate; idx < target; idx++) {
      int h = hashPtr(b, base + idx, hashLog, mls);
      int matchIndex = hashTable[h];
      int nextCandidate = 2 * (idx & btMask);
      hashTable[h] = idx;
      bt[nextCandidate] = matchIndex;
      bt[nextCandidate + 1] = ZSTD_DUBT_UNSORTED_MARK;
    }
    ms.nextToUpdate = target;
  }

  /** ZSTD_insertDUBT1: sorts one inserted but unsorted position into the tree */
  private static void insertDubt1(ZstdMatchState ms, int curr, int inputEnd, int nbCompares,
    int btLow) {
    final byte[] b = ms.src;
    final int[] bt = ms.chainTable;
    final int btMask = (1 << (ms.cParams.chainLog - 1)) - 1;
    final int base = ms.base;
    final int ip = base + curr;
    int commonLengthSmaller = 0;
    int commonLengthLarger = 0;
    int smallerPtr = 2 * (curr & btMask);
    int largerPtr = smallerPtr + 1;
    // this candidate is unsorted: the next sorted candidate is reached through smallerPtr, while
    // largerPtr holds the previous unsorted candidate, already saved and free to overwrite
    int matchIndex = bt[smallerPtr];
    final int windowValid = ms.lowLimit;
    final int maxDistance = 1 << ms.cParams.windowLog;
    final int windowLow = (curr - windowValid > maxDistance) ? curr - maxDistance : windowValid;

    for (; nbCompares != 0 && matchIndex > windowLow; --nbCompares) {
      int nextPtr = 2 * (matchIndex & btMask);
      int matchLength = Math.min(commonLengthSmaller, commonLengthLarger);
      int match = base + matchIndex;
      matchLength += count(b, ip + matchLength, match + matchLength, inputEnd);
      if (ip + matchLength == inputEnd) {
        // equal, so neither smaller nor larger: stop here to keep the tree consistent
        break;
      }
      if ((b[match + matchLength] & 0xFF) < (b[ip + matchLength] & 0xFF)) {
        // match is smaller than current
        bt[smallerPtr] = matchIndex;
        commonLengthSmaller = matchLength;
        if (matchIndex <= btLow) {
          smallerPtr = DUMMY;
          break;
        }
        smallerPtr = nextPtr + 1;
        matchIndex = bt[nextPtr + 1];
      } else {
        // match is larger than current
        bt[largerPtr] = matchIndex;
        commonLengthLarger = matchLength;
        if (matchIndex <= btLow) {
          largerPtr = DUMMY;
          break;
        }
        largerPtr = nextPtr;
        matchIndex = bt[nextPtr];
      }
    }
    if (smallerPtr != DUMMY) {
      bt[smallerPtr] = 0;
    }
    if (largerPtr != DUMMY) {
      bt[largerPtr] = 0;
    }
  }

  /** ZSTD_DUBT_findBestMatch, noDict */
  private static int findBestMatch(ZstdMatchState ms, int ip, int iend, int[] offBasePtr, int mls) {
    final byte[] b = ms.src;
    final ZstdCParams cParams = ms.cParams;
    final int[] hashTable = ms.hashTable;
    final int h = hashPtr(b, ip, cParams.hashLog, mls);
    int matchIndex = hashTable[h];
    final int base = ms.base;
    final int curr = ip - base;
    final int windowLow = ms.getLowestMatchIndex(curr, cParams.windowLog);
    final int[] bt = ms.chainTable;
    final int btMask = (1 << (cParams.chainLog - 1)) - 1;
    final int btLow = (btMask >= curr) ? 0 : curr - btMask;
    final int unsortLimit = Math.max(btLow, windowLow);

    int nextCandidate = 2 * (matchIndex & btMask);
    int unsortedMark = nextCandidate + 1;
    int nbCompares = 1 << cParams.searchLog;
    int nbCandidates = nbCompares;
    int previousCandidate = 0;

    // reach the end of the unsorted candidates list
    while (
      matchIndex > unsortLimit && bt[unsortedMark] == ZSTD_DUBT_UNSORTED_MARK && nbCandidates > 1
    ) {
      // the unsorted mark becomes a reversed chain, to move back up to the original position
      bt[unsortedMark] = previousCandidate;
      previousCandidate = matchIndex;
      matchIndex = bt[nextCandidate];
      nextCandidate = 2 * (matchIndex & btMask);
      unsortedMark = nextCandidate + 1;
      nbCandidates--;
    }

    // drop the last candidate if it is still unsorted
    if (matchIndex > unsortLimit && bt[unsortedMark] == ZSTD_DUBT_UNSORTED_MARK) {
      bt[nextCandidate] = 0;
      bt[unsortedMark] = 0;
    }

    // sort the stacked candidates, ending on index 0
    matchIndex = previousCandidate;
    while (matchIndex != 0) {
      int nextCandidateIdx = bt[2 * (matchIndex & btMask) + 1];
      insertDubt1(ms, matchIndex, iend, nbCandidates, unsortLimit);
      matchIndex = nextCandidateIdx;
      nbCandidates++;
    }

    // find the longest match
    int commonLengthSmaller = 0;
    int commonLengthLarger = 0;
    int smallerPtr = 2 * (curr & btMask);
    int largerPtr = smallerPtr + 1;
    int matchEndIdx = curr + 8 + 1;
    int bestLength = 0;

    matchIndex = hashTable[h];
    hashTable[h] = curr;

    for (; nbCompares != 0 && matchIndex > windowLow; --nbCompares) {
      int nextPtr = 2 * (matchIndex & btMask);
      int matchLength = Math.min(commonLengthSmaller, commonLengthLarger);
      int match = base + matchIndex;
      matchLength += count(b, ip + matchLength, match + matchLength, iend);

      if (matchLength > bestLength) {
        if (matchLength > matchEndIdx - matchIndex) {
          matchEndIdx = matchIndex + matchLength;
        }
        if (
          4 * (matchLength - bestLength)
              > highbit32(curr - matchIndex + 1) - highbit32(offBasePtr[0])
        ) {
          bestLength = matchLength;
          offBasePtr[0] = offsetToOffBase(curr - matchIndex);
        }
        if (ip + matchLength == iend) {
          // equal, so neither smaller nor larger: stop here to keep the tree consistent
          break;
        }
      }

      if ((b[match + matchLength] & 0xFF) < (b[ip + matchLength] & 0xFF)) {
        bt[smallerPtr] = matchIndex;
        commonLengthSmaller = matchLength;
        if (matchIndex <= btLow) {
          smallerPtr = DUMMY;
          break;
        }
        smallerPtr = nextPtr + 1;
        matchIndex = bt[nextPtr + 1];
      } else {
        bt[largerPtr] = matchIndex;
        commonLengthLarger = matchLength;
        if (matchIndex <= btLow) {
          largerPtr = DUMMY;
          break;
        }
        largerPtr = nextPtr;
        matchIndex = bt[nextPtr];
      }
    }
    if (smallerPtr != DUMMY) {
      bt[smallerPtr] = 0;
    }
    if (largerPtr != DUMMY) {
      bt[largerPtr] = 0;
    }
    // skip repetitive patterns
    ms.nextToUpdate = matchEndIdx - 8;
    return bestLength;
  }
}
