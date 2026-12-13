/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (ZSTD_MatchState_t and the window helpers
 * in lib/compress/zstd_compress_internal.h).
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_WINDOW_START_INDEX;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * Match finder state for one frame (ZSTD_MatchState_t with its ZSTD_window_t). The input of a frame
 * is one contiguous region of {@link #src}; index {@code i} designates the byte at position
 * {@code base + i}, and the first input byte has index ZSTD_WINDOW_START_INDEX, as in the
 * reference. There is no dictionary and no extDict segment, so dictLimit stays at the first index
 * and only lowLimit moves, when the input is larger than the window.
 */
@InterfaceAudience.Private
final class ZstdMatchState {
  final ZstdCParams cParams;
  final byte[] src;
  /** position in src of index 0 (may be negative); moved only by the btultra2 first pass */
  int base;
  int dictLimit;
  int lowLimit;
  int nextToUpdate;
  int hashLog3;
  final int[] hashTable;
  final int[] chainTable;
  final int[] hashTable3;
  /** row based match finder */
  int rowHashLog;
  final byte[] tagTable;
  /** row based match finder: hash salt of a freshly reset context */
  final long hashSalt;
  /** row based match finder: hashes of the next ZSTD_ROW_HASH_CACHE_SIZE positions */
  final int[] hashCache;
  /** row based match finder: candidate indexes of one search */
  final int[] matchBuffer;
  /** optimal parser state, allocated for btopt and stronger */
  final ZstdOptParser.OptState opt;
  boolean lazySkipping;

  ZstdMatchState(ZstdCParams cParams, byte[] src, int srcStart, boolean useRowMatchFinder) {
    this.cParams = cParams;
    this.src = src;
    this.base = srcStart - ZSTD_WINDOW_START_INDEX;
    this.dictLimit = ZSTD_WINDOW_START_INDEX;
    this.lowLimit = ZSTD_WINDOW_START_INDEX;
    this.nextToUpdate = ZSTD_WINDOW_START_INDEX;
    int strategy = cParams.strategy;
    boolean allocateChain = strategy != ZstdCParams.ZSTD_FAST && !useRowMatchFinder;
    this.hashTable = new int[1 << cParams.hashLog];
    this.chainTable = allocateChain ? new int[1 << cParams.chainLog] : new int[0];
    this.hashLog3 =
      (cParams.minMatch == 3) ? Math.min(ZstdCParams.ZSTD_HASHLOG3_MAX, cParams.windowLog) : 0;
    this.hashTable3 = hashLog3 != 0 ? new int[1 << hashLog3] : new int[0];
    if (useRowMatchFinder) {
      int rowLog = Math.max(4, Math.min(cParams.searchLog, 6));
      this.rowHashLog = cParams.hashLog - rowLog;
      this.tagTable = new byte[1 << cParams.hashLog];
      // ZSTD_advanceHashSalt from a zero salt and zero collected entropy, as for a new context
      this.hashSalt = bitmix(0, 8) ^ bitmix(0, 4);
      this.hashCache = new int[ZstdLazyMatchFinders.ZSTD_ROW_HASH_CACHE_SIZE];
      this.matchBuffer = new int[ZstdLazyMatchFinders.ZSTD_ROW_HASH_MAX_ENTRIES];
    } else {
      this.tagTable = null;
      this.hashSalt = 0;
      this.hashCache = null;
      this.matchBuffer = null;
    }
    this.opt = strategy >= ZstdCParams.ZSTD_BTOPT ? new ZstdOptParser.OptState() : null;
  }

  /** ZSTD_bitmix */
  private static long bitmix(long val, long len) {
    val ^= Long.rotateRight(val, 49) ^ Long.rotateRight(val, 24);
    val *= 0x9FB21C651E98DF25L;
    val ^= (val >>> 35) + len;
    val *= 0x9FB21C651E98DF25L;
    return val ^ (val >>> 28);
  }

  /** ZSTD_getLowestMatchIndex, without dictionary */
  int getLowestMatchIndex(int curr, int windowLog) {
    int maxDistance = 1 << windowLog;
    int lowestValid = lowLimit;
    return (curr - lowestValid > maxDistance) ? curr - maxDistance : lowestValid;
  }

  /** ZSTD_getLowestPrefixIndex, without dictionary */
  int getLowestPrefixIndex(int curr, int windowLog) {
    int maxDistance = 1 << windowLog;
    int lowestValid = dictLimit;
    return (curr - lowestValid > maxDistance) ? curr - maxDistance : lowestValid;
  }

  /** ZSTD_window_enforceMaxDist, without dictionary; blockEnd is a position in src. */
  void enforceMaxDist(int blockEnd, int maxDist) {
    int blockEndIdx = blockEnd - base;
    if (blockEndIdx > maxDist) {
      int newLowLimit = blockEndIdx - maxDist;
      if (lowLimit < newLowLimit) {
        lowLimit = newLowLimit;
      }
      if (dictLimit < lowLimit) {
        dictLimit = lowLimit;
      }
    }
  }
}
