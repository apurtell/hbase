/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (lib/compress/zstd_compress_literals.c,
 * zstd_compress_sequences.c and the entropy stage of zstd_compress.c).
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.DEFAULT_MAX_OFF;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.FSE_REPEAT_CHECK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.FSE_REPEAT_NONE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.FSE_REPEAT_VALID;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.HUF_REPEAT_CHECK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.HUF_REPEAT_NONE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.HUF_REPEAT_VALID;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.LIT_HUF_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.LL_BITS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.LL_DEFAULT_NORM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.LL_DEFAULT_NORM_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.LL_FSE_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.LONGNBSEQ;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_LL;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_ML;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_OFF;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ML_BITS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ML_DEFAULT_NORM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ML_DEFAULT_NORM_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ML_FSE_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.OFF_FSE_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.OF_DEFAULT_NORM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.OF_DEFAULT_NORM_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.REP_START_VALUE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.SET_BASIC;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.SET_COMPRESSED;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.SET_REPEAT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.SET_RLE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_REP_NUM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.count;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.llCode;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.minGain;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.mlCode;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.writeLE16;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.writeLE24;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.writeLE32;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.writeLE64;

import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFseHuf.BitWriter;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFseHuf.FseCTable;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFseHuf.HufCTable;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The entropy stage of block compression: literals section (raw, RLE, Huffman with one or four
 * streams, or a repeated Huffman table), sequences section header with the choice of predefined,
 * RLE, compressed or repeated FSE tables, and the sequences bit stream.
 */
@InterfaceAudience.Private
final class ZstdEntropyStage {

  private ZstdEntropyStage() {
  }

  /**
   * Entropy tables and repeat offsets carried from block to block (ZSTD_compressedBlockState_t).
   */
  static final class BlockState {
    final HufCTable huf = new HufCTable();
    int hufRepeatMode = HUF_REPEAT_NONE;
    final FseCTable offcodeCTable = new FseCTable();
    final FseCTable matchlengthCTable = new FseCTable();
    final FseCTable litlengthCTable = new FseCTable();
    int offcodeRepeatMode = FSE_REPEAT_NONE;
    int matchlengthRepeatMode = FSE_REPEAT_NONE;
    int litlengthRepeatMode = FSE_REPEAT_NONE;
    final int[] rep = new int[ZSTD_REP_NUM];

    /** ZSTD_reset_compressedBlockState */
    void reset() {
      System.arraycopy(REP_START_VALUE, 0, rep, 0, ZSTD_REP_NUM);
      hufRepeatMode = HUF_REPEAT_NONE;
      offcodeRepeatMode = FSE_REPEAT_NONE;
      matchlengthRepeatMode = FSE_REPEAT_NONE;
      litlengthRepeatMode = FSE_REPEAT_NONE;
    }

    void copyHufFrom(BlockState o) {
      huf.copyFrom(o.huf);
      hufRepeatMode = o.hufRepeatMode;
    }

    void copyFseFrom(BlockState o) {
      offcodeCTable.copyFrom(o.offcodeCTable);
      matchlengthCTable.copyFrom(o.matchlengthCTable);
      litlengthCTable.copyFrom(o.litlengthCTable);
      offcodeRepeatMode = o.offcodeRepeatMode;
      matchlengthRepeatMode = o.matchlengthRepeatMode;
      litlengthRepeatMode = o.litlengthRepeatMode;
    }
  }

  // ------------------------------------------------------------------------------------------
  // Literals (zstd_compress_literals.c)
  // ------------------------------------------------------------------------------------------

  /** ZSTD_noCompressLiterals; returns -1 if dst is too small */
  static int noCompressLiterals(byte[] dst, int op, int capacity, byte[] src, int srcOff,
    int srcSize) {
    int flSize = 1 + (srcSize > 31 ? 1 : 0) + (srcSize > 4095 ? 1 : 0);
    if (srcSize + flSize > capacity) {
      return -1;
    }
    switch (flSize) {
      case 1:
        dst[op] = (byte) (SET_BASIC + (srcSize << 3));
        break;
      case 2:
        writeLE16(dst, op, SET_BASIC + (1 << 2) + (srcSize << 4));
        break;
      default:
        writeLE24(dst, op, SET_BASIC + (3 << 2) + (srcSize << 4));
        break;
    }
    System.arraycopy(src, srcOff, dst, op + flSize, srcSize);
    return srcSize + flSize;
  }

  /** ZSTD_compressRleLiteralsBlock */
  static int compressRleLiteralsBlock(byte[] dst, int op, byte[] src, int srcOff, int srcSize) {
    int flSize = 1 + (srcSize > 31 ? 1 : 0) + (srcSize > 4095 ? 1 : 0);
    switch (flSize) {
      case 1:
        dst[op] = (byte) (SET_RLE + (srcSize << 3));
        break;
      case 2:
        writeLE16(dst, op, SET_RLE + (1 << 2) + (srcSize << 4));
        break;
      default:
        writeLE24(dst, op, SET_RLE + (3 << 2) + (srcSize << 4));
        break;
    }
    dst[op + flSize] = src[srcOff];
    return flSize + 1;
  }

