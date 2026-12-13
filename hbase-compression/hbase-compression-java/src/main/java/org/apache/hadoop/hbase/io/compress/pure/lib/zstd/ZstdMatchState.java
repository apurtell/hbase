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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_BLOCKSIZE_MAX;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_REP_NUM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_WINDOW_START_INDEX;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Match finder state (ZSTD_MatchState_t with its ZSTD_window_t), kept by a compressor and reused
 * from frame to frame. The input of a frame is one contiguous region of {@link #src}; index
 * {@code i} designates the byte at position {@code base + i}. There is no dictionary and no extDict
 * segment, so dictLimit stays at the first index of the frame and only lowLimit moves, when the
 * input is larger than the window.
 * <p>
 * As the reference does when it reuses a context, each frame starts at an index past every index
 * the previous frames used, and lowLimit and dictLimit are set to that index. Every match finder
 * ignores table entries below lowLimit (or below the prefix start, which is not lower), so the
 * entries left by earlier frames are never used and the tables need no clearing. Because the match
 * finders only compare indexes with each other, the output of a frame does not depend on where its
 * indexes start, and is the same as that of a newly created state. Tables only grow; a frame uses
 * the first {@code 1 << log} entries of each. The tables are cleared only when the indexes approach
 * the end of their range, and then start again from ZSTD_WINDOW_START_INDEX.
 * <p>
 * The one exception is the tag table of the row-based match finder: a tag equal to that of an older
 * entry can end a row search early where a fresh table would not, so its used part is zeroed for
 * each frame, and the hash salt is always the one of a newly created context. The reference instead
 * advances the salt on reuse, which makes its output depend on earlier frames.
 */
@InterfaceAudience.Private
final class ZstdMatchState {

  /**
   * Frames start below this index; above it the indexes restart from ZSTD_WINDOW_START_INDEX. Index
   * arithmetic in the match finders stays well inside the int range below 2^31.
   */
  private static final int INDEX_RESTART_LIMIT = 1 << 30;

  private static final int[] NO_INTS = new int[0];
  private static final byte[] NO_BYTES = new byte[0];

  /** row based match finder: ZSTD_advanceHashSalt from a zero salt, as for a new context */
  private static final long NEW_CONTEXT_HASH_SALT = bitmix(0, 8) ^ bitmix(0, 4);

  ZstdCParams cParams;
  byte[] src;
  /** position in src of index 0 (may be negative); also moved by the btultra2 first pass */
  int base;
  int dictLimit;
  int lowLimit;
  int nextToUpdate;
  int hashLog3;
  int[] hashTable = NO_INTS;
  int[] chainTable = NO_INTS;
  int[] hashTable3 = NO_INTS;
  /** row based match finder */
  int rowHashLog;
  /** row based match finder tags; null when the frame does not use the row based match finder */
  byte[] tagTable;
  private byte[] tagTableStore = NO_BYTES;
  /** row based match finder: hash salt of a freshly reset context */
  long hashSalt;
  /** row based match finder: hashes of the next ZSTD_ROW_HASH_CACHE_SIZE positions */
  final int[] hashCache = new int[ZstdLazyMatchFinders.ZSTD_ROW_HASH_CACHE_SIZE];
  /** row based match finder: candidate indexes of one search */
  final int[] matchBuffer = new int[ZstdLazyMatchFinders.ZSTD_ROW_HASH_MAX_ENTRIES];
  /** optimal parser state, created for the first frame that uses btopt or stronger */
  ZstdOptParser.OptState opt;
  boolean lazySkipping;

  // scratch values of the block compressors, kept here to avoid allocation
  /** offBase of the best match found by a lazy search */
  final int[] offBaseFound = new int[1];
  /** next position to insert into hashTable3 (optimal parser) */
  final int[] nextToUpdate3 = new int[1];
  /** repeat offsets of the optimal parser */
  final int[] curRep = new int[ZSTD_REP_NUM];
  final int[] newReps = new int[ZSTD_REP_NUM];
  final int[] tmpRep = new int[ZSTD_REP_NUM];
  /** matches of the binary tree search of btlazy2, created on first use */
  int[] btMatchOff;
  int[] btMatchLen;

  /** first index of the next frame: above every index the current frame can write */
  private int nextFrameIndex = ZSTD_WINDOW_START_INDEX;

  /** ZSTD_bitmix */
  private static long bitmix(long val, long len) {
    val ^= Long.rotateRight(val, 49) ^ Long.rotateRight(val, 24);
    val *= 0x9FB21C651E98DF25L;
    val ^= (val >>> 35) + len;
    val *= 0x9FB21C651E98DF25L;
    return val ^ (val >>> 28);
  }

  /**
   * Prepares the state for a frame of srcSize bytes at src[srcStart] (ZSTD_reset_matchState with
   * index continuation, then ZSTD_window_clear). Tables are allocated or grown as cParams require.
   */
  void reset(ZstdCParams cParams, byte[] src, int srcStart, int srcSize,
    boolean useRowMatchFinder) {
    this.cParams = cParams;
    this.src = src;
    final int strategy = cParams.strategy;
    final boolean useChain = strategy != ZstdCParams.ZSTD_FAST && !useRowMatchFinder;
    final int hSize = 1 << cParams.hashLog;
    final int chainSize = useChain ? 1 << cParams.chainLog : 0;
    final int hashLog3 =
      (cParams.minMatch == 3) ? Math.min(ZstdCParams.ZSTD_HASHLOG3_MAX, cParams.windowLog) : 0;
    final int h3Size = hashLog3 != 0 ? 1 << hashLog3 : 0;

    int start = nextFrameIndex;
    // A frame may move its indexes by up to one block (the btultra2 first pass)
    if (start > INDEX_RESTART_LIMIT - srcSize - ZSTD_BLOCKSIZE_MAX) {
      // indexes from earlier frames could reach this frame's range: clear every table
      Arrays.fill(hashTable, 0);
      Arrays.fill(chainTable, 0);
      Arrays.fill(hashTable3, 0);
      start = ZSTD_WINDOW_START_INDEX;
    }
    if (hashTable.length < hSize) {
      hashTable = new int[hSize];
    }
    if (chainTable.length < chainSize) {
      chainTable = new int[chainSize];
    }
    if (hashTable3.length < h3Size) {
      hashTable3 = new int[h3Size];
    }
    this.hashLog3 = hashLog3;
    if (useRowMatchFinder) {
      int rowLog = Math.max(4, Math.min(cParams.searchLog, 6));
      this.rowHashLog = cParams.hashLog - rowLog;
      if (tagTableStore.length < hSize) {
        tagTableStore = new byte[hSize];
      } else {
        Arrays.fill(tagTableStore, 0, hSize, (byte) 0);
      }
      this.tagTable = tagTableStore;
      this.hashSalt = NEW_CONTEXT_HASH_SALT;
    } else {
      this.tagTable = null;
      this.hashSalt = 0;
    }
    if (strategy >= ZstdCParams.ZSTD_BTOPT) {
      if (opt == null) {
        opt = new ZstdOptParser.OptState();
      }
      // force the statistics of the first block to be built from its input
      opt.litLengthSum = 0;
    }
    this.lazySkipping = false;
    this.base = srcStart - start;
    this.dictLimit = start;
    this.lowLimit = start;
    this.nextToUpdate = start;
    this.nextFrameIndex = start + srcSize + ZSTD_BLOCKSIZE_MAX;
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
