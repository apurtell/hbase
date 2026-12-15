/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (the post-block splitter of
 * lib/compress/zstd_compress.c).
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.BT_COMPRESSED;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.BT_RAW;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.BT_RLE;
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
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.LONGNBSEQ;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_LL;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_ML;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_OFF;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ML_BITS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ML_DEFAULT_NORM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ML_DEFAULT_NORM_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.OF_DEFAULT_NORM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.OF_DEFAULT_NORM_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.SET_BASIC;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.SET_COMPRESSED;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.SET_REPEAT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.SET_RLE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_BLOCKHEADERSIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_REP_NUM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.offsetToOffBase;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.updateRep;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.writeLE24;

import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdEntropyStage.BlockState;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFseHuf.FseCTable;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The post-block splitter (ZSTD_compressBlock_splitBlock), used by the reference for btopt and
 * stronger strategies with a window of at least 128 KiB. After the sequences of a block are found,
 * it estimates the compressed size of the block and of its two halves (by sequence count), and
 * recurses into halves that are smaller together than the whole. Each resulting partition is then
 * compressed as its own block with its own entropy tables. Repeat offsets that a raw or RLE
 * partition would make invalid for the decoder are replaced with plain offsets.
 * <p>
 * Where the reference makes chunks that point into the sequence store of the block, this port
 * copies each chunk to the start of a scratch store, so that the entropy stage, which is shared
 * with blocks that are not split, only handles whole stores.
 * <p>
 * An instance holds the work space and is reused from block to block; it is not thread safe.
 */
@InterfaceAudience.Private
final class ZstdBlockSplitter {

  private static final int MIN_SEQUENCES_BLOCK_SPLITTING = 300;
  private static final int ZSTD_MAX_NB_BLOCK_SPLITS = 196;
  private static final int RLE_MAX_LENGTH = 25;
  private static final int COMPRESS_LITERALS_SIZE_MIN = 63;
  /** sizes of the table description buffers of the reference entropy metadata */
  private static final int ZSTD_MAX_HUF_HEADER_SIZE = 128;
  private static final int ZSTD_MAX_FSE_HEADERS_SIZE =
    ((MAX_ML + 1) * 9 + (MAX_LL + 1) * 9 + (MAX_OFF + 1) * 8 + 7) / 8;

  /** True if the reference enables the post-block splitter for these parameters. */
  static boolean enabled(ZstdCParams cParams) {
    return cParams.strategy >= ZstdCParams.ZSTD_BTOPT && cParams.windowLog >= 17;
  }

  private final int[] partitions = new int[ZSTD_MAX_NB_BLOCK_SPLITS + 1];
  private int nbSplits;
  private final int[] dRep = new int[ZSTD_REP_NUM];
  private final int[] cRep = new int[ZSTD_REP_NUM];
  private final int[] dRepOriginal = new int[ZSTD_REP_NUM];
  private final byte[] hufDesBuffer = new byte[ZSTD_MAX_HUF_HEADER_SIZE];
  private final byte[] fseTablesBuffer = new byte[ZSTD_MAX_FSE_HEADERS_SIZE];
  /** literals metadata of the last statistics built */
  private int hType;
  private long hufDesSize;

  /** a chunk of the sequence store of the block, copied to the start of its arrays */
  private ZstdSeqStore chunk;

  private void prepareChunk(ZstdSeqStore seqStore) {
    if (
      chunk == null || chunk.offBase.length < seqStore.offBase.length
        || chunk.lit.length < seqStore.lit.length
    ) {
      chunk = new ZstdSeqStore(seqStore.offBase.length, seqStore.lit.length);
    }
  }

  // ------------------------------------------------------------------------------------------
  // Entropy statistics and size estimates (ZSTD_buildBlockEntropyStats, ZSTD_estimateBlockSize)
  // ------------------------------------------------------------------------------------------

