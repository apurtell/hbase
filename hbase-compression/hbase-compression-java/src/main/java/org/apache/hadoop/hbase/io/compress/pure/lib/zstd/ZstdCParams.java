/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (lib/compress/clevels.h and the parameter
 * selection in lib/compress/zstd_compress.c).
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_WINDOWLOG_ABSOLUTEMIN;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.highbit32;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * ZSTD_compressionParameters, the predefined compression levels (ZSTD_defaultCParameters) and the
 * parameter selection and adjustment of the reference implementation (ZSTD_getCParams,
 * ZSTD_adjustCParams_internal).
 */
@InterfaceAudience.Private
final class ZstdCParams {

  // ZSTD_strategy
  static final int ZSTD_FAST = 1;
  static final int ZSTD_DFAST = 2;
  static final int ZSTD_GREEDY = 3;
  static final int ZSTD_LAZY = 4;
  static final int ZSTD_LAZY2 = 5;
  static final int ZSTD_BTLAZY2 = 6;
  static final int ZSTD_BTOPT = 7;
  static final int ZSTD_BTULTRA = 8;
  static final int ZSTD_BTULTRA2 = 9;

  static final int ZSTD_MAX_CLEVEL = 22;
  static final int ZSTD_CLEVEL_DEFAULT = 3;
  static final int ZSTD_TARGETLENGTH_MAX = ZstdCompressInternal.ZSTD_BLOCKSIZE_MAX;
  static final int ZSTD_MIN_CLEVEL = -ZSTD_TARGETLENGTH_MAX;
  static final int ZSTD_WINDOWLOG_MAX = 31;
  static final int ZSTD_HASHLOG_MIN = 6;
  static final int ZSTD_HASHLOG3_MAX = 17;
  static final int ZSTD_ROW_HASH_TAG_BITS = 8;

  final int windowLog;
  final int chainLog;
  final int hashLog;
  final int searchLog;
  final int minMatch;
  final int targetLength;
  final int strategy;
  /**
   * The least gain of Huffman coded literals, in percent, below which they are left uncompressed; 0
   * for the rule of the strategy alone
   */
  final int literalsMinGain;
  /** Whether sequences are encoded with the predefined distributions where they cover them */
  final boolean predefinedSequences;

  ZstdCParams(int windowLog, int chainLog, int hashLog, int searchLog, int minMatch,
    int targetLength, int strategy) {
    this(windowLog, chainLog, hashLog, searchLog, minMatch, targetLength, strategy, 0, false);
  }

  ZstdCParams(int windowLog, int chainLog, int hashLog, int searchLog, int minMatch,
    int targetLength, int strategy, int literalsMinGain, boolean predefinedSequences) {
    this.windowLog = windowLog;
    this.chainLog = chainLog;
    this.hashLog = hashLog;
    this.searchLog = searchLog;
    this.minMatch = minMatch;
    this.targetLength = targetLength;
    this.strategy = strategy;
    this.literalsMinGain = literalsMinGain;
    this.predefinedSequences = predefinedSequences;
  }

  private static ZstdCParams p(int w, int c, int h, int s, int l, int tl, int strat) {
    return new ZstdCParams(w, c, h, s, l, tl, strat);
  }