  private static boolean allBytesIdentical(byte[] src, int off, int len) {
    for (int p = 1; p < len; p++) {
      if (src[off + p] != src[off]) {
        return false;
      }
    }
    return true;
  }

  /** ZSTD_minLiteralsToCompress */
  private static int minLiteralsToCompress(int strategy, int hufRepeat) {
    int shift = Math.min(9 - strategy, 3);
    return (hufRepeat == HUF_REPEAT_VALID) ? 6 : 8 << shift;
  }

  private static final int SUSPECT_INCOMPRESSIBLE_SAMPLE_SIZE = 4096;
  private static final int SUSPECT_INCOMPRESSIBLE_SAMPLE_RATIO = 10;

  /**
   * HUF_compress_internal for literals. Returns the compressed size (table description included
   * when a new table is used), 1 for a single repeated symbol, 0 if the literals should be stored
   * raw. hufRepeat[0] is the repeat mode in and out: it is set to none when a new table is written
   * into nextHuf.
   */
  private static int hufCompress(byte[] dst, int ostart, int dstSize, byte[] src, int srcOff,
    int srcSize, boolean singleStream, HufCTable oldHufTable, int[] repeat, boolean preferRepeat,
    boolean optimalDepth, boolean suspectUncompressible, int minSavedBytes,
    ZstdEntropyWorkspace ws) {
    int maxSymbolValue = HUF_SYMBOLVALUE_MAX_LIT;
    int huffLog = LIT_HUF_LOG;
    if (srcSize == 0 || dstSize == 0) {
      return 0;
    }
    if (preferRepeat && repeat[0] == HUF_REPEAT_VALID) {
      return compressCTable(dst, ostart, ostart, ostart + dstSize, src, srcOff, srcSize,
        singleStream, oldHufTable, ws);
    }
    int[] count = ws.litCount;
    int[] msv = ws.maxSymbol;
    if (
      suspectUncompressible
        && srcSize >= (SUSPECT_INCOMPRESSIBLE_SAMPLE_SIZE * SUSPECT_INCOMPRESSIBLE_SAMPLE_RATIO)
    ) {
      int largestTotal = 0;
      msv[0] = maxSymbolValue;
      largestTotal +=
        ZstdFseHuf.histCount(count, msv, src, srcOff, SUSPECT_INCOMPRESSIBLE_SAMPLE_SIZE);
      msv[0] = maxSymbolValue;
      largestTotal += ZstdFseHuf.histCount(count, msv, src,
        srcOff + srcSize - SUSPECT_INCOMPRESSIBLE_SAMPLE_SIZE, SUSPECT_INCOMPRESSIBLE_SAMPLE_SIZE);
      if (largestTotal <= ((2 * SUSPECT_INCOMPRESSIBLE_SAMPLE_SIZE) >>> 7) + 4) {
        return 0;
      }
    }
    msv[0] = maxSymbolValue;
    int largest = ZstdFseHuf.histCount(count, msv, src, srcOff, srcSize);
    maxSymbolValue = msv[0];
    if (largest == srcSize) {
      dst[ostart] = src[srcOff];
      return 1;
    }
    if (largest <= (srcSize >>> 7) + 4) {
      return 0;
    }
    if (
      repeat[0] == HUF_REPEAT_CHECK
        && !ZstdFseHuf.hufValidateCTable(oldHufTable, count, maxSymbolValue)
    ) {
      repeat[0] = HUF_REPEAT_NONE;
    }
    if (preferRepeat && repeat[0] != HUF_REPEAT_NONE) {
      return compressCTable(dst, ostart, ostart, ostart + dstSize, src, srcOff, srcSize,
        singleStream, oldHufTable, ws);
    }
    huffLog =
      ZstdFseHuf.hufOptimalTableLog(huffLog, srcSize, maxSymbolValue, count, optimalDepth, ws);
    HufCTable newTable = ws.hufNew;
    huffLog = ZstdFseHuf.hufBuildCTable(newTable, count, maxSymbolValue, huffLog, ws);
    int hSize =
      ZstdFseHuf.hufWriteCTable(dst, ostart, dstSize, newTable, maxSymbolValue, huffLog, ws);
    if (hSize < 0) {
      return 0;
    }
    if (minSavedBytes > 0) {
      // the estimated size with the cheaper of the new and old tables, and the jump table of four
      // streams: when it saves too little the literals are not encoded
      long estimate =
        hSize + (long) ZstdFseHuf.hufEstimateCompressedSize(newTable, count, maxSymbolValue);
      if (repeat[0] != HUF_REPEAT_NONE) {
        estimate = Math.min(estimate,
          ZstdFseHuf.hufEstimateCompressedSize(oldHufTable, count, maxSymbolValue));
      }
      if (estimate + (singleStream ? 0 : 6) > srcSize - minSavedBytes) {
        return 0;
      }
    }
    if (repeat[0] != HUF_REPEAT_NONE) {
      int oldSize = ZstdFseHuf.hufEstimateCompressedSize(oldHufTable, count, maxSymbolValue);
      int newSize = ZstdFseHuf.hufEstimateCompressedSize(newTable, count, maxSymbolValue);
      if (oldSize <= hSize + newSize || hSize + 12 >= srcSize) {
        return compressCTable(dst, ostart, ostart, ostart + dstSize, src, srcOff, srcSize,
          singleStream, oldHufTable, ws);
      }
    }
    if (hSize + 12 >= srcSize) {
      return 0;
    }
    repeat[0] = HUF_REPEAT_NONE;
    oldHufTable.copyFrom(newTable);
    return compressCTable(dst, ostart, ostart + hSize, ostart + dstSize, src, srcOff, srcSize,
      singleStream, newTable, ws);
  }