  /**
   * ZSTD_buildBlockEntropyStats_literals: chooses the literals type of a block and builds its
   * Huffman table into next. Returns the size of the table description, which may be a negative
   * number standing for the error code of the reference (see below).
   */
  private long buildLiteralsStats(byte[] src, int off, int srcSize, BlockState prev,
    BlockState next, boolean literalsCompressionIsDisabled, boolean optimalDepth,
    ZstdEntropyWorkspace ws) {
    next.copyHufFrom(prev);
    if (literalsCompressionIsDisabled) {
      hType = SET_BASIC;
      return 0;
    }
    int minLitSize = (prev.hufRepeatMode == HUF_REPEAT_VALID) ? 6 : COMPRESS_LITERALS_SIZE_MIN;
    if (srcSize <= minLitSize) {
      hType = SET_BASIC;
      return 0;
    }
    int[] count = ws.litCount;
    int[] msv = ws.maxSymbol;
    msv[0] = ZstdFseHuf.HUF_SYMBOLVALUE_MAX;
    int largest = ZstdFseHuf.histCount(count, msv, src, off, srcSize);
    int maxSymbolValue = msv[0];
    if (largest == srcSize) {
      hType = SET_RLE;
      return 0;
    }
    if (largest <= (srcSize >>> 7) + 4) {
      hType = SET_BASIC;
      return 0;
    }
    int repeat = prev.hufRepeatMode;
    if (
      repeat == HUF_REPEAT_CHECK && !ZstdFseHuf.hufValidateCTable(prev.huf, count, maxSymbolValue)
    ) {
      repeat = HUF_REPEAT_NONE;
    }
    int huffLog =
      ZstdFseHuf.hufOptimalTableLog(LIT_HUF_LOG, srcSize, maxSymbolValue, count, optimalDepth, ws);
    huffLog = ZstdFseHuf.hufBuildCTable(next.huf, count, maxSymbolValue, huffLog, ws);
    long newCSize = ZstdFseHuf.hufEstimateCompressedSize(next.huf, count, maxSymbolValue);
    int written = ZstdFseHuf.hufWriteCTable(hufDesBuffer, 0, hufDesBuffer.length, next.huf,
      maxSymbolValue, huffLog, ws);
    // When the description does not fit, the reference goes on with its error code, the size_t
    // value 2^64 - 1, as the description size; 64-bit arithmetic in a long gives the same results.
    long hSize = written < 0 ? -1L : written;
    if (repeat != HUF_REPEAT_NONE) {
      long oldCSize = ZstdFseHuf.hufEstimateCompressedSize(prev.huf, count, maxSymbolValue);
      if (
        oldCSize < srcSize && (Long.compareUnsigned(oldCSize, hSize + newCSize) <= 0
          || Long.compareUnsigned(hSize + 12, srcSize) >= 0)
      ) {
        next.copyHufFrom(prev);
        hType = SET_REPEAT;
        return 0;
      }
    }
    if (Long.compareUnsigned(newCSize + hSize, srcSize) >= 0) {
      next.copyHufFrom(prev);
      hType = SET_BASIC;
      return 0;
    }
    hType = SET_COMPRESSED;
    next.hufRepeatMode = HUF_REPEAT_CHECK;
    return hSize;
  }

  /** ZSTD_estimateBlockSize_literal */
  private long estimateLiteralsSize(byte[] literals, int off, int litSize, BlockState entropy,
    boolean writeEntropy, ZstdEntropyWorkspace ws) {
    int literalSectionHeaderSize = 3 + (litSize >= 1024 ? 1 : 0) + (litSize >= 16 * 1024 ? 1 : 0);
    boolean singleStream = litSize < 256;
    if (hType == SET_BASIC) {
      return litSize;
    } else if (hType == SET_RLE) {
      return 1;
    } else if (hType == SET_COMPRESSED || hType == SET_REPEAT) {
      int[] count = ws.litCount;
      int[] msv = ws.maxSymbol;
      msv[0] = ZstdFseHuf.HUF_SYMBOLVALUE_MAX;
      ZstdFseHuf.histCount(count, msv, literals, off, litSize);
      long cLitSizeEstimate = ZstdFseHuf.hufEstimateCompressedSize(entropy.huf, count, msv[0]);
      if (writeEntropy) {
        cLitSizeEstimate += hufDesSize;
      }
      if (!singleStream) {
        // the jump table of four streams
        cLitSizeEstimate += 6;
      }
      return cLitSizeEstimate + literalSectionHeaderSize;
    }
    return 0;
  }

  /** ZSTD_estimateBlockSize_symbolType */
  private static long estimateSymbolTypeSize(int type, byte[] codeTable, int nbSeq, int maxCode,
    FseCTable fseCTable, int[] additionalBits, short[] defaultNorm, int defaultNormLog,
    ZstdEntropyWorkspace ws) {
    int[] count = ws.seqCount;
    int[] max = ws.maxSymbol;
    max[0] = maxCode;
    ZstdFseHuf.histCount(count, max, codeTable, 0, nbSeq);
    long bits = 0;
    if (type == SET_BASIC) {
      bits = ZstdEntropyStage.crossEntropyCost(defaultNorm, defaultNormLog, count, max[0]);
    } else if (type == SET_COMPRESSED || type == SET_REPEAT) {
      bits = ZstdEntropyStage.fseBitCost(fseCTable, count, max[0]);
      if (bits == Long.MAX_VALUE) {
        return (long) nbSeq * 10;
      }
    }
    for (int i = 0; i < nbSeq; i++) {
      int code = codeTable[i];
      // for offsets, the code is also the number of additional bits
      bits += additionalBits != null ? additionalBits[code] : code;
    }
    return bits >>> 3;
  }

