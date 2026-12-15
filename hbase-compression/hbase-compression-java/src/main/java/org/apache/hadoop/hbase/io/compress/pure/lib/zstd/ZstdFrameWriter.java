/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (lib/compress/zstd_compress.c, frame and
 * block compression).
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
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.FSE_REPEAT_VALID;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAGIC_NUMBER;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MIN_CBLOCK_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_BLOCKHEADERSIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_BLOCKSIZE_MAX;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_REP_NUM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.highbit32;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.writeLE16;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.writeLE24;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.writeLE32;

import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdEntropyStage.BlockState;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Single-shot frame compression for the ported compressor: frame header, the block loop
 * (ZSTD_compress_frameChunk), per-block sequence collection and entropy coding
 * (ZSTD_compressBlock_internal, ZSTD_buildSeqStore) with the choice of raw, RLE and compressed
 * blocks, and the content checksum. The frame header and checksum are written in the same form as
 * {@link ZstdFrameCompressor}: content size always present, checksum always present, single segment
 * when the window covers the input.
 * <p>
 * An instance is a compression context (ZSTD_CCtx): it keeps the match state, the sequence store,
 * the entropy tables and their scratch space from one frame to the next, so that a compressor
 * reused for many inputs allocates nothing once its tables have grown to the size its level and
 * inputs need. Every frame is compressed as by a new context. An instance is not thread safe.
 */
@InterfaceAudience.Private
final class ZstdFrameWriter {

  private static final int CHECKSUM_FLAG = 0b100;
  private static final int SINGLE_SEGMENT_FLAG = 0b100000;
  private static final int MIN_WINDOW_LOG = 10;
  private static final int RLE_MAX_LENGTH = 25;

  private final ZstdTuning tuning;
  private final ZstdMatchState ms = new ZstdMatchState();
  private final ZstdEntropyWorkspace ws = new ZstdEntropyWorkspace();
  private final ZstdPreSplit preSplit = new ZstdPreSplit();
  private ZstdBlockSplitter blockSplitter;
  private BlockState prev = new BlockState();
  private BlockState next = new BlockState();
  private ZstdSeqStore seqStore;
  /** The parameters and checksum of the frame being written in chunks, if any */
  private ZstdCParams chunkCParams;
  private XxHash64 chunkHash;
  private boolean firstChunk;

  ZstdFrameWriter() {
    this(ZstdTuning.REFERENCE);
  }

  /** A writer applying the given settings to the parameters of each level. */
  ZstdFrameWriter(ZstdTuning tuning) {
    this.tuning = tuning;
  }

  /**
   * Compresses input[inOff, inOff + len) as one frame into out starting at outOff, writing at most
   * maxOut bytes. Returns the frame size.
   */
  int compress(byte[] in, int inOff, int len, byte[] out, int outOff, int maxOut, int level) {
    return compress(in, inOff, len, out, outOff, maxOut, level, ZstdFrameOptions.DEFAULT);
  }

  /** As above, writing the frame with the given frame options. */
  int compress(byte[] in, int inOff, int len, byte[] out, int outOff, int maxOut, int level,
    ZstdFrameOptions options) {
    final ZstdCParams cParams =
      tuning.apply(ZstdCParams.getCParams(tuning.parametersLevel(level), len));
    final int outLimit = outOff + maxOut;
    int op = outOff;

    checkSpace(op, 4, outLimit);
    writeLE32(out, op, MAGIC_NUMBER);
    op += 4;
    op = writeFrameHeader(out, op, outLimit, len, 1 << cParams.windowLog, options);
    op = compressFrame(in, inOff, len, out, op, outLimit, cParams, true, true);
    if (options.checksum()) {
      checkSpace(op, 4, outLimit);
      writeLE32(out, op, (int) XxHash64.hash(0, in, inOff, len));
      op += 4;
    }
    return op - outOff;
  }

  /**
   * Writes the magic number and the header of a frame whose size is not known when it starts, to be
   * written in chunks of at most chunkSize bytes with {@link #compressChunk}: no content size, the
   * window of the level's parameters for the chunk size, and a checksum flag if the options give
   * one. Returns the bytes written.
   */
  int beginFrame(byte[] out, int outOff, int maxOut, int level, int chunkSize,
    ZstdFrameOptions options) {
    final ZstdCParams cParams =
      tuning.apply(ZstdCParams.getCParams(tuning.parametersLevel(level), chunkSize));
    final int outLimit = outOff + maxOut;
    int op = outOff;
    checkSpace(op, 4 + 2, outLimit);
    writeLE32(out, op, MAGIC_NUMBER);
    op += 4;
    // no content size and not single segment; the window is a power of two
    out[op++] = (byte) (options.checksum() ? CHECKSUM_FLAG : 0);
    out[op++] = (byte) ((cParams.windowLog - MIN_WINDOW_LOG) << 3);
    chunkCParams = cParams;
    chunkHash = options.checksum() ? new XxHash64() : null;
    firstChunk = true;
    return op - outOff;
  }