  private static final int HUF_SYMBOLVALUE_MAX_LIT = 255;

  /** HUF_compressCTable_internal */
  private static int compressCTable(byte[] dst, int ostart, int op, int oend, byte[] src,
    int srcOff, int srcSize, boolean singleStream, HufCTable ct, ZstdEntropyWorkspace ws) {
    int[] packed = srcSize >= ZstdFseHuf.HUF_PACKED_MIN ? ZstdFseHuf.hufPack(ct, ws) : null;
    int cSize = singleStream
      ? ZstdFseHuf.hufCompress1X(dst, op, oend - op, src, srcOff, srcSize, ct, packed)
      : ZstdFseHuf.hufCompress4X(dst, op, oend - op, src, srcOff, srcSize, ct, packed);
    if (cSize == 0) {
      return 0;
    }
    op += cSize;
    if (op - ostart >= srcSize - 1) {
      return 0;
    }
    return op - ostart;
  }

  /** ZSTD_compressLiterals; returns -1 if dst is too small. */
  static int compressLiterals(byte[] dst, int ostart, int dstCapacity, byte[] src, int srcOff,
    int srcSize, BlockState prev, BlockState next, int strategy, boolean disableLiteralCompression,
    boolean suspectUncompressible, int literalsMinGain, ZstdEntropyWorkspace ws) {
    int lhSize = 3 + (srcSize >= 1024 ? 1 : 0) + (srcSize >= 16 * 1024 ? 1 : 0);
    boolean singleStream = srcSize < 256;
    int hType = SET_COMPRESSED;

    next.copyHufFrom(prev);
    if (disableLiteralCompression || literalsMinGain >= 100) {
      return noCompressLiterals(dst, ostart, dstCapacity, src, srcOff, srcSize);
    }
    if (srcSize < minLiteralsToCompress(strategy, prev.hufRepeatMode)) {
      return noCompressLiterals(dst, ostart, dstCapacity, src, srcOff, srcSize);
    }
    if (dstCapacity < lhSize + 1) {
      return -1;
    }
    int[] repeat = ws.repeat;
    repeat[0] = prev.hufRepeatMode;
    boolean preferRepeat = strategy < ZstdCParams.ZSTD_LAZY && srcSize <= 1024;
    boolean optimalDepth = strategy >= ZstdCParams.ZSTD_BTULTRA;
    if (repeat[0] == HUF_REPEAT_VALID && lhSize == 3) {
      singleStream = true;
    }
    int minSavedBytes = (int) ((long) srcSize * literalsMinGain / 100);
    int cLitSize =
      hufCompress(dst, ostart + lhSize, dstCapacity - lhSize, src, srcOff, srcSize, singleStream,
        next.huf, repeat, preferRepeat, optimalDepth, suspectUncompressible, minSavedBytes, ws);
    if (repeat[0] != HUF_REPEAT_NONE) {
      hType = SET_REPEAT;
    }
    int minGain = Math.max(minGain(srcSize, strategy), minSavedBytes);
    if (cLitSize == 0 || cLitSize >= srcSize - minGain) {
      next.copyHufFrom(prev);
      return noCompressLiterals(dst, ostart, dstCapacity, src, srcOff, srcSize);
    }
    if (cLitSize == 1) {
      if (srcSize >= 8 || allBytesIdentical(src, srcOff, srcSize)) {
        next.copyHufFrom(prev);
        return compressRleLiteralsBlock(dst, ostart, src, srcOff, srcSize);
      }
    }
    if (hType == SET_COMPRESSED) {
      next.hufRepeatMode = HUF_REPEAT_CHECK;
    }
    int ss = singleStream ? 0 : 1;
    switch (lhSize) {
      case 3:
        writeLE24(dst, ostart, hType + (ss << 2) + (srcSize << 4) + (cLitSize << 14));
        break;
      case 4:
        writeLE32(dst, ostart, hType + (2 << 2) + (srcSize << 4) + (cLitSize << 18));
        break;
      default:
        writeLE32(dst, ostart, hType + (3 << 2) + (srcSize << 4) + (cLitSize << 22));
        dst[ostart + 4] = (byte) (cLitSize >>> 10);
        break;
    }
    return lhSize + cLitSize;
  }

