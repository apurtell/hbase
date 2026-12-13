/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (lib/compress/zstd_lazy.c and the binary
 * tree of lib/compress/zstd_opt.c).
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.K_SEARCH_STRENGTH;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_REP_NUM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.count;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.hash3;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.hash3Ptr;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.hashPtr;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.hashPtrSalted;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.highbit32;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.offBaseIsOffset;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.offBaseToOffset;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.offsetToOffBase;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.readLE32;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.readLE64;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.repcodeToOffBase;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * The lazy family of block compressors (greedy, lazy, lazy2 and btlazy2) for a single segment
 * without dictionary, with their match finders: the row-based match finder (ZSTD_RowFindBestMatch),
 * the hash chain (ZSTD_HcFindBestMatch), and the binary tree of the optimal parser (ZSTD_insertBt1,
 * ZSTD_insertBtAndGetAllMatches), which is also used by {@link ZstdOptParser}.
 * <p>
 * As in the reference, greedy, lazy and lazy2 use the row-based match finder when windowLog is
 * above 14 and the hash chain otherwise. Tags in a row are compared eight at a time within a long,
 * the portable form of the reference's SIMD comparison, which gives the same candidates. The hash
 * salt is the one of a newly created reference context.
 * <p>
 * One match finder choice differs from the reference: btlazy2 uses the binary tree of the optimal
 * parser in place of the reference's deferred-sort binary tree. Both are binary trees over the same
 * window and give similar candidates, but output for btlazy2 is not byte-identical with the
 * reference.
 */
@InterfaceAudience.Private
final class ZstdLazyMatchFinders {

  static final int SEARCH_HC = 0;
  static final int SEARCH_BT = 1;
  static final int SEARCH_ROW = 2;
  private static final int K_LAZY_SKIPPING_STEP = 8;

  static final int ZSTD_ROW_HASH_TAG_BITS = 8;
  private static final int ZSTD_ROW_HASH_TAG_MASK = (1 << ZSTD_ROW_HASH_TAG_BITS) - 1;
  static final int ZSTD_ROW_HASH_MAX_ENTRIES = 64;
  static final int ZSTD_ROW_HASH_CACHE_SIZE = 8;
  private static final int ZSTD_ROW_HASH_CACHE_MASK = ZSTD_ROW_HASH_CACHE_SIZE - 1;
  private static final long X01 = 0x0101010101010101L;
  private static final long X80 = 0x8080808080808080L;
  /** (~0 / 0x7F) >> 8, gathers the high bit of each byte of a long into the top byte */
  private static final long EXTRACT_MAGIC = Long.divideUnsigned(-1L, 0x7F) >>> 8;

  private ZstdLazyMatchFinders() {
  }

  /** True if the reference would use its row-based match finder for these parameters. */
  static boolean useRowMatchFinder(ZstdCParams cParams) {
    return cParams.strategy >= ZstdCParams.ZSTD_GREEDY && cParams.strategy <= ZstdCParams.ZSTD_LAZY2
      && cParams.windowLog > 14;
  }

  // ------------------------------------------------------------------------------------------
  // Row-based match finder (zstd_lazy.c)
  // ------------------------------------------------------------------------------------------

  /** ZSTD_row_nextIndex: the next insert position in a row, cycling backwards over [1, rowMask] */
  private static int rowNextIndex(byte[] tagTable, int tagRow, int rowMask) {
    int next = ((tagTable[tagRow] & 0xFF) - 1) & rowMask;
    next += (next == 0) ? rowMask : 0;
    tagTable[tagRow] = (byte) next;
    return next;
  }

  /** ZSTD_row_fillHashCache: iLimit is a position in src */
  private static void rowFillHashCache(ZstdMatchState ms, int mls, int idx, int iLimit) {
    final int base = ms.base;
    final int hashBits = ms.rowHashLog + ZSTD_ROW_HASH_TAG_BITS;
    final int maxElemsToPrefetch = (base + idx) > iLimit ? 0 : iLimit - (base + idx) + 1;
    final int lim = idx + Math.min(ZSTD_ROW_HASH_CACHE_SIZE, maxElemsToPrefetch);
    for (; idx < lim; ++idx) {
      ms.hashCache[idx & ZSTD_ROW_HASH_CACHE_MASK] =
        hashPtrSalted(ms.src, base + idx, hashBits, mls, ms.hashSalt);
    }
  }