  // W, C, H, S, L, TL, strategy
  @SuppressWarnings("checkstyle:Indentation")
  private static final ZstdCParams[][] DEFAULT_CPARAMETERS = { {
    // "default" - for any srcSize > 256 KB
    p(19, 12, 13, 1, 6, 1, ZSTD_FAST), // base for negative levels
    p(19, 13, 14, 1, 7, 0, ZSTD_FAST), p(20, 15, 16, 1, 6, 0, ZSTD_FAST),
    p(21, 16, 17, 1, 5, 0, ZSTD_DFAST), p(21, 18, 18, 1, 5, 0, ZSTD_DFAST),
    p(21, 18, 19, 3, 5, 2, ZSTD_GREEDY), p(21, 18, 19, 3, 5, 4, ZSTD_LAZY),
    p(21, 19, 20, 4, 5, 8, ZSTD_LAZY), p(21, 19, 20, 4, 5, 16, ZSTD_LAZY2),
    p(22, 20, 21, 4, 5, 16, ZSTD_LAZY2), p(22, 21, 22, 5, 5, 16, ZSTD_LAZY2),
    p(22, 21, 22, 6, 5, 16, ZSTD_LAZY2), p(22, 22, 23, 6, 5, 32, ZSTD_LAZY2),
    p(22, 22, 22, 4, 5, 32, ZSTD_BTLAZY2), p(22, 22, 23, 5, 5, 32, ZSTD_BTLAZY2),
    p(22, 23, 23, 6, 5, 32, ZSTD_BTLAZY2), p(22, 22, 22, 5, 5, 48, ZSTD_BTOPT),
    p(23, 23, 22, 5, 4, 64, ZSTD_BTOPT), p(23, 23, 22, 6, 3, 64, ZSTD_BTULTRA),
    p(23, 24, 22, 7, 3, 256, ZSTD_BTULTRA2), p(25, 25, 23, 7, 3, 256, ZSTD_BTULTRA2),
    p(26, 26, 24, 7, 3, 512, ZSTD_BTULTRA2), p(27, 27, 25, 9, 3, 999, ZSTD_BTULTRA2) },
    {
      // for srcSize <= 256 KB
      p(18, 12, 13, 1, 5, 1, ZSTD_FAST), // base for negative levels
      p(18, 13, 14, 1, 6, 0, ZSTD_FAST), p(18, 14, 14, 1, 5, 0, ZSTD_DFAST),
      p(18, 16, 16, 1, 4, 0, ZSTD_DFAST), p(18, 16, 17, 3, 5, 2, ZSTD_GREEDY),
      p(18, 17, 18, 5, 5, 2, ZSTD_GREEDY), p(18, 18, 19, 3, 5, 4, ZSTD_LAZY),
      p(18, 18, 19, 4, 4, 4, ZSTD_LAZY), p(18, 18, 19, 4, 4, 8, ZSTD_LAZY2),
      p(18, 18, 19, 5, 4, 8, ZSTD_LAZY2), p(18, 18, 19, 6, 4, 8, ZSTD_LAZY2),
      p(18, 18, 19, 5, 4, 12, ZSTD_BTLAZY2), p(18, 19, 19, 7, 4, 12, ZSTD_BTLAZY2),
      p(18, 18, 19, 4, 4, 16, ZSTD_BTOPT), p(18, 18, 19, 4, 3, 32, ZSTD_BTOPT),
      p(18, 18, 19, 6, 3, 128, ZSTD_BTOPT), p(18, 19, 19, 6, 3, 128, ZSTD_BTULTRA),
      p(18, 19, 19, 8, 3, 256, ZSTD_BTULTRA), p(18, 19, 19, 6, 3, 128, ZSTD_BTULTRA2),
      p(18, 19, 19, 8, 3, 256, ZSTD_BTULTRA2), p(18, 19, 19, 10, 3, 512, ZSTD_BTULTRA2),
      p(18, 19, 19, 12, 3, 512, ZSTD_BTULTRA2), p(18, 19, 19, 13, 3, 999, ZSTD_BTULTRA2) },
    {
      // for srcSize <= 128 KB
      p(17, 12, 12, 1, 5, 1, ZSTD_FAST), // base for negative levels
      p(17, 12, 13, 1, 6, 0, ZSTD_FAST), p(17, 13, 15, 1, 5, 0, ZSTD_FAST),
      p(17, 15, 16, 2, 5, 0, ZSTD_DFAST), p(17, 17, 17, 2, 4, 0, ZSTD_DFAST),
      p(17, 16, 17, 3, 4, 2, ZSTD_GREEDY), p(17, 16, 17, 3, 4, 4, ZSTD_LAZY),
      p(17, 16, 17, 3, 4, 8, ZSTD_LAZY2), p(17, 16, 17, 4, 4, 8, ZSTD_LAZY2),
      p(17, 16, 17, 5, 4, 8, ZSTD_LAZY2), p(17, 16, 17, 6, 4, 8, ZSTD_LAZY2),
      p(17, 17, 17, 5, 4, 8, ZSTD_BTLAZY2), p(17, 18, 17, 7, 4, 12, ZSTD_BTLAZY2),
      p(17, 18, 17, 3, 4, 12, ZSTD_BTOPT), p(17, 18, 17, 4, 3, 32, ZSTD_BTOPT),
      p(17, 18, 17, 6, 3, 256, ZSTD_BTOPT), p(17, 18, 17, 6, 3, 128, ZSTD_BTULTRA),
      p(17, 18, 17, 8, 3, 256, ZSTD_BTULTRA), p(17, 18, 17, 10, 3, 512, ZSTD_BTULTRA),
      p(17, 18, 17, 5, 3, 256, ZSTD_BTULTRA2), p(17, 18, 17, 7, 3, 512, ZSTD_BTULTRA2),
      p(17, 18, 17, 9, 3, 512, ZSTD_BTULTRA2), p(17, 18, 17, 11, 3, 999, ZSTD_BTULTRA2) },
    {
      // for srcSize <= 16 KB
      p(14, 12, 13, 1, 5, 1, ZSTD_FAST), // base for negative levels
      p(14, 14, 15, 1, 5, 0, ZSTD_FAST), p(14, 14, 15, 1, 4, 0, ZSTD_FAST),
      p(14, 14, 15, 2, 4, 0, ZSTD_DFAST), p(14, 14, 14, 4, 4, 2, ZSTD_GREEDY),
      p(14, 14, 14, 3, 4, 4, ZSTD_LAZY), p(14, 14, 14, 4, 4, 8, ZSTD_LAZY2),
      p(14, 14, 14, 6, 4, 8, ZSTD_LAZY2), p(14, 14, 14, 8, 4, 8, ZSTD_LAZY2),
      p(14, 15, 14, 5, 4, 8, ZSTD_BTLAZY2), p(14, 15, 14, 9, 4, 8, ZSTD_BTLAZY2),
      p(14, 15, 14, 3, 4, 12, ZSTD_BTOPT), p(14, 15, 14, 4, 3, 24, ZSTD_BTOPT),
      p(14, 15, 14, 5, 3, 32, ZSTD_BTULTRA), p(14, 15, 15, 6, 3, 64, ZSTD_BTULTRA),
      p(14, 15, 15, 7, 3, 256, ZSTD_BTULTRA), p(14, 15, 15, 5, 3, 48, ZSTD_BTULTRA2),
      p(14, 15, 15, 6, 3, 128, ZSTD_BTULTRA2), p(14, 15, 15, 7, 3, 256, ZSTD_BTULTRA2),
      p(14, 15, 15, 8, 3, 256, ZSTD_BTULTRA2), p(14, 15, 15, 8, 3, 512, ZSTD_BTULTRA2),
      p(14, 15, 15, 9, 3, 512, ZSTD_BTULTRA2), p(14, 15, 15, 10, 3, 999, ZSTD_BTULTRA2) } };