  // ------------------------------------------------------------------------------------------
  // Sequences (zstd_compress_sequences.c)
  // ------------------------------------------------------------------------------------------

  /** -log2(x / 256) * 256 for x in [0, 256), and 0 for x == 0 */
  private static final int[] K_INVERSE_PROBABILITY_LOG256 = new int[256];
  static {
    for (int x = 1; x < 256; x++) {
      K_INVERSE_PROBABILITY_LOG256[x] = (int) Math.floor(-Math.log(x / 256.0) / Math.log(2) * 256);
    }
  }

  private static boolean useLowProbCount(int nbSeq) {
    return nbSeq >= 2048;
  }

  /** ZSTD_NCountCost, in bytes */
  private static int nCountCost(int[] count, int max, int nbSeq, int fseLog,
    ZstdEntropyWorkspace ws) {
    byte[] wksp = ws.nCount;
    short[] norm = ws.norm;
    int tableLog = ZstdFseHuf.fseOptimalTableLog(fseLog, nbSeq, max);
    ZstdFseHuf.fseNormalizeCount(norm, tableLog, count, nbSeq, max, useLowProbCount(nbSeq));
    return ZstdFseHuf.fseWriteNCount(wksp, 0, wksp.length, norm, max, tableLog);
  }

  /** ZSTD_entropyCost, in bits */
  private static long entropyCost(int[] count, int max, int total) {
    long cost = 0;
    for (int s = 0; s <= max; s++) {
      int norm = (int) ((256L * count[s]) / total);
      if (count[s] != 0 && norm == 0) {
        norm = 1;
      }
      cost += (long) count[s] * K_INVERSE_PROBABILITY_LOG256[norm];
    }
    return cost >>> 8;
  }

  /** ZSTD_fseBitCost, in bits; Long.MAX_VALUE if the table cannot encode count. */
  static long fseBitCost(FseCTable ctable, int[] count, int max) {
    final int kAccuracyLog = 8;
    if (ctable.rle) {
      // an RLE table encodes only its symbol
      for (int s = 0; s <= max; s++) {
        if (count[s] != 0 && s != ctable.maxSymbolValue) {
          return Long.MAX_VALUE;
        }
      }
      return 0;
    }
    if (ctable.maxSymbolValue < max) {
      return Long.MAX_VALUE;
    }
    int tableLog = ctable.tableLog;
    int tableSize = 1 << tableLog;
    long cost = 0;
    for (int s = 0; s <= max; s++) {
      if (count[s] == 0) {
        continue;
      }
      int badCost = (tableLog + 1) << kAccuracyLog;
      int minNbBits = ctable.deltaNbBits[s] >>> 16;
      int threshold = (minNbBits + 1) << 16;
      int deltaFromThreshold = threshold - (ctable.deltaNbBits[s] + tableSize);
      int normalizedDeltaFromThreshold = (deltaFromThreshold << kAccuracyLog) >>> tableLog;
      int bitCost = (minNbBits + 1) * (1 << kAccuracyLog) - normalizedDeltaFromThreshold;
      if (bitCost >= badCost) {
        return Long.MAX_VALUE;
      }
      cost += (long) count[s] * bitCost;
    }
    return cost >>> kAccuracyLog;
  }

  /** ZSTD_crossEntropyCost, in bits */
  static long crossEntropyCost(short[] norm, int accuracyLog, int[] count, int max) {
    int shift = 8 - accuracyLog;
    long cost = 0;
    for (int s = 0; s <= max; s++) {
      int normAcc = (norm[s] != -1) ? norm[s] : 1;
      int norm256 = normAcc << shift;
      cost += (long) count[s] * K_INVERSE_PROBABILITY_LOG256[norm256];
    }
    return cost >>> 8;
  }

  /** The predefined distribution, which leaves no table for the next block to repeat. */
  private static int predefinedType(int[] repeatMode) {
    repeatMode[0] = FSE_REPEAT_NONE;
    return SET_BASIC;
  }

  /** ZSTD_selectEncodingType; repeatMode[0] in/out */
  private static int selectEncodingType(int[] repeatMode, int[] count, int max, int mostFrequent,
    int nbSeq, int fseLog, FseCTable prevCTable, short[] defaultNorm, int defaultNormLog,
    boolean isDefaultAllowed, int strategy, ZstdEntropyWorkspace ws) {
    if (mostFrequent == nbSeq) {
      repeatMode[0] = FSE_REPEAT_NONE;
      if (isDefaultAllowed && nbSeq <= 2) {
        return SET_BASIC;
      }
      return SET_RLE;
    }
    if (strategy < ZstdCParams.ZSTD_LAZY) {
      if (isDefaultAllowed) {
        final int staticFseNbSeqMax = 1000;
        int mult = 10 - strategy;
        final int baseLog = 3;
        int dynamicFseNbSeqMin = ((1 << defaultNormLog) * mult) >> baseLog;
        if (repeatMode[0] == FSE_REPEAT_VALID && nbSeq < staticFseNbSeqMax) {
          return SET_REPEAT;
        }
        if (nbSeq < dynamicFseNbSeqMin || mostFrequent < (nbSeq >> (defaultNormLog - 1))) {
          repeatMode[0] = FSE_REPEAT_NONE;
          return SET_BASIC;
        }
      }
    } else {
      long basicCost = isDefaultAllowed
        ? crossEntropyCost(defaultNorm, defaultNormLog, count, max)
        : Long.MAX_VALUE;
      long repeatCost =
        repeatMode[0] != FSE_REPEAT_NONE ? fseBitCost(prevCTable, count, max) : Long.MAX_VALUE;
      long nCountCost = nCountCost(count, max, nbSeq, fseLog, ws);
      long compressedCost = (nCountCost << 3) + entropyCost(count, max, nbSeq);
      if (basicCost <= repeatCost && basicCost <= compressedCost) {
        repeatMode[0] = FSE_REPEAT_NONE;
        return SET_BASIC;
      }
      if (repeatCost <= compressedCost) {
        return SET_REPEAT;
      }
    }
    repeatMode[0] = FSE_REPEAT_CHECK;
    return SET_COMPRESSED;
  }