  /** ZSTD_estimateBlockSize_sequences */
  private long estimateSequencesSize(ZstdSeqStore chunk, BlockState entropy, long fseTablesSize,
    boolean writeEntropy, ZstdEntropyWorkspace ws) {
    int nbSeq = chunk.nbSeq;
    long sequencesSectionHeaderSize = 1 + 1 + (nbSeq >= 128 ? 1 : 0) + (nbSeq >= LONGNBSEQ ? 1 : 0);
    long cSeqSizeEstimate = 0;
    cSeqSizeEstimate += estimateSymbolTypeSize(ws.ofType, chunk.ofCode, nbSeq, MAX_OFF,
      entropy.offcodeCTable, null, OF_DEFAULT_NORM, OF_DEFAULT_NORM_LOG, ws);
    cSeqSizeEstimate += estimateSymbolTypeSize(ws.llType, chunk.llCode, nbSeq, MAX_LL,
      entropy.litlengthCTable, LL_BITS, LL_DEFAULT_NORM, LL_DEFAULT_NORM_LOG, ws);
    cSeqSizeEstimate += estimateSymbolTypeSize(ws.mlType, chunk.mlCode, nbSeq, MAX_ML,
      entropy.matchlengthCTable, ML_BITS, ML_DEFAULT_NORM, ML_DEFAULT_NORM_LOG, ws);
    if (writeEntropy) {
      cSeqSizeEstimate += fseTablesSize;
    }
    return cSeqSizeEstimate + sequencesSectionHeaderSize;
  }

  /**
   * ZSTD_buildEntropyStatisticsAndEstimateSubBlockSize: the estimated compressed size of a chunk,
   * or -1 where the reference fails.
   */
  private long estimateSubBlockSize(ZstdSeqStore chunk, ZstdFrameWriter fw, ZstdCParams cParams,
    ZstdEntropyWorkspace ws) {
    BlockState prev = fw.prevBlockState();
    BlockState next = fw.nextBlockState();
    int strategy = cParams.strategy;
    boolean literalsCompressionIsDisabled =
      strategy == ZstdCParams.ZSTD_FAST && cParams.targetLength > 0;
    hufDesSize = buildLiteralsStats(chunk.lit, 0, chunk.litSize, prev, next,
      literalsCompressionIsDisabled, strategy >= ZstdCParams.ZSTD_BTULTRA, ws);
    if (hufDesSize < 0) {
      return -1;
    }
    long fseTablesSize;
    if (chunk.nbSeq != 0) {
      fseTablesSize = ZstdEntropyStage.buildSequencesStatistics(chunk, prev, next, strategy, false,
        fseTablesBuffer, 0, fseTablesBuffer.length, ws);
      if (fseTablesSize < 0) {
        return -1;
      }
    } else {
      // ZSTD_buildDummySequencesStatistics
      ws.llType = SET_BASIC;
      ws.ofType = SET_BASIC;
      ws.mlType = SET_BASIC;
      ws.lastCountSize = 0;
      next.litlengthRepeatMode = FSE_REPEAT_NONE;
      next.offcodeRepeatMode = FSE_REPEAT_NONE;
      next.matchlengthRepeatMode = FSE_REPEAT_NONE;
      fseTablesSize = 0;
    }
    long literalsSize =
      estimateLiteralsSize(chunk.lit, 0, chunk.litSize, next, hType == SET_COMPRESSED, ws);
    long seqSize = estimateSequencesSize(chunk, next, fseTablesSize, true, ws);
    return seqSize + literalsSize + ZSTD_BLOCKHEADERSIZE;
  }

  // ------------------------------------------------------------------------------------------
  // Splitting
  // ------------------------------------------------------------------------------------------