  /**
   * ZSTD_row_nextCachedHash: returns the hash of index idx and replaces it in the cache with the
   * hash of index idx + ZSTD_ROW_HASH_CACHE_SIZE.
   */
  private static int rowNextCachedHash(ZstdMatchState ms, int idx, int mls) {
    final int newHash = hashPtrSalted(ms.src, ms.base + idx + ZSTD_ROW_HASH_CACHE_SIZE,
      ms.rowHashLog + ZSTD_ROW_HASH_TAG_BITS, mls, ms.hashSalt);
    final int slot = idx & ZSTD_ROW_HASH_CACHE_MASK;
    final int hash = ms.hashCache[slot];
    ms.hashCache[slot] = newHash;
    return hash;
  }

  /** ZSTD_row_update_internalImpl, with the hash cache */
  private static void rowUpdateInternalImpl(ZstdMatchState ms, int updateStartIdx, int updateEndIdx,
    int mls, int rowLog, int rowMask) {
    final int[] hashTable = ms.hashTable;
    final byte[] tagTable = ms.tagTable;
    for (; updateStartIdx < updateEndIdx; ++updateStartIdx) {
      final int hash = rowNextCachedHash(ms, updateStartIdx, mls);
      final int relRow = (hash >>> ZSTD_ROW_HASH_TAG_BITS) << rowLog;
      final int pos = rowNextIndex(tagTable, relRow, rowMask);
      tagTable[relRow + pos] = (byte) (hash & ZSTD_ROW_HASH_TAG_MASK);
      hashTable[relRow + pos] = updateStartIdx;
    }
  }

  /**
   * ZSTD_row_update_internal: inserts positions up to ip, skipping the middle of very long matches.
   */
  private static void rowUpdateInternal(ZstdMatchState ms, int ip, int mls, int rowLog,
    int rowMask) {
    final int kSkipThreshold = 384;
    final int kMaxMatchStartPositionsToUpdate = 96;
    final int kMaxMatchEndPositionsToUpdate = 32;
    int idx = ms.nextToUpdate;
    final int target = ip - ms.base;
    if (Integer.compareUnsigned(target - idx, kSkipThreshold) > 0) {
      final int bound = idx + kMaxMatchStartPositionsToUpdate;
      rowUpdateInternalImpl(ms, idx, bound, mls, rowLog, rowMask);
      idx = target - kMaxMatchEndPositionsToUpdate;
      rowFillHashCache(ms, mls, idx, ip + 1);
    }
    rowUpdateInternalImpl(ms, idx, target, mls, rowLog, rowMask);
    ms.nextToUpdate = target;
  }

  /**
   * ZSTD_row_getMatchMask (the SWAR form, little endian): bit i of the result is set when the tag
   * at row position (headGrouped + i) mod rowEntries equals tag.
   */
  private static long rowGetMatchMask(byte[] tagTable, int tagRow, int tag, int headGrouped,
    int rowEntries) {
    final long splatChar = (tag & 0xFF) * X01;
    long matches = 0;
    int i = rowEntries - 8;
    do {
      long chunk = readLE64(tagTable, tagRow + i);
      chunk ^= splatChar;
      chunk = (((chunk | X80) - X01) | chunk) & X80;
      matches <<= 8;
      matches |= (chunk * EXTRACT_MAGIC) >>> 56;
      i -= 8;
    } while (i >= 0);
    matches = ~matches;
    if (rowEntries == 16) {
      int m = (int) (matches & 0xFFFF);
      int count = headGrouped & 0x0F;
      return ((m >>> count) | (m << ((-count) & 0x0F))) & 0xFFFFL;
    } else if (rowEntries == 32) {
      return Integer.rotateRight((int) matches, headGrouped & 0x1F) & 0xFFFFFFFFL;
    } else {
      return Long.rotateRight(matches, headGrouped & 0x3F);
    }
  }