  /** ZSTD_buildCTable; returns the size written to dst, or -1 if it does not fit. */
  private static int buildCTable(byte[] dst, int op, int capacity, FseCTable nextCTable, int fseLog,
    int type, int[] count, int max, byte[] codeTable, int nbSeq, short[] defaultNorm,
    int defaultNormLog, int defaultMax, FseCTable prevCTable, ZstdEntropyWorkspace ws) {
    switch (type) {
      case SET_RLE:
        ZstdFseHuf.fseBuildCTableRle(nextCTable, max);
        if (capacity == 0) {
          return -1;
        }
        dst[op] = codeTable[0];
        return 1;
      case SET_REPEAT:
        nextCTable.copyFrom(prevCTable);
        return 0;
      case SET_BASIC:
        ZstdFseHuf.fseBuildCTable(nextCTable, defaultNorm, defaultMax, defaultNormLog, ws);
        return 0;
      default: {
        int nbSeq1 = nbSeq;
        int tableLog = ZstdFseHuf.fseOptimalTableLog(fseLog, nbSeq, max);
        int last = codeTable[nbSeq - 1] & 0xFF;
        if (count[last] > 1) {
          count[last]--;
          nbSeq1--;
        }
        short[] norm = ws.norm;
        ZstdFseHuf.fseNormalizeCount(norm, tableLog, count, nbSeq1, max, useLowProbCount(nbSeq1));
        int nCountSize = ZstdFseHuf.fseWriteNCount(dst, op, capacity, norm, max, tableLog);
        if (nCountSize < 0) {
          return -1;
        }
        ZstdFseHuf.fseBuildCTable(nextCTable, norm, max, tableLog, ws);
        return nCountSize;
      }
    }
  }

  /**
   * For a histogram already counted, with no counts above maxSymbolValue[0]: lowers
   * maxSymbolValue[0] to the largest symbol counted and returns the largest count, as
   * {@link #histCodes} does after counting. nbSeq is at least 1, so some symbol is counted.
   */
  private static int largestCount(int[] count, int[] maxSymbolValue) {
    int max = maxSymbolValue[0];
    while (count[max] == 0) {
      max--;
    }
    maxSymbolValue[0] = max;
    int largest = 0;
    for (int s = 0; s <= max; s++) {
      largest = Math.max(largest, count[s]);
    }
    return largest;
  }

  /** BIT_mask: the n low bits set, for n in [0, 63] */
  private static final long[] BIT_MASK = new long[64];
  static {
    for (int n = 0; n < 64; n++) {
      BIT_MASK[n] = (1L << n) - 1;
    }
  }