  /** ZSTD_cycleLog */
  static int cycleLog(int hashLog, int strat) {
    int btScale = (strat >= ZSTD_BTLAZY2) ? 1 : 0;
    return hashLog - btScale;
  }

  /** ZSTD_rowMatchFinderSupported */
  static boolean rowMatchFinderSupported(int strategy) {
    return strategy >= ZSTD_GREEDY && strategy <= ZSTD_LAZY2;
  }

  /**
   * ZSTD_resolveRowMatchFinderMode with the automatic mode: the reference uses the row-based match
   * finder for greedy, lazy and lazy2 when windowLog is above 14.
   */
  static boolean resolveRowMatchFinderMode(ZstdCParams cParams) {
    return rowMatchFinderSupported(cParams.strategy) && cParams.windowLog > 14;
  }

  /**
   * ZSTD_getCParams_internal for a single-shot compression without dictionary: the source size is
   * known (srcSize >= 0).
   */
  static ZstdCParams getCParams(int compressionLevel, long srcSize) {
    long rSize = srcSize;
    int tableID =
      (rSize <= 256 * 1024 ? 1 : 0) + (rSize <= 128 * 1024 ? 1 : 0) + (rSize <= 16 * 1024 ? 1 : 0);
    int row;
    if (compressionLevel == 0) {
      row = ZSTD_CLEVEL_DEFAULT;
    } else if (compressionLevel < 0) {
      row = 0;
    } else if (compressionLevel > ZSTD_MAX_CLEVEL) {
      row = ZSTD_MAX_CLEVEL;
    } else {
      row = compressionLevel;
    }
    ZstdCParams cp = DEFAULT_CPARAMETERS[tableID][row];
    int targetLength = cp.targetLength;
    if (compressionLevel < 0) {
      int clampedCompressionLevel = Math.max(ZSTD_MIN_CLEVEL, compressionLevel);
      targetLength = -clampedCompressionLevel;
    }
    cp = new ZstdCParams(cp.windowLog, cp.chainLog, cp.hashLog, cp.searchLog, cp.minMatch,
      targetLength, cp.strategy);
    return adjustCParamsInternal(cp, srcSize);
  }