  /** ZSTD_deriveBlockSplitsHelper */
  private void deriveBlockSplitsHelper(int startIdx, int endIdx, ZstdFrameWriter fw,
    ZstdSeqStore orig, ZstdCParams cParams, ZstdEntropyWorkspace ws) {
    int midIdx = (startIdx + endIdx) >>> 1;
    if (endIdx - startIdx < MIN_SEQUENCES_BLOCK_SPLITTING || nbSplits >= ZSTD_MAX_NB_BLOCK_SPLITS) {
      return;
    }
    chunk.copyChunkOf(orig, startIdx, endIdx);
    long estimatedOriginalSize = estimateSubBlockSize(chunk, fw, cParams, ws);
    chunk.copyChunkOf(orig, startIdx, midIdx);
    long estimatedFirstHalfSize = estimateSubBlockSize(chunk, fw, cParams, ws);
    chunk.copyChunkOf(orig, midIdx, endIdx);
    long estimatedSecondHalfSize = estimateSubBlockSize(chunk, fw, cParams, ws);
    if (estimatedOriginalSize < 0 || estimatedFirstHalfSize < 0 || estimatedSecondHalfSize < 0) {
      return;
    }
    if (estimatedFirstHalfSize + estimatedSecondHalfSize < estimatedOriginalSize) {
      deriveBlockSplitsHelper(startIdx, midIdx, fw, orig, cParams, ws);
      partitions[nbSplits++] = midIdx;
      deriveBlockSplitsHelper(midIdx, endIdx, fw, orig, cParams, ws);
    }
  }

  /** ZSTD_deriveBlockSplits: returns the number of splits; partitions end with nbSeq */
  private int deriveBlockSplits(ZstdFrameWriter fw, ZstdSeqStore seqStore, ZstdCParams cParams,
    ZstdEntropyWorkspace ws) {
    int nbSeq = seqStore.nbSeq;
    nbSplits = 0;
    if (nbSeq <= 4) {
      // too few sequences to split
      return 0;
    }
    deriveBlockSplitsHelper(0, nbSeq, fw, seqStore, cParams, ws);
    partitions[nbSplits] = nbSeq;
    return nbSplits;
  }

  /** ZSTD_resolveRepcodeToRawOffset */
  private static int resolveRepcodeToRawOffset(int[] rep, int offBase, int ll0) {
    int adjustedRepCode = offBase - 1 + ll0;
    if (adjustedRepCode == ZSTD_REP_NUM) {
      // may be 0, an invalid offset, which then never matches
      return rep[0] - 1;
    }
    return rep[adjustedRepCode];
  }

  /**
   * ZSTD_seqStore_resolveOffCodes: follows the repeat offsets as the decoder sees them (dRep) and
   * as the match finder used them (cRep), and replaces a repeat code with its plain offset where
   * the two differ.
   */
  private static void resolveOffCodes(int[] dRep, int[] cRep, ZstdSeqStore chunk) {
    int nbSeq = chunk.nbSeq;
    int longLitLenIdx =
      chunk.longLengthType == ZstdSeqStore.LLT_LITERAL_LENGTH ? chunk.longLengthPos : nbSeq;
    for (int idx = 0; idx < nbSeq; idx++) {
      int ll0 = (chunk.litLength[idx] == 0 && idx != longLitLenIdx) ? 1 : 0;
      int offBase = chunk.offBase[idx];
      if (offBase <= ZSTD_REP_NUM) {
        int dRawOffset = resolveRepcodeToRawOffset(dRep, offBase, ll0);
        int cRawOffset = resolveRepcodeToRawOffset(cRep, offBase, ll0);
        if (dRawOffset != cRawOffset) {
          chunk.offBase[idx] = offsetToOffBase(cRawOffset);
        }
      }
      updateRep(dRep, chunk.offBase[idx], ll0);
      updateRep(cRep, offBase, ll0);
    }
  }