  /**
   * ZSTD_encodeSequences; returns the bit stream size, or -1 if it does not fit. The three encoder
   * states and the bit stream are kept in local variables. The container is flushed after each
   * sequence, after the three state symbols when the extra bits of the sequence could overflow it,
   * and before the offset bits when they could, so it never holds 64 bits: the table logs are at
   * most 9, 8 and 9 bits, the extra bits at most 16, 16 and 31. While at least eight bytes of room
   * remain a flush stores the whole container at once.
   */
  @SuppressWarnings("checkstyle:MethodLength")
  private static int encodeSequences(byte[] dst, int op, int capacity, FseCTable ctMatchLength,
    byte[] mlCodeTable, FseCTable ctOffsetBits, byte[] ofCodeTable, FseCTable ctLitLength,
    byte[] llCodeTable, ZstdSeqStore seqStore, int nbSeq, ZstdEntropyWorkspace ws) {
    final long[] mask = BIT_MASK;
    final int[] llBitsTable = LL_BITS;
    final int[] mlBitsTable = ML_BITS;
    final int[] litLength = seqStore.litLength;
    final int[] mlBase = seqStore.mlBase;
    final int[] offBase = seqStore.offBase;
    final char[] mlStates = ctMatchLength.stateTable;
    final int[] mlDeltaNbBits = ctMatchLength.deltaNbBits;
    final int[] mlDeltaFindState = ctMatchLength.deltaFindState;
    final char[] ofStates = ctOffsetBits.stateTable;
    final int[] ofDeltaNbBits = ctOffsetBits.deltaNbBits;
    final int[] ofDeltaFindState = ctOffsetBits.deltaFindState;
    final char[] llStates = ctLitLength.stateTable;
    final int[] llDeltaNbBits = ctLitLength.deltaNbBits;
    final int[] llDeltaFindState = ctLitLength.deltaFindState;
    final int limit = op + capacity;
    final int fastLimit = limit - 8;
    int pos = op;
    long container = 0;
    int bitCount = 0;
    boolean overflow = false;

    final int last = nbSeq - 1;
    // FSE_initCState2 with the codes of the last sequence
    int stateMl = initState(ctMatchLength, mlCodeTable[last]);
    int stateOf = initState(ctOffsetBits, ofCodeTable[last]);
    int stateLl = initState(ctLitLength, llCodeTable[last]);
    {
      int llBits = llBitsTable[llCodeTable[last]];
      int mlBits = mlBitsTable[mlCodeTable[last]];
      int ofBits = ofCodeTable[last];
      container |= (litLength[last] & mask[llBits]) << bitCount;
      bitCount += llBits;
      container |= (mlBase[last] & mask[mlBits]) << bitCount;
      bitCount += mlBits;
      container |= (offBase[last] & mask[ofBits]) << bitCount;
      bitCount += ofBits;
    }
    // BIT_flushBits after the bits of the last sequence, and after the bits of each other one
    pos = flushBits(dst, pos, container, bitCount, fastLimit, limit);
    if (pos < 0) {
      overflow = true;
      pos = limit;
    }
    container >>>= (bitCount & ~7);
    bitCount &= 7;
    for (int n = last - 1; n >= 0; n--) {
      final int llCode = llCodeTable[n];
      final int ofCode = ofCodeTable[n];
      final int mlCode = mlCodeTable[n];
      final int llBits = llBitsTable[llCode];
      final int mlBits = mlBitsTable[mlCode];
      final int ofBits = ofCode;
      // FSE_encodeSymbol for the offset, match length and literal length codes
      int nbBitsOut = (stateOf + ofDeltaNbBits[ofCode]) >>> 16;
      container |= (stateOf & ~(-1L << nbBitsOut)) << bitCount;
      bitCount += nbBitsOut;
      stateOf = ofStates[(stateOf >>> nbBitsOut) + ofDeltaFindState[ofCode]];
      nbBitsOut = (stateMl + mlDeltaNbBits[mlCode]) >>> 16;
      container |= (stateMl & ~(-1L << nbBitsOut)) << bitCount;
      bitCount += nbBitsOut;
      stateMl = mlStates[(stateMl >>> nbBitsOut) + mlDeltaFindState[mlCode]];
      nbBitsOut = (stateLl + llDeltaNbBits[llCode]) >>> 16;
      container |= (stateLl & ~(-1L << nbBitsOut)) << bitCount;
      bitCount += nbBitsOut;
      stateLl = llStates[(stateLl >>> nbBitsOut) + llDeltaFindState[llCode]];
      if (ofBits + mlBits + llBits >= 64 - 7 - (LL_FSE_LOG + ML_FSE_LOG + OFF_FSE_LOG)) {
        if (pos <= fastLimit) {
          writeLE64(dst, pos, container);
          pos += bitCount >>> 3;
        } else {
          pos = flushSlow(dst, pos, container, bitCount, limit);
          if (pos < 0) {
            overflow = true;
            pos = limit;
          }
        }
        container >>>= (bitCount & ~7);
        bitCount &= 7;
      }
      container |= (litLength[n] & ~(-1L << llBits)) << bitCount;
      bitCount += llBits;
      container |= (mlBase[n] & ~(-1L << mlBits)) << bitCount;
      bitCount += mlBits;
      if (ofBits + mlBits + llBits > 56) {
        if (pos <= fastLimit) {
          writeLE64(dst, pos, container);
          pos += bitCount >>> 3;
        } else {
          pos = flushSlow(dst, pos, container, bitCount, limit);
          if (pos < 0) {
            overflow = true;
            pos = limit;
          }
        }
        container >>>= (bitCount & ~7);
        bitCount &= 7;
      }
      container |= (offBase[n] & ~(-1L << ofBits)) << bitCount;
      bitCount += ofBits;
      // BIT_flushBits
      if (pos <= fastLimit) {
        writeLE64(dst, pos, container);
        pos += bitCount >>> 3;
      } else {
        pos = flushSlow(dst, pos, container, bitCount, limit);
        if (pos < 0) {
          overflow = true;
          pos = limit;
        }
      }
      container >>>= (bitCount & ~7);
      bitCount &= 7;
    }
    BitWriter blockStream = ws.bitWriter.init(dst, pos, limit - pos);
    blockStream.restore(container, bitCount, overflow);
    // FSE_flushCState for the three states, then BIT_closeCStream
    blockStream.addBits(stateMl, ctMatchLength.tableLog);
    blockStream.flush();
    blockStream.addBits(stateOf, ctOffsetBits.tableLog);
    blockStream.flush();
    blockStream.addBits(stateLl, ctLitLength.tableLog);
    blockStream.flush();
    int tailSize = blockStream.close();
    return tailSize == 0 ? -1 : pos - op + tailSize;
  }