  /** ZSTD_RowFindBestMatch (noDict); offBasePtr[0] receives the offBase of the best match */
  static int rowFindBestMatch(ZstdMatchState ms, int ip, int iLimit, int[] offBasePtr, int mls,
    int rowLog) {
    final ZstdCParams cParams = ms.cParams;
    final byte[] b = ms.src;
    final int[] hashTable = ms.hashTable;
    final byte[] tagTable = ms.tagTable;
    final int base = ms.base;
    final int curr = ip - base;
    final int lowLimit = ms.getLowestMatchIndex(curr, cParams.windowLog);
    final int rowEntries = 1 << rowLog;
    final int rowMask = rowEntries - 1;
    final int cappedSearchLog = Math.min(cParams.searchLog, rowLog);
    final int[] matchBuffer = ms.matchBuffer;
    int nbAttempts = 1 << cappedSearchLog;
    int ml = 4 - 1;
    int hash;

    if (!ms.lazySkipping) {
      rowUpdateInternal(ms, ip, mls, rowLog, rowMask);
      hash = rowNextCachedHash(ms, curr, mls);
    } else {
      // in lazy skipping mode only searched positions are inserted, and the cache is not kept
      hash = hashPtrSalted(b, ip, ms.rowHashLog + ZSTD_ROW_HASH_TAG_BITS, mls, ms.hashSalt);
      ms.nextToUpdate = curr;
    }

    final int relRow = (hash >>> ZSTD_ROW_HASH_TAG_BITS) << rowLog;
    final int tag = hash & ZSTD_ROW_HASH_TAG_MASK;
    final int headGrouped = (tagTable[relRow] & 0xFF) & rowMask;
    int numMatches = 0;
    long matches = rowGetMatchMask(tagTable, relRow, tag, headGrouped, rowEntries);
    for (; matches != 0 && nbAttempts > 0; matches &= matches - 1) {
      final int matchPos = (headGrouped + Long.numberOfTrailingZeros(matches)) & rowMask;
      final int matchIndex = hashTable[relRow + matchPos];
      if (matchPos == 0) {
        continue;
      }
      if (matchIndex < lowLimit) {
        break;
      }
      matchBuffer[numMatches++] = matchIndex;
      --nbAttempts;
    }

    // insert the current position too, saving one step of the next update
    {
      final int pos = rowNextIndex(tagTable, relRow, rowMask);
      tagTable[relRow + pos] = (byte) tag;
      hashTable[relRow + pos] = ms.nextToUpdate++;
    }

    for (int currMatch = 0; currMatch < numMatches; ++currMatch) {
      final int matchIndex = matchBuffer[currMatch];
      final int match = base + matchIndex;
      int currentMl = 0;
      if (readLE32(b, match + ml - 3) == readLE32(b, ip + ml - 3)) {
        currentMl = count(b, ip, match, iLimit);
      }
      if (currentMl > ml) {
        ml = currentMl;
        offBasePtr[0] = offsetToOffBase(curr - matchIndex);
        if (ip + currentMl == iLimit) {
          break;
        }
      }
    }
    return ml;
  }

  // ------------------------------------------------------------------------------------------
  // Hash chain (zstd_lazy.c)
  // ------------------------------------------------------------------------------------------

  /** ZSTD_insertAndFindFirstIndex_internal */
  static int hcInsertAndFindFirstIndex(ZstdMatchState ms, int ip, int mls) {
    final byte[] b = ms.src;
    final int[] hashTable = ms.hashTable;
    final int hashLog = ms.cParams.hashLog;
    final int[] chainTable = ms.chainTable;
    final int chainMask = (1 << ms.cParams.chainLog) - 1;
    final int base = ms.base;
    final int target = ip - base;
    int idx = ms.nextToUpdate;
    while (idx < target) {
      int h = hashPtr(b, base + idx, hashLog, mls);
      chainTable[idx & chainMask] = hashTable[h];
      hashTable[h] = idx;
      idx++;
      if (ms.lazySkipping) {
        break;
      }
    }
    ms.nextToUpdate = target;
    return hashTable[hashPtr(b, ip, hashLog, mls)];
  }