  /**
   * Compresses one chunk of a frame begun with {@link #beginFrame}, as blocks of the frame, the
   * frame's checksum following the last chunk if it has one. Every chunk is compressed with the
   * frame's parameters. Matches are found within the chunk, while repeat offsets and entropy tables
   * continue from the previous chunk, as the decoder keeps them from block to block. Returns the
   * bytes written.
   */
  int compressChunk(byte[] in, int inOff, int len, byte[] out, int outOff, int maxOut,
    boolean lastChunk) {
    if (chunkCParams == null) {
      throw new IllegalStateException("No frame was begun");
    }
    final int outLimit = outOff + maxOut;
    int op =
      compressFrame(in, inOff, len, out, outOff, outLimit, chunkCParams, firstChunk, lastChunk);
    firstChunk = false;
    if (chunkHash != null) {
      chunkHash.update(in, inOff, len);
    }
    if (lastChunk) {
      if (chunkHash != null) {
        checkSpace(op, 4, outLimit);
        writeLE32(out, op, (int) chunkHash.hash());
        op += 4;
      }
      chunkCParams = null;
      chunkHash = null;
    }
    return op - outOff;
  }

  static void checkSpace(int op, int needed, int outLimit) {
    if (outLimit - op < needed) {
      throw new IllegalArgumentException("Output buffer too small");
    }
  }

  private static int writeFrameHeader(byte[] out, int op, int outLimit, int inputSize,
    int windowSize, ZstdFrameOptions options) {
    checkSpace(op, ZstdFrameCompressor.MAX_FRAME_HEADER_SIZE, outLimit);
    int contentSizeDescriptor = options.contentSizeDescriptor(inputSize);
    int frameHeaderDescriptor =
      (contentSizeDescriptor << 6) | (options.checksum() ? CHECKSUM_FLAG : 0);
    boolean singleSegment = windowSize >= inputSize;
    if (singleSegment) {
      frameHeaderDescriptor |= SINGLE_SEGMENT_FLAG;
    }
    out[op++] = (byte) frameHeaderDescriptor;
    if (!singleSegment) {
      // windowSize is a power of two here, so the mantissa is zero
      int exponent = highbit32(windowSize);
      out[op++] = (byte) ((exponent - MIN_WINDOW_LOG) << 3);
    }
    switch (contentSizeDescriptor) {
      case 0:
        if (singleSegment) {
          out[op++] = (byte) inputSize;
        }
        break;
      case 1:
        writeLE16(out, op, inputSize - 256);
        op += 2;
        break;
      default:
        writeLE32(out, op, inputSize);
        op += 4;
        break;
    }
    return op;
  }