  /**
   * BIT_flushBits of the container's whole bytes at dst[pos]: one eight byte store while pos is at
   * most fastLimit, else byte stores up to limit. Returns the position after the whole bytes, or -1
   * if they did not all fit. The caller drops the flushed bytes from the container.
   */
  private static int flushBits(byte[] dst, int pos, long container, int bitCount, int fastLimit,
    int limit) {
    if (pos <= fastLimit) {
      writeLE64(dst, pos, container);
      return pos + (bitCount >>> 3);
    }
    return flushSlow(dst, pos, container, bitCount, limit);
  }

  /** The byte by byte flush of {@link #flushBits} near the end of the output. */
  private static int flushSlow(byte[] dst, int pos, long container, int bitCount, int limit) {
    boolean overflow = false;
    while (bitCount >= 8) {
      if (pos < limit) {
        dst[pos++] = (byte) container;
      } else {
        overflow = true;
      }
      container >>>= 8;
      bitCount -= 8;
    }
    return overflow ? -1 : pos;
  }

  /** FSE_initCState2: the state of an encoder whose first symbol is symbol. */
  private static int initState(FseCTable ct, int symbol) {
    int nbBitsOut = (ct.deltaNbBits[symbol] + (1 << 15)) >>> 16;
    int v = (nbBitsOut << 16) - ct.deltaNbBits[symbol];
    return ct.stateTable[(v >>> nbBitsOut) + ct.deltaFindState[symbol]];
  }

  private static final int SUSPECT_UNCOMPRESSIBLE_LITERAL_RATIO = 20;

  /**
   * ZSTD_entropyCompressSeqStore: literals and sequences of one block. Returns the compressed size,
   * 0 if the block should be stored raw.
   */
  static int entropyCompressSeqStore(ZstdSeqStore seqStore, BlockState prevEntropy,
    BlockState nextEntropy, ZstdCParams cParams, byte[] dst, int ostart, int dstCapacity,
    int blockSize, ZstdEntropyWorkspace ws) {
    int strategy = cParams.strategy;
    int nbSeq = seqStore.nbSeq;
    int oend = ostart + dstCapacity;
    int op = ostart;
    int lastCountSize = 0;

    // literals
    {
      boolean suspectUncompressible =
        (nbSeq == 0) || (seqStore.litSize / nbSeq >= SUSPECT_UNCOMPRESSIBLE_LITERAL_RATIO);
      boolean disableLiteralCompression =
        cParams.strategy == ZstdCParams.ZSTD_FAST && cParams.targetLength > 0;
      int cSize = compressLiterals(dst, op, dstCapacity, seqStore.lit, 0, seqStore.litSize,
        prevEntropy, nextEntropy, strategy, disableLiteralCompression, suspectUncompressible,
        cParams.literalsMinGain, ws);
      if (cSize < 0) {
        return 0;
      }
      op += cSize;
    }

    // sequences header
    if (oend - op < 3 + 1) {
      return 0;
    }
    if (nbSeq < 128) {
      dst[op++] = (byte) nbSeq;
    } else if (nbSeq < LONGNBSEQ) {
      dst[op] = (byte) ((nbSeq >>> 8) + 0x80);
      dst[op + 1] = (byte) nbSeq;
      op += 2;
    } else {
      dst[op] = (byte) 0xFF;
      writeLE16(dst, op + 1, nbSeq - LONGNBSEQ);
      op += 3;
    }
    if (nbSeq == 0) {
      nextEntropy.copyFseFrom(prevEntropy);
      return finish(op - ostart, blockSize, strategy);
    }

    int seqHead = op++;
    int countSize = buildSequencesStatistics(seqStore, prevEntropy, nextEntropy, strategy,
      cParams.predefinedSequences, dst, op, oend, ws);
    if (countSize < 0) {
      return 0;
    }
    op += countSize;
    final int llType = ws.llType;
    final int ofType = ws.ofType;
    final int mlType = ws.mlType;
    lastCountSize = ws.lastCountSize;
    dst[seqHead] = (byte) ((llType << 6) + (ofType << 4) + (mlType << 2));

    int bitstreamSize = encodeSequences(dst, op, oend - op, nextEntropy.matchlengthCTable,
      seqStore.mlCode, nextEntropy.offcodeCTable, seqStore.ofCode, nextEntropy.litlengthCTable,
      seqStore.llCode, seqStore, nbSeq, ws);
    if (bitstreamSize < 0) {
      return 0;
    }
    op += bitstreamSize;
    // decoders up to 1.3.4 reject a last table description and bit stream totalling < 4 bytes
    if (lastCountSize != 0 && (lastCountSize + bitstreamSize) < 4) {
      return 0;
    }
    return finish(op - ostart, blockSize, strategy);
  }