  /** ZSTD_HcFindBestMatch (noDict); offBasePtr[0] receives the offBase of the best match */
  static int hcFindBestMatch(ZstdMatchState ms, int ip, int iLimit, int[] offBasePtr) {
    final ZstdCParams cParams = ms.cParams;
    final byte[] b = ms.src;
    final int[] chainTable = ms.chainTable;
    final int chainSize = 1 << cParams.chainLog;
    final int chainMask = chainSize - 1;
    final int base = ms.base;
    final int curr = ip - base;
    final int lowLimit = ms.getLowestMatchIndex(curr, cParams.windowLog);
    final int minChain = curr > chainSize ? curr - chainSize : 0;
    final int mls = Math.max(4, Math.min(cParams.minMatch, 6));
    int nbAttempts = 1 << cParams.searchLog;
    int ml = 4 - 1;

    int matchIndex = hcInsertAndFindFirstIndex(ms, ip, mls);
    for (; matchIndex >= lowLimit && nbAttempts > 0; nbAttempts--) {
      int currentMl = 0;
      int match = base + matchIndex;
      if (readLE32(b, match + ml - 3) == readLE32(b, ip + ml - 3)) {
        currentMl = count(b, ip, match, iLimit);
      }
      if (currentMl > ml) {
        ml = currentMl;
        offBasePtr[0] = offsetToOffBase(curr - matchIndex);
        if (ip + currentMl == iLimit) {
          break;
        }
      }
      if (matchIndex <= minChain) {
        break;
      }
      matchIndex = chainTable[matchIndex & chainMask];
    }
    return ml;
  }

  // ------------------------------------------------------------------------------------------
  // Binary tree (zstd_opt.c)
  // ------------------------------------------------------------------------------------------

  /** ZSTD_insertBt1 (noDict): returns the number of positions that may be skipped. */
  private static int insertBt1(ZstdMatchState ms, int ip, int iend, int target, int mls) {
    final ZstdCParams cParams = ms.cParams;
    final byte[] b = ms.src;
    final int[] hashTable = ms.hashTable;
    final int hashLog = cParams.hashLog;
    final int h = hashPtr(b, ip, hashLog, mls);
    final int[] bt = ms.chainTable;
    final int btLog = cParams.chainLog - 1;
    final int btMask = (1 << btLog) - 1;
    int matchIndex = hashTable[h];
    int commonLengthSmaller = 0;
    int commonLengthLarger = 0;
    final int base = ms.base;
    final int curr = ip - base;
    final int btLow = btMask >= curr ? 0 : curr - btMask;
    int smallerPtr = 2 * (curr & btMask);
    int largerPtr = smallerPtr + 1;
    final int windowLow = ms.getLowestMatchIndex(target, cParams.windowLog);
    int matchEndIdx = curr + 8 + 1;
    int bestLength = 8;
    int nbCompares = 1 << cParams.searchLog;

    hashTable[h] = curr;
    for (; nbCompares != 0 && matchIndex >= windowLow; --nbCompares) {
      int nextPtr = 2 * (matchIndex & btMask);
      int matchLength = Math.min(commonLengthSmaller, commonLengthLarger);
      int match = base + matchIndex;
      matchLength += count(b, ip + matchLength, match + matchLength, iend);
      if (matchLength > bestLength) {
        bestLength = matchLength;
        if (matchLength > matchEndIdx - matchIndex) {
          matchEndIdx = matchIndex + matchLength;
        }
      }
      if (ip + matchLength == iend) {
        break;
      }
      if ((b[match + matchLength] & 0xFF) < (b[ip + matchLength] & 0xFF)) {
        if (smallerPtr >= 0) {
          bt[smallerPtr] = matchIndex;
        }
        commonLengthSmaller = matchLength;
        if (matchIndex <= btLow) {
          smallerPtr = -1;
          break;
        }
        smallerPtr = nextPtr + 1;
        matchIndex = bt[nextPtr + 1];
      } else {
        if (largerPtr >= 0) {
          bt[largerPtr] = matchIndex;
        }
        commonLengthLarger = matchLength;
        if (matchIndex <= btLow) {
          largerPtr = -1;
          break;
        }
        largerPtr = nextPtr;
        matchIndex = bt[nextPtr];
      }
    }
    if (smallerPtr >= 0) {
      bt[smallerPtr] = 0;
    }
    if (largerPtr >= 0) {
      bt[largerPtr] = 0;
    }
    int positions = 0;
    if (bestLength > 384) {
      positions = Math.min(192, bestLength - 384);
    }
    return Math.max(positions, matchEndIdx - (curr + 8));
  }