  /**
   * ZSTD_compress_frameChunk for an input that is the whole of a chunk of the frame: the first
   * chunk starts the frame's block state, the blocks of the last chunk end the frame. The match
   * state starts again with each chunk.
   */
  private int compressFrame(byte[] in, int inOff, int len, byte[] out, int op, int outLimit,
    ZstdCParams cParams, boolean firstChunk, boolean lastChunk) {
    final int windowSize = 1 << cParams.windowLog;
    final int blockSizeMax = Math.min(ZSTD_BLOCKSIZE_MAX, windowSize);
    final int maxDist = windowSize;

    if (len == 0) {
      if (!lastChunk) {
        return op;
      }
      // an empty last chunk is one empty raw block
      checkSpace(op, ZSTD_BLOCKHEADERSIZE, outLimit);
      writeLE24(out, op, 1 + (BT_RAW << 1));
      return op + ZSTD_BLOCKHEADERSIZE;
    }

    final ZstdMatchState ms = this.ms;
    ms.reset(cParams, in, inOff, len, ZstdLazyMatchFinders.useRowMatchFinder(cParams));
    final int divider = (cParams.minMatch == 3) ? 3 : 4;
    final ZstdSeqStore seqStore = seqStore(blockSizeMax / divider + 1, blockSizeMax);
    if (firstChunk) {
      prev.reset();
      next.reset();
    }
    ZstdBlockSplitter splitter = null;
    if (ZstdBlockSplitter.enabled(cParams)) {
      if (blockSplitter == null) {
        blockSplitter = new ZstdBlockSplitter();
      }
      splitter = blockSplitter;
    }

    int ip = inOff;
    int remaining = len;
    boolean isFirstBlock = firstChunk;
    // bytes saved so far, block headers included; the pre-block splitter needs some
    long savings = 0;
    while (remaining > 0) {
      final int blockSize =
        preSplit.optimalBlockSize(in, ip, remaining, blockSizeMax, cParams.strategy, savings);
      final boolean lastBlock = lastChunk && blockSize == remaining;
      final int lastBlockBit = lastBlock ? 1 : 0;
      checkSpace(op, ZSTD_BLOCKHEADERSIZE + MIN_CBLOCK_SIZE + 1, outLimit);

      ms.enforceMaxDist(ip, maxDist);
      if (ms.nextToUpdate < ms.lowLimit) {
        ms.nextToUpdate = ms.lowLimit;
      }

      if (splitter != null) {
        // ZSTD_compressBlock_splitBlock
        int cSize;
        if (buildSeqStore(ms, seqStore, prev, next, in, ip, blockSize)) {
          cSize = splitter.compressBlockSplit(this, seqStore, out, op, outLimit, in, ip, blockSize,
            lastBlock, isFirstBlock, cParams, ws);
        } else {
          if (prev.offcodeRepeatMode == FSE_REPEAT_VALID) {
            prev.offcodeRepeatMode = FSE_REPEAT_CHECK;
          }
          checkSpace(op, ZSTD_BLOCKHEADERSIZE + blockSize, outLimit);
          writeLE24(out, op, lastBlockBit + (BT_RAW << 1) + (blockSize << 3));
          System.arraycopy(in, ip, out, op + ZSTD_BLOCKHEADERSIZE, blockSize);
          cSize = ZSTD_BLOCKHEADERSIZE + blockSize;
        }
        savings += blockSize - cSize;
        ip += blockSize;
        remaining -= blockSize;
        op += cSize;
        isFirstBlock = false;
        continue;
      }

      int cSize = compressBlockInternal(ms, seqStore, prev, next, cParams, in, ip, blockSize, out,
        op + ZSTD_BLOCKHEADERSIZE, outLimit - op - ZSTD_BLOCKHEADERSIZE, isFirstBlock, ws);
      if (cSize > 1) {
        BlockState tmp = prev;
        prev = next;
        next = tmp;
      }
      if (prev.offcodeRepeatMode == FSE_REPEAT_VALID) {
        prev.offcodeRepeatMode = FSE_REPEAT_CHECK;
      }

      if (cSize == 0) {
        checkSpace(op, ZSTD_BLOCKHEADERSIZE + blockSize, outLimit);
        writeLE24(out, op, lastBlockBit + (BT_RAW << 1) + (blockSize << 3));
        System.arraycopy(in, ip, out, op + ZSTD_BLOCKHEADERSIZE, blockSize);
        cSize = ZSTD_BLOCKHEADERSIZE + blockSize;
      } else if (cSize == 1) {
        writeLE24(out, op, lastBlockBit + (BT_RLE << 1) + (blockSize << 3));
        cSize = ZSTD_BLOCKHEADERSIZE + 1;
      } else {
        writeLE24(out, op, lastBlockBit + (BT_COMPRESSED << 1) + (cSize << 3));
        cSize += ZSTD_BLOCKHEADERSIZE;
      }
      savings += blockSize - cSize;
      ip += blockSize;
      remaining -= blockSize;
      op += cSize;
      isFirstBlock = false;
    }
    return op;
  }

  /** The entropy tables and repeat offsets of the last compressed block. */
  BlockState prevBlockState() {
    return prev;
  }

  /** The entropy tables and repeat offsets being built for the current block. */
  BlockState nextBlockState() {
    return next;
  }

  /** ZSTD_blockState_confirmRepcodesAndEntropyTables: the current block was compressed. */
  void confirmBlockState() {
    BlockState tmp = prev;
    prev = next;
    next = tmp;
  }

  /** The sequence store, grown if it cannot hold the sequences and literals of one block. */
  private ZstdSeqStore seqStore(int maxNbSeq, int maxNbLit) {
    ZstdSeqStore s = seqStore;
    if (s == null || s.offBase.length < maxNbSeq || s.lit.length < maxNbLit) {
      s = new ZstdSeqStore(Math.max(maxNbSeq, s == null ? 0 : s.offBase.length),
        Math.max(maxNbLit, s == null ? 0 : s.lit.length));
      seqStore = s;
    }
    return s;
  }