  /**
   * ZSTD_compressSeqStore_singleBlock: compresses a chunk as one block, header included, at
   * dst[op]. Returns the block size.
   */
  private int compressSeqStoreSingleBlock(ZstdFrameWriter fw, ZstdSeqStore chunk, byte[] dst,
    int op, int outLimit, byte[] src, int ip, int srcSize, boolean lastBlock, boolean isPartition,
    boolean isFirstBlock, ZstdCParams cParams, ZstdEntropyWorkspace ws) {
    System.arraycopy(dRep, 0, dRepOriginal, 0, ZSTD_REP_NUM);
    if (isPartition) {
      resolveOffCodes(dRep, cRep, chunk);
    }
    ZstdFrameWriter.checkSpace(op, ZSTD_BLOCKHEADERSIZE, outLimit);
    int cSeqsSize =
      ZstdEntropyStage.entropyCompressSeqStore(chunk, fw.prevBlockState(), fw.nextBlockState(),
        cParams, dst, op + ZSTD_BLOCKHEADERSIZE, outLimit - op - ZSTD_BLOCKHEADERSIZE, srcSize, ws);
    if (!isFirstBlock && cSeqsSize < RLE_MAX_LENGTH && ZstdFrameWriter.isRLE(src, ip, srcSize)) {
      cSeqsSize = 1;
    }
    int lastBlockBit = lastBlock ? 1 : 0;
    int cSize;
    if (cSeqsSize == 0) {
      ZstdFrameWriter.checkSpace(op, ZSTD_BLOCKHEADERSIZE + srcSize, outLimit);
      writeLE24(dst, op, lastBlockBit + (BT_RAW << 1) + (srcSize << 3));
      System.arraycopy(src, ip, dst, op + ZSTD_BLOCKHEADERSIZE, srcSize);
      cSize = ZSTD_BLOCKHEADERSIZE + srcSize;
      // the decoder does not see the repeat offsets of a raw block
      System.arraycopy(dRepOriginal, 0, dRep, 0, ZSTD_REP_NUM);
    } else if (cSeqsSize == 1) {
      ZstdFrameWriter.checkSpace(op, ZSTD_BLOCKHEADERSIZE + 1, outLimit);
      writeLE24(dst, op, lastBlockBit + (BT_RLE << 1) + (srcSize << 3));
      dst[op + ZSTD_BLOCKHEADERSIZE] = src[ip];
      cSize = ZSTD_BLOCKHEADERSIZE + 1;
      System.arraycopy(dRepOriginal, 0, dRep, 0, ZSTD_REP_NUM);
    } else {
      fw.confirmBlockState();
      writeLE24(dst, op, lastBlockBit + (BT_COMPRESSED << 1) + (cSeqsSize << 3));
      cSize = ZSTD_BLOCKHEADERSIZE + cSeqsSize;
    }
    BlockState prev = fw.prevBlockState();
    if (prev.offcodeRepeatMode == FSE_REPEAT_VALID) {
      prev.offcodeRepeatMode = FSE_REPEAT_CHECK;
    }
    return cSize;
  }

  /**
   * ZSTD_compressBlock_splitBlock_internal: compresses the block at src[ip], whose sequences are in
   * seqStore, as one or more blocks at dst[op]. Returns the total size, headers included.
   */
  int compressBlockSplit(ZstdFrameWriter fw, ZstdSeqStore seqStore, byte[] dst, int op,
    int outLimit, byte[] src, int ip, int blockSize, boolean lastBlock, boolean isFirstBlock,
    ZstdCParams cParams, ZstdEntropyWorkspace ws) {
    prepareChunk(seqStore);
    int numSplits = deriveBlockSplits(fw, seqStore, cParams, ws);
    BlockState prev = fw.prevBlockState();
    System.arraycopy(prev.rep, 0, dRep, 0, ZSTD_REP_NUM);
    System.arraycopy(prev.rep, 0, cRep, 0, ZSTD_REP_NUM);
    if (numSplits == 0) {
      return compressSeqStoreSingleBlock(fw, seqStore, dst, op, outLimit, src, ip, blockSize,
        lastBlock, false, isFirstBlock, cParams, ws);
    }
    int cSize = 0;
    int srcBytesTotal = 0;
    int start = 0;
    for (int i = 0; i <= numSplits; i++) {
      boolean lastPartition = i == numSplits;
      boolean lastBlockEntireSrc = false;
      int end = partitions[i];
      int srcBytes = seqStore.countLiteralsBytes(start, end) + seqStore.countMatchBytes(start, end);
      srcBytesTotal += srcBytes;
      if (lastPartition) {
        // the last partition also holds the last literals of the block
        srcBytes += blockSize - srcBytesTotal;
        lastBlockEntireSrc = lastBlock;
      }
      chunk.copyChunkOf(seqStore, start, end);
      int cSizeChunk = compressSeqStoreSingleBlock(fw, chunk, dst, op, outLimit, src, ip, srcBytes,
        lastBlockEntireSrc, true, isFirstBlock, cParams, ws);
      ip += srcBytes;
      op += cSizeChunk;
      cSize += cSizeChunk;
      start = end;
    }
    // the decoder's repeat offsets carry over to the next block
    System.arraycopy(dRep, 0, fw.prevBlockState().rep, 0, ZSTD_REP_NUM);
    return cSize;
  }
}