  /** ZSTD_updateTree_internal */
  static void updateTree(ZstdMatchState ms, int ip, int iend, int mls) {
    final int base = ms.base;
    final int target = ip - base;
    int idx = ms.nextToUpdate;
    while (idx < target) {
      int forward = insertBt1(ms, base + idx, iend, target, mls);
      idx += forward;
    }
    ms.nextToUpdate = target;
  }

  /** ZSTD_insertAndFindFirstIndexHash3 */
  private static int insertAndFindFirstIndexHash3(ZstdMatchState ms, int[] nextToUpdate3, int ip) {
    final int[] hashTable3 = ms.hashTable3;
    final int hashLog3 = ms.hashLog3;
    final byte[] b = ms.src;
    final int base = ms.base;
    int idx = nextToUpdate3[0];
    final int target = ip - base;
    final int hash3 = hash3Ptr(b, ip, hashLog3);
    while (idx < target) {
      hashTable3[hash3Ptr(b, base + idx, hashLog3)] = idx;
      idx++;
    }
    nextToUpdate3[0] = target;
    return hashTable3[hash3];
  }

  private static boolean readMinMatchEquals(byte[] b, int p1, int p2, int minMatch) {
    if (minMatch == 3) {
      return (readLE32(b, p1) << 8) == (readLE32(b, p2) << 8);
    }
    return readLE32(b, p1) == readLE32(b, p2);
  }