  /**
   * ZSTD_adjustCParams_internal with mode ZSTD_cpm_noAttachDict, no dictionary, a known source
   * size, and useRowMatchFinder left to automatic.
   */
  static ZstdCParams adjustCParamsInternal(ZstdCParams cPar, long srcSize) {
    final long maxWindowResize = 1L << (ZSTD_WINDOWLOG_MAX - 1);
    int windowLog = cPar.windowLog;
    int hashLog = cPar.hashLog;
    int chainLog = cPar.chainLog;

    // resize windowLog if input is small enough, to use less memory
    if (srcSize <= maxWindowResize) {
      int tSize = (int) srcSize;
      int hashSizeMin = 1 << ZSTD_HASHLOG_MIN;
      int srcLog = (tSize < hashSizeMin) ? ZSTD_HASHLOG_MIN : highbit32(tSize - 1) + 1;
      if (windowLog > srcLog) {
        windowLog = srcLog;
      }
    }
    {
      // no dictionary: ZSTD_dictAndWindowLog returns windowLog
      int dictAndWindowLog = windowLog;
      int cycleLog = cycleLog(chainLog, cPar.strategy);
      if (hashLog > dictAndWindowLog + 1) {
        hashLog = dictAndWindowLog + 1;
      }
      if (cycleLog > dictAndWindowLog) {
        chainLog -= (cycleLog - dictAndWindowLog);
      }
    }
    if (windowLog < ZSTD_WINDOWLOG_ABSOLUTEMIN) {
      windowLog = ZSTD_WINDOWLOG_ABSOLUTEMIN;
    }
    // the reference conservatively assumes the row match finder may be used
    if (rowMatchFinderSupported(cPar.strategy)) {
      int rowLog = Math.max(4, Math.min(cPar.searchLog, 6));
      int maxRowHashLog = 32 - ZSTD_ROW_HASH_TAG_BITS;
      int maxHashLog = maxRowHashLog + rowLog;
      if (hashLog > maxHashLog) {
        hashLog = maxHashLog;
      }
    }
    return new ZstdCParams(windowLog, chainLog, hashLog, cPar.searchLog, cPar.minMatch,
      cPar.targetLength, cPar.strategy, cPar.literalsMinGain, cPar.predefinedSequences);
  }

  @Override
  public String toString() {
    return "W=" + windowLog + " C=" + chainLog + " H=" + hashLog + " S=" + searchLog + " L="
      + minMatch + " TL=" + targetLength + " strat=" + strategy
      + (literalsMinGain != 0 ? " LG=" + literalsMinGain : "")
      + (predefinedSequences ? " PRE" : "");
  }
}