  /**
   * ZSTD_compressBlock_internal: returns 0 to store the block raw, 1 for an RLE block (the byte is
   * written at dst[op]), or the compressed size.
   */
  private static int compressBlockInternal(ZstdMatchState ms, ZstdSeqStore seqStore,
    BlockState prev, BlockState next, ZstdCParams cParams, byte[] src, int ip, int srcSize,
    byte[] dst, int op, int dstCapacity, boolean isFirstBlock, ZstdEntropyWorkspace ws) {
    if (!buildSeqStore(ms, seqStore, prev, next, src, ip, srcSize)) {
      return 0;
    }
    int cSize = ZstdEntropyStage.entropyCompressSeqStore(seqStore, prev, next, cParams, dst, op,
      dstCapacity, srcSize, ws);
    if (!isFirstBlock && cSize < RLE_MAX_LENGTH && isRLE(src, ip, srcSize)) {
      cSize = 1;
      dst[op] = src[ip];
    }
    return cSize;
  }

  /**
   * ZSTD_buildSeqStore: finds the sequences of the block into seqStore and its repeat offsets into
   * next. Returns false, finding nothing, if the block is too small to compress.
   */
  private static boolean buildSeqStore(ZstdMatchState ms, ZstdSeqStore seqStore, BlockState prev,
    BlockState next, byte[] src, int ip, int srcSize) {
    if (srcSize < MIN_CBLOCK_SIZE + ZSTD_BLOCKHEADERSIZE + 1 + 1) {
      return false;
    }
    seqStore.reset();
    {
      // limited update after a very long match
      int curr = ip - ms.base;
      if (curr > ms.nextToUpdate + 384) {
        ms.nextToUpdate = curr - Math.min(192, curr - ms.nextToUpdate - 384);
      }
    }
    System.arraycopy(prev.rep, 0, next.rep, 0, ZSTD_REP_NUM);
    int lastLLSize = selectBlockCompressor(ms, seqStore, next.rep, ip, srcSize);
    seqStore.storeLastLiterals(src, ip + srcSize - lastLLSize, lastLLSize);
    return true;
  }

  private static int lazySearchMethod(ZstdMatchState ms) {
    return ms.tagTable != null ? ZstdLazyMatchFinders.SEARCH_ROW : ZstdLazyMatchFinders.SEARCH_HC;
  }

  private static int selectBlockCompressor(ZstdMatchState ms, ZstdSeqStore seqStore, int[] rep,
    int ip, int srcSize) {
    switch (ms.cParams.strategy) {
      case ZstdCParams.ZSTD_FAST:
        return ZstdFastMatchFinders.compressBlockFast(ms, seqStore, rep, ip, srcSize);
      case ZstdCParams.ZSTD_DFAST:
        return ZstdFastMatchFinders.compressBlockDoubleFast(ms, seqStore, rep, ip, srcSize);
      case ZstdCParams.ZSTD_GREEDY:
        return ZstdLazyMatchFinders.compressBlockLazyGeneric(ms, seqStore, rep, ip, srcSize,
          lazySearchMethod(ms), 0);
      case ZstdCParams.ZSTD_LAZY:
        return ZstdLazyMatchFinders.compressBlockLazyGeneric(ms, seqStore, rep, ip, srcSize,
          lazySearchMethod(ms), 1);
      case ZstdCParams.ZSTD_LAZY2:
        return ZstdLazyMatchFinders.compressBlockLazyGeneric(ms, seqStore, rep, ip, srcSize,
          lazySearchMethod(ms), 2);
      case ZstdCParams.ZSTD_BTLAZY2:
        return ZstdLazyMatchFinders.compressBlockLazyGeneric(ms, seqStore, rep, ip, srcSize,
          ZstdLazyMatchFinders.SEARCH_BT, 2);
      case ZstdCParams.ZSTD_BTOPT:
        return ZstdOptParser.compressBlockBtOpt(ms, seqStore, rep, ip, srcSize);
      case ZstdCParams.ZSTD_BTULTRA:
        return ZstdOptParser.compressBlockBtUltra(ms, seqStore, rep, ip, srcSize);
      case ZstdCParams.ZSTD_BTULTRA2:
        return ZstdOptParser.compressBlockBtUltra2(ms, seqStore, rep, ip, srcSize);
      default:
        throw new IllegalStateException("Unknown strategy " + ms.cParams.strategy);
    }
  }

  /** ZSTD_isRLE */
  static boolean isRLE(byte[] src, int off, int length) {
    byte value = src[off];
    for (int i = off + 1; i < off + length; i++) {
      if (src[i] != value) {
        return false;
      }
    }
    return true;
  }
}