  /**
   * ZSTD_insertBtAndGetAllMatches (noDict): inserts ip in the binary tree and collects matches of
   * increasing length into matchOff/matchLen, returning their number. When checkReps is set the
   * repeat offsets are tried first, as the optimal parser does.
   */
  static int insertBtAndGetAllMatches(int[] matchOff, int[] matchLen, ZstdMatchState ms,
    int[] nextToUpdate3, int ip, int iLimit, boolean checkReps, int[] rep, int ll0,
    int lengthToBeat, int mls) {
    final ZstdCParams cParams = ms.cParams;
    final int sufficientLen = Math.min(cParams.targetLength, ZstdOptParser.ZSTD_OPT_NUM - 1);
    final byte[] b = ms.src;
    final int base = ms.base;
    final int curr = ip - base;
    final int hashLog = cParams.hashLog;
    final int minMatch = (mls == 3) ? 3 : 4;
    final int[] hashTable = ms.hashTable;
    final int h = hashPtr(b, ip, hashLog, mls);
    int matchIndex = hashTable[h];
    final int[] bt = ms.chainTable;
    final int btLog = cParams.chainLog - 1;
    final int btMask = (1 << btLog) - 1;
    int commonLengthSmaller = 0;
    int commonLengthLarger = 0;
    final int dictLimit = ms.dictLimit;
    final int btLow = btMask >= curr ? 0 : curr - btMask;
    final int windowLow = ms.getLowestMatchIndex(curr, cParams.windowLog);
    final int matchLow = windowLow != 0 ? windowLow : 1;
    int smallerPtr = 2 * (curr & btMask);
    int largerPtr = 2 * (curr & btMask) + 1;
    int matchEndIdx = curr + 8 + 1;
    int mnum = 0;
    int nbCompares = 1 << cParams.searchLog;
    int bestLength = lengthToBeat - 1;

    if (checkReps) {
      final int lastR = ZSTD_REP_NUM + ll0;
      for (int repCode = ll0; repCode < lastR; repCode++) {
        int repOffset = (repCode == ZSTD_REP_NUM) ? (rep[0] - 1) : rep[repCode];
        int repIndex = curr - repOffset;
        int repLen = 0;
        if (Integer.compareUnsigned(repOffset - 1, curr - dictLimit) < 0) {
          if (repIndex >= windowLow && readMinMatchEquals(b, ip, ip - repOffset, minMatch)) {
            repLen = count(b, ip + minMatch, ip + minMatch - repOffset, iLimit) + minMatch;
          }
        }
        if (repLen > bestLength) {
          bestLength = repLen;
          matchOff[mnum] = repcodeToOffBase(repCode - ll0 + 1);
          matchLen[mnum] = repLen;
          mnum++;
          if (repLen > sufficientLen || ip + repLen == iLimit) {
            return mnum;
          }
        }
      }
    }

    if (mls == 3 && bestLength < mls) {
      int matchIndex3 = insertAndFindFirstIndexHash3(ms, nextToUpdate3, ip);
      if (matchIndex3 >= matchLow && curr - matchIndex3 < (1 << 18)) {
        int mlen = count(b, ip, base + matchIndex3, iLimit);
        if (mlen >= mls) {
          bestLength = mlen;
          matchOff[0] = offsetToOffBase(curr - matchIndex3);
          matchLen[0] = mlen;
          mnum = 1;
          if (mlen > sufficientLen || ip + mlen == iLimit) {
            ms.nextToUpdate = curr + 1;
            return 1;
          }
        }
      }
    }

    hashTable[h] = curr;
    for (; nbCompares != 0 && matchIndex >= matchLow; --nbCompares) {
      int nextPtr = 2 * (matchIndex & btMask);
      int matchLength = Math.min(commonLengthSmaller, commonLengthLarger);
      int match = base + matchIndex;
      matchLength += count(b, ip + matchLength, match + matchLength, iLimit);
      if (matchLength > bestLength) {
        if (matchLength > matchEndIdx - matchIndex) {
          matchEndIdx = matchIndex + matchLength;
        }
        bestLength = matchLength;
        matchOff[mnum] = offsetToOffBase(curr - matchIndex);
        matchLen[mnum] = matchLength;
        mnum++;
        if (matchLength > ZstdOptParser.ZSTD_OPT_NUM || ip + matchLength == iLimit) {
          break;
        }
      }
      if ((b[match + matchLength] & 0xFF) < (b[ip + matchLength] & 0xFF)) {
        if (smallerPtr >= 0) {
          bt[smallerPtr] = matchIndex;
        }
        commonLengthSmaller = matchLength;
        if (matchIndex <= btLow) {
          smallerPtr = -1;
          break;
        }
        smallerPtr = nextPtr + 1;
        matchIndex = bt[nextPtr + 1];
      } else {
        if (largerPtr >= 0) {
          bt[largerPtr] = matchIndex;
        }
        commonLengthLarger = matchLength;
        if (matchIndex <= btLow) {
          largerPtr = -1;
          break;
        }
        largerPtr = nextPtr;
        matchIndex = bt[nextPtr];
      }
    }
    if (smallerPtr >= 0) {
      bt[smallerPtr] = 0;
    }
    if (largerPtr >= 0) {
      bt[largerPtr] = 0;
    }
    ms.nextToUpdate = matchEndIdx - 8;
    return mnum;
  }

  /** ZSTD_btGetAllMatches_internal (noDict) */
  static int btGetAllMatches(int[] matchOff, int[] matchLen, ZstdMatchState ms, int[] nextToUpdate3,
    int ip, int iHighLimit, int[] rep, int ll0, int lengthToBeat, int mls) {
    if (ip < ms.base + ms.nextToUpdate) {
      return 0;
    }
    updateTree(ms, ip, iHighLimit, mls);
    return insertBtAndGetAllMatches(matchOff, matchLen, ms, nextToUpdate3, ip, iHighLimit, true,
      rep, ll0, lengthToBeat, mls);
  }