  /**
   * ZSTD_buildSequencesStatistics: chooses the encoding type of the literal length, offset and
   * match length codes of the sequences of seqStore, builds their tables into nextEntropy, and
   * writes the table descriptions at dst[ostart]. The types and the size of the last table
   * description are left in ws. Returns the size written, or -1 if it does not fit. With
   * predefined, each code table whose symbols the predefined distribution covers uses it.
   */
  static int buildSequencesStatistics(ZstdSeqStore seqStore, BlockState prevEntropy,
    BlockState nextEntropy, int strategy, boolean predefined, byte[] dst, int ostart, int oend,
    ZstdEntropyWorkspace ws) {
    final int nbSeq = seqStore.nbSeq;
    int op = ostart;
    int llType;
    int ofType;
    int mlType;
    ws.lastCountSize = 0;
    int[] count = ws.seqCount;
    seqStore.seqToCodes(count, ws.ofCount, ws.mlCount);
    int[] max = ws.maxSymbol;
    int[] repeatMode = ws.repeat;
    // literal lengths
    {
      max[0] = MAX_LL;
      int mostFrequent = largestCount(count, max);
      repeatMode[0] = prevEntropy.litlengthRepeatMode;
      llType = predefined
        ? predefinedType(repeatMode)
        : selectEncodingType(repeatMode, count, max[0], mostFrequent, nbSeq, LL_FSE_LOG,
          prevEntropy.litlengthCTable, LL_DEFAULT_NORM, LL_DEFAULT_NORM_LOG, true, strategy, ws);
      nextEntropy.litlengthRepeatMode = repeatMode[0];
      int countSize = buildCTable(dst, op, oend - op, nextEntropy.litlengthCTable, LL_FSE_LOG,
        llType, count, max[0], seqStore.llCode, nbSeq, LL_DEFAULT_NORM, LL_DEFAULT_NORM_LOG, MAX_LL,
        prevEntropy.litlengthCTable, ws);
      if (countSize < 0) {
        return -1;
      }
      if (llType == SET_COMPRESSED) {
        ws.lastCountSize = countSize;
      }
      op += countSize;
    }
    // offsets
    {
      max[0] = MAX_OFF;
      count = ws.ofCount;
      int mostFrequent = largestCount(count, max);
      boolean defaultAllowed = max[0] <= DEFAULT_MAX_OFF;
      repeatMode[0] = prevEntropy.offcodeRepeatMode;
      ofType = predefined && defaultAllowed
        ? predefinedType(repeatMode)
        : selectEncodingType(repeatMode, count, max[0], mostFrequent, nbSeq, OFF_FSE_LOG,
          prevEntropy.offcodeCTable, OF_DEFAULT_NORM, OF_DEFAULT_NORM_LOG, defaultAllowed, strategy,
          ws);
      nextEntropy.offcodeRepeatMode = repeatMode[0];
      int countSize = buildCTable(dst, op, oend - op, nextEntropy.offcodeCTable, OFF_FSE_LOG,
        ofType, count, max[0], seqStore.ofCode, nbSeq, OF_DEFAULT_NORM, OF_DEFAULT_NORM_LOG,
        DEFAULT_MAX_OFF, prevEntropy.offcodeCTable, ws);
      if (countSize < 0) {
        return -1;
      }
      if (ofType == SET_COMPRESSED) {
        ws.lastCountSize = countSize;
      }
      op += countSize;
    }
    // match lengths
    {
      max[0] = MAX_ML;
      count = ws.mlCount;
      int mostFrequent = largestCount(count, max);
      repeatMode[0] = prevEntropy.matchlengthRepeatMode;
      mlType = predefined
        ? predefinedType(repeatMode)
        : selectEncodingType(repeatMode, count, max[0], mostFrequent, nbSeq, ML_FSE_LOG,
          prevEntropy.matchlengthCTable, ML_DEFAULT_NORM, ML_DEFAULT_NORM_LOG, true, strategy, ws);
      nextEntropy.matchlengthRepeatMode = repeatMode[0];
      int countSize = buildCTable(dst, op, oend - op, nextEntropy.matchlengthCTable, ML_FSE_LOG,
        mlType, count, max[0], seqStore.mlCode, nbSeq, ML_DEFAULT_NORM, ML_DEFAULT_NORM_LOG, MAX_ML,
        prevEntropy.matchlengthCTable, ws);
      if (countSize < 0) {
        return -1;
      }
      if (mlType == SET_COMPRESSED) {
        ws.lastCountSize = countSize;
      }
      op += countSize;
    }
    ws.llType = llType;
    ws.ofType = ofType;
    ws.mlType = mlType;
    return op - ostart;
  }

  /** compressibility check of ZSTD_entropyCompressSeqStore_wExtLitBuffer */
  private static int finish(int cSize, int blockSize, int strategy) {
    int maxCSize = blockSize - minGain(blockSize, strategy);
    if (cSize >= maxCSize) {
      return 0;
    }
    return cSize;
  }
}