  /** Binary tree best match for btlazy2: the longest match found at ip, without repcodes. */
  private static int btFindBestMatch(ZstdMatchState ms, int ip, int iLimit, int[] offBasePtr,
    int[] matchOff, int[] matchLen) {
    final int mls = Math.max(4, Math.min(ms.cParams.minMatch, 6));
    if (ip < ms.base + ms.nextToUpdate) {
      return 0;
    }
    updateTree(ms, ip, iLimit, mls);
    int n =
      insertBtAndGetAllMatches(matchOff, matchLen, ms, null, ip, iLimit, false, null, 0, 4, mls);
    if (n == 0) {
      return 0;
    }
    offBasePtr[0] = matchOff[n - 1];
    return matchLen[n - 1];
  }

  // ------------------------------------------------------------------------------------------
  // Lazy parser (ZSTD_compressBlock_lazy_generic, noDict)
  // ------------------------------------------------------------------------------------------

  /**
   * searchMethod: SEARCH_ROW, SEARCH_HC or SEARCH_BT; depth: 0 greedy, 1 lazy, 2 lazy2 and btlazy2
   */
  @SuppressWarnings("checkstyle:MethodLength")
  static int compressBlockLazyGeneric(ZstdMatchState ms, ZstdSeqStore seqStore, int[] rep,
    int istart, int srcSize, int searchMethod, int depth) {
    final byte[] b = ms.src;
    final int base = ms.base;
    final int iend = istart + srcSize;
    final boolean rowHash = searchMethod == SEARCH_ROW;
    final int ilimit = rowHash ? iend - 8 - ZSTD_ROW_HASH_CACHE_SIZE : iend - 8;
    final int prefixLowestIndex = ms.dictLimit;
    final int prefixLowest = base + prefixLowestIndex;
    final int mls = Math.max(4, Math.min(ms.cParams.minMatch, 6));
    final int rowLog = Math.max(4, Math.min(ms.cParams.searchLog, 6));
    final boolean bt = searchMethod == SEARCH_BT;
    if (bt && ms.btMatchOff == null) {
      ms.btMatchOff = new int[ZstdOptParser.ZSTD_OPT_NUM + 3];
      ms.btMatchLen = new int[ZstdOptParser.ZSTD_OPT_NUM + 3];
    }
    final int[] matchOff = ms.btMatchOff;
    final int[] matchLen = ms.btMatchLen;
    final int[] found = ms.offBaseFound;

    int ip = istart;
    int anchor = istart;
    int offset1 = rep[0];
    int offset2 = rep[1];
    int offsetSaved1 = 0;
    int offsetSaved2 = 0;

    ip += (ip == prefixLowest) ? 1 : 0;
    {
      int curr = ip - base;
      int windowLow = ms.getLowestPrefixIndex(curr, ms.cParams.windowLog);
      int maxRep = curr - windowLow;
      if (offset2 > maxRep) {
        offsetSaved2 = offset2;
        offset2 = 0;
      }
      if (offset1 > maxRep) {
        offsetSaved1 = offset1;
        offset1 = 0;
      }
    }
    ms.lazySkipping = false;
    if (rowHash) {
      rowFillHashCache(ms, mls, ms.nextToUpdate, ilimit);
    }

    while (ip < ilimit) {
      int matchLength = 0;
      int offBase = repcodeToOffBase(1);
      int start = ip + 1;
      boolean storeNow = false;

      if (offset1 > 0 && readLE32(b, ip + 1 - offset1) == readLE32(b, ip + 1)) {
        matchLength = count(b, ip + 1 + 4, ip + 1 + 4 - offset1, iend) + 4;
        if (depth == 0) {
          storeNow = true;
        }
      }

      if (!storeNow) {
        found[0] = 999999999;
        int ml2 = searchMax(ms, ip, iend, found, searchMethod, mls, rowLog, matchOff, matchLen);
        if (ml2 > matchLength) {
          matchLength = ml2;
          start = ip;
          offBase = found[0];
        }

        if (matchLength < 4) {
          int step = ((ip - anchor) >> K_SEARCH_STRENGTH) + 1;
          ip += step;
          ms.lazySkipping = step > K_LAZY_SKIPPING_STEP;
          continue;
        }

        if (depth >= 1) {
          while (ip < ilimit) {
            ip++;
            if (offBase != 0 && offset1 > 0 && readLE32(b, ip) == readLE32(b, ip - offset1)) {
              int mlRep = count(b, ip + 4, ip + 4 - offset1, iend) + 4;
              int gain2 = mlRep * 3;
              int gain1 = matchLength * 3 - highbit32(offBase) + 1;
              if (mlRep >= 4 && gain2 > gain1) {
                matchLength = mlRep;
                offBase = repcodeToOffBase(1);
                start = ip;
              }
            }
            {
              found[0] = 999999999;
              int ml2b =
                searchMax(ms, ip, iend, found, searchMethod, mls, rowLog, matchOff, matchLen);
              int gain2 = ml2b * 4 - highbit32(found[0]);
              int gain1 = matchLength * 4 - highbit32(offBase) + 4;
              if (ml2b >= 4 && gain2 > gain1) {
                matchLength = ml2b;
                offBase = found[0];
                start = ip;
                continue;
              }
            }
            if (depth == 2 && ip < ilimit) {
              ip++;
              if (offBase != 0 && offset1 > 0 && readLE32(b, ip) == readLE32(b, ip - offset1)) {
                int mlRep = count(b, ip + 4, ip + 4 - offset1, iend) + 4;
                int gain2 = mlRep * 4;
                int gain1 = matchLength * 4 - highbit32(offBase) + 1;
                if (mlRep >= 4 && gain2 > gain1) {
                  matchLength = mlRep;
                  offBase = repcodeToOffBase(1);
                  start = ip;
                }
              }
              {
                found[0] = 999999999;
                int ml2c =
                  searchMax(ms, ip, iend, found, searchMethod, mls, rowLog, matchOff, matchLen);
                int gain2 = ml2c * 4 - highbit32(found[0]);
                int gain1 = matchLength * 4 - highbit32(offBase) + 7;
                if (ml2c >= 4 && gain2 > gain1) {
                  matchLength = ml2c;
                  offBase = found[0];
                  start = ip;
                  continue;
                }
              }
            }
            break;
          }
        }

        // catch up
        if (offBaseIsOffset(offBase)) {
          int offset = offBaseToOffset(offBase);
          while (
            start > anchor && start - offset > prefixLowest && b[start - 1] == b[start - 1 - offset]
          ) {
            start--;
            matchLength++;
          }
          offset2 = offset1;
          offset1 = offset;
        }
      }

      // store sequence
      seqStore.storeSeq(start - anchor, b, anchor, offBase, matchLength);
      ip = start + matchLength;
      anchor = ip;
      if (ms.lazySkipping) {
        // a match ends lazy skipping mode; refill the hash cache
        if (rowHash) {
          rowFillHashCache(ms, mls, ms.nextToUpdate, ilimit);
        }
        ms.lazySkipping = false;
      }

      // check immediate repcode
      while (ip <= ilimit && offset2 > 0 && readLE32(b, ip) == readLE32(b, ip - offset2)) {
        matchLength = count(b, ip + 4, ip + 4 - offset2, iend) + 4;
        int tmp = offset2;
        offset2 = offset1;
        offset1 = tmp;
        seqStore.storeSeq(0, b, anchor, repcodeToOffBase(1), matchLength);
        ip += matchLength;
        anchor = ip;
      }
    }

    offsetSaved2 = (offsetSaved1 != 0 && offset1 != 0) ? offsetSaved1 : offsetSaved2;
    rep[0] = offset1 != 0 ? offset1 : offsetSaved1;
    rep[1] = offset2 != 0 ? offset2 : offsetSaved2;
    return iend - anchor;
  }

  /** ZSTD_searchMax (noDict) */
  private static int searchMax(ZstdMatchState ms, int ip, int iend, int[] offBasePtr,
    int searchMethod, int mls, int rowLog, int[] matchOff, int[] matchLen) {
    if (searchMethod == SEARCH_ROW) {
      return rowFindBestMatch(ms, ip, iend, offBasePtr, mls, rowLog);
    }
    if (searchMethod == SEARCH_BT) {
      return btFindBestMatch(ms, ip, iend, offBasePtr, matchOff, matchLen);
    }
    return hcFindBestMatch(ms, ip, iend, offBasePtr);
  }
}
