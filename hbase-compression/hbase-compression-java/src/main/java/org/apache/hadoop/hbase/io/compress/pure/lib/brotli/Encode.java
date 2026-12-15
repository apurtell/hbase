/* Copyright 2013 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit ed738e842d2fbdf2d6459e39267a633c4a9b2f5d (v1.1.0),
   files c/enc/encode.c, c/enc/quality.h, c/enc/params.h and c/enc/ringbuffer.h.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The Brotli encoder state machine for one stream held in memory: input is taken in blocks of
 * {@code 1 << lgblock} bytes into a ring buffer, backward references are found, and meta-blocks are
 * written. The output equals that of the reference encoder streaming the same input with
 * BROTLI_OPERATION_FINISH. All working memory is kept from one stream to the next.
 */
@InterfaceAudience.Private
final class Encode {

  static final int MIN_WINDOW_BITS = 10;
  static final int MAX_WINDOW_BITS = 24;
  /** Largest input of one stream. */
  static final int MAX_INPUT_LENGTH = 1 << 30;

  private static final int WINDOW_GAP = 16;
  private static final int MAX_INPUT_BLOCK_BITS = 24;
  private static final int MIN_QUALITY_FOR_BLOCK_SPLIT = 4;
  private static final int CONTEXT_UTF8 = 2;
  /** Bytes past the input that are kept zero, so that hashing reads defined data. */
  private static final int SLACK = 7;

  // Parameters.
  final int quality;
  final int lgwin;
  final int lgblock;
  private long sizeHint;

  // Ring buffer.
  private final int rbSize;
  private final int rbMask;
  private final int rbTailSize;
  private final int rbTotalSize;
  /** Ring buffer data; null when no input has been taken. */
  private byte[] rbData;
  private byte[] rbStorage = new byte[0];
  private int rbCurSize;
  private int rbPos;

  // Stream state.
  private long inputPos;
  private long lastFlushPos;
  private long lastProcessedPos;
  private final int[] distCache = new int[16];
  private final int[] savedDistCache = new int[4];
  private int lastBytes;
  private int lastBytesBits;
  private int prevByte;
  private int prevByte2;
  private int[] commands = new int[0];
  private int numCommands;
  private long numLiterals;
  private long lastInsertLen;
  private boolean isLastBlockEmitted;

  private final BitStream bs = new BitStream();
  private final MetaBlockSplit mb = new MetaBlockSplit();

  /** Output of the stream; its length is {@link #outLen}. */
  private byte[] out = new byte[0];
  private int outLen;

  Encode(int quality, int lgwin) {
    this.quality = quality;
    this.lgwin = lgwin;
    this.lgblock = computeLgBlock(quality, lgwin);
    int windowBits = 1 + Math.max(lgwin, lgblock);
    this.rbSize = 1 << windowBits;
    this.rbMask = rbSize - 1;
    this.rbTailSize = 1 << lgblock;
    this.rbTotalSize = rbSize + rbTailSize;
  }

  private static int computeLgBlock(int quality, int lgwin) {
    if (quality < MIN_QUALITY_FOR_BLOCK_SPLIT) {
      return 14;
    }
    int lgblock = 16;
    if (quality >= 9 && lgwin > lgblock) {
      lgblock = Math.min(18, lgwin);
    }
    return lgblock;
  }

  /** Returns the maximal size of a meta-block. */
  private int maxMetablockSize() {
    int bits = Math.min(1 + Math.max(lgwin, lgblock), MAX_INPUT_BLOCK_BITS);
    return 1 << bits;
  }

  byte[] output() {
    return out;
  }

  int outputLength() {
    return outLen;
  }

  /**
   * Compresses {@code input[off, off + len)} into one complete stream, available from
   * {@link #output()} and {@link #outputLength()}.
   */
  void compress(byte[] input, int off, int len) {
    resetStream();
    int copied = 0;
    while (true) {
      int remainingBlockSize = remainingInputBlockSize();
      if (remainingBlockSize != 0 && copied < len) {
        int n = Math.min(remainingBlockSize, len - copied);
        copyInputToRingBuffer(input, off + copied, n, len);
        copied += n;
        continue;
      }
      boolean isLast = copied == len;
      updateSizeHint(len - copied);
      encodeData(isLast);
      if (isLast) {
        break;
      }
    }
  }

  private void resetStream() {
    sizeHint = 0;
    inputPos = 0;
    lastFlushPos = 0;
    lastProcessedPos = 0;
    distCache[0] = 4;
    distCache[1] = 11;
    distCache[2] = 15;
    distCache[3] = 16;
    System.arraycopy(distCache, 0, savedDistCache, 0, 4);
    prevByte = 0;
    prevByte2 = 0;
    numCommands = 0;
    numLiterals = 0;
    lastInsertLen = 0;
    isLastBlockEmitted = false;
    rbData = null;
    rbCurSize = 0;
    rbPos = 0;
    outLen = 0;
    encodeWindowBits();
  }

  private void encodeWindowBits() {
    if (lgwin == 16) {
      lastBytes = 0;
      lastBytesBits = 1;
    } else if (lgwin == 17) {
      lastBytes = 1;
      lastBytesBits = 7;
    } else if (lgwin > 17) {
      lastBytes = ((lgwin - 17) << 1) | 0x01;
      lastBytesBits = 4;
    } else {
      lastBytes = ((lgwin - 8) << 4) | 0x01;
      lastBytesBits = 7;
    }
  }

  private long unprocessedInputSize() {
    return inputPos - lastProcessedPos;
  }

  private int remainingInputBlockSize() {
    long delta = unprocessedInputSize();
    int blockSize = 1 << lgblock;
    if (delta >= blockSize) {
      return 0;
    }
    return blockSize - (int) delta;
  }

  private void updateSizeHint(long availableIn) {
    if (sizeHint == 0) {
      long delta = unprocessedInputSize();
      long limit = 1L << 30;
      long total;
      if (delta >= limit || availableIn >= limit || delta + availableIn >= limit) {
        total = limit;
      } else {
        total = delta + availableIn;
      }
      sizeHint = total;
    }
  }

  /**
   * Allocates the ring buffer to hold {@code buflen} bytes, keeping its contents, with zeroed slack
   * after them. When the whole input of the stream fits the ring buffer without wrapping, only that
   * much is kept.
   */
  private void ringBufferInitBuffer(int buflen) {
    int need = buflen + SLACK + 1;
    if (rbStorage.length < need) {
      byte[] n = new byte[need];
      if (rbData != null) {
        System.arraycopy(rbData, 0, n, 0, Math.min(rbData.length, rbCurSize + SLACK));
      }
      rbStorage = n;
    }
    rbData = rbStorage;
    rbCurSize = buflen;
    for (int i = 0; i < SLACK; ++i) {
      rbData[rbCurSize + i] = 0;
    }
  }

  private void ringBufferWrite(byte[] bytes, int off, int n, int streamLength) {
    if (rbPos == 0 && n < rbTailSize) {
      // Special case for the first write: to process the first block, we don't need to allocate
      // the whole ring-buffer and we don't need the tail either.
      rbPos = n;
      ringBufferInitBuffer(rbPos);
      System.arraycopy(bytes, off, rbData, 0, n);
      return;
    }
    if (rbCurSize < rbTotalSize) {
      if (streamLength + 2 * SLACK < rbSize) {
        // The stream never reaches the end of the ring buffer: hold just the stream.
        if (rbCurSize < streamLength) {
          ringBufferInitBuffer(streamLength);
        }
      } else {
        // Lazily allocate the full buffer.
        ringBufferInitBuffer(rbTotalSize);
        // Initialize the last two bytes to zero, so that we don't have to worry later when we
        // copy the last two bytes to the first two positions.
        rbData[rbSize - 2] = 0;
        rbData[rbSize - 1] = 0;
        // Initialize tail; might be touched by "best_len++" optimization when ring buffer is
        // "full".
        rbData[rbSize] = (byte) 241;
      }
    }
    int maskedPos = rbPos & rbMask;
    // The length of the writes is limited so that we do not need to worry about a write.
    if (rbCurSize == rbTotalSize && maskedPos < rbTailSize) {
      // Just fill the tail buffer with the beginning data.
      int p = rbSize + maskedPos;
      System.arraycopy(bytes, off, rbData, p, Math.min(n, rbTailSize - maskedPos));
    }
    if (maskedPos + n <= rbSize) {
      // A single write fits.
      System.arraycopy(bytes, off, rbData, maskedPos, n);
    } else {
      // Split into two writes. Copy into the end of the buffer, including the tail buffer.
      System.arraycopy(bytes, off, rbData, maskedPos, Math.min(n, rbTotalSize - maskedPos));
      // Copy into the beginning of the buffer
      System.arraycopy(bytes, off + (rbSize - maskedPos), rbData, 0, n - (rbSize - maskedPos));
    }
    rbPos += n;
  }

  private void copyInputToRingBuffer(byte[] input, int off, int n, int streamLength) {
    ringBufferWrite(input, off, n, streamLength);
    inputPos += n;
    // If needed, initialize 7 more bytes in the ring buffer to make the hashing not depend on
    // uninitialized data. Only clear during the first round of ring-buffer writes.
    if (rbPos <= rbMask) {
      Arrays.fill(rbData, rbPos, rbPos + SLACK, (byte) 0);
    }
  }

  private void ensureCommands(int n) {
    if (commands.length < n * Commands.STRIDE) {
      commands = Arrays.copyOf(commands, n * Commands.STRIDE);
    }
  }

  /** Marks all input as processed. */
  private void updateLastProcessedPos() {
    lastProcessedPos = inputPos;
  }

  private void appendOutput(byte[] src, int len) {
    if (out.length < outLen + len) {
      out = Arrays.copyOf(out, Math.max(outLen + len, out.length + (out.length >> 1)));
    }
    System.arraycopy(src, 0, out, outLen, len);
    outLen += len;
  }

  /** Processes the accumulated input data, writing a meta-block if one is complete. */
  private void encodeData(boolean isLast) {
    long delta = unprocessedInputSize();
    int bytes = (int) delta;
    int wrappedLastProcessedPos = (int) lastProcessedPos;
    if (delta == 0) {
      // No new input; still might want to finish.
      if (rbData == null) {
        // No input has been processed so far.
        if (isLast) {
          // Emit complete finalized stream.
          lastBytes |= 3 << lastBytesBits;
          lastBytesBits += 2;
          byte[] tiny = { (byte) lastBytes, (byte) (lastBytes >>> 8) };
          appendOutput(tiny, (lastBytesBits + 7) >>> 3);
        }
        return;
      } else if (!isLast) {
        return;
      }
    }
    if (isLastBlockEmitted) {
      throw new IllegalStateException("Data after the last block");
    }
    if (isLast) {
      isLastBlockEmitted = true;
    }
    // Theoretical max number of commands is 1 per 2 bytes.
    int newsize = numCommands + bytes / 2 + 1;
    if (newsize * Commands.STRIDE > commands.length) {
      // Reserve a bit more memory to allow merging with a next block without reallocation.
      newsize += (bytes / 4) + 16;
      ensureCommands(newsize);
    }
    byte[] data = rbData;
    int mask = rbMask;
    // All input of this block is held as one insert.
    lastInsertLen += bytes;
    {
      final int maxLength = maxMetablockSize();
      final long maxLiterals = maxLength / 8;
      final long maxCommands = maxLength / 8;
      final long processedBytes = inputPos - lastFlushPos;
      // If maximal possible additional block doesn't fit metablock, flush now.
      final boolean nextInputFitsMetablock = processedBytes + (1 << lgblock) <= maxLength;
      if (
        !isLast && nextInputFitsMetablock && numLiterals < maxLiterals && numCommands < maxCommands
      ) {
        // Merge with next input block. Everything will happen later.
        updateLastProcessedPos();
        return;
      }
    }
    // Create the last insert-only command.
    if (lastInsertLen > 0) {
      Commands.initInsertCommand(commands, numCommands++, (int) lastInsertLen);
      numLiterals += lastInsertLen;
      lastInsertLen = 0;
    }
    if (!isLast && inputPos == lastFlushPos) {
      // We have no new input data and we don't have to finish the stream, so nothing to do.
      return;
    }
    final int metablockSize = (int) (inputPos - lastFlushPos);
    bs.ensureStorage(2 * metablockSize + 503);
    bs.ix = lastBytesBits;
    bs.storage[0] = (byte) lastBytes;
    bs.storage[1] = (byte) (lastBytes >>> 8);
    writeMetaBlockInternal(data, mask, lastFlushPos, metablockSize, isLast, CONTEXT_UTF8);
    lastBytes = bs.storage[bs.ix >>> 3] & 0xFF;
    lastBytesBits = bs.ix & 7;
    lastFlushPos = inputPos;
    updateLastProcessedPos();
    if (lastFlushPos > 0) {
      prevByte = data[(int) (lastFlushPos - 1) & mask] & 0xFF;
    }
    if (lastFlushPos > 1) {
      prevByte2 = data[(int) (lastFlushPos - 2) & mask] & 0xFF;
    }
    numCommands = 0;
    numLiterals = 0;
    // Save the state of the distance cache in case we need to restore it for emitting an
    // uncompressed block.
    System.arraycopy(distCache, 0, savedDistCache, 0, 4);
    appendOutput(bs.storage, bs.ix >>> 3);
  }

  private static boolean shouldCompress(byte[] data, int mask, long lastFlushPos, int bytes,
    long numLiterals, int numCommands, int[] literalHisto) {
    if (bytes <= 2) {
      return false;
    }
    if (numCommands < (bytes >>> 8) + 2) {
      if ((double) numLiterals > 0.99 * (double) bytes) {
        final int sampleRate = 13;
        final double minEntropy = 7.92;
        final double bitCostThreshold = (double) bytes * minEntropy / sampleRate;
        int t = (bytes + sampleRate - 1) / sampleRate;
        int pos = (int) lastFlushPos;
        Arrays.fill(literalHisto, 0, 256, 0);
        for (int i = 0; i < t; i++) {
          ++literalHisto[data[pos & mask] & 0xFF];
          pos += sampleRate;
        }
        if (FastLog.bitsEntropy(literalHisto, 0, 256) > bitCostThreshold) {
          return false;
        }
      }
    }
    return true;
  }

  private final int[] literalHistoScratch = new int[256];

  private void writeMetaBlockInternal(byte[] data, int mask, long lastFlushPos, int bytes,
    boolean isLast, int literalContextMode) {
    final int wrappedLastFlushPos = (int) lastFlushPos;
    if (bytes == 0) {
      // Write the ISLAST and ISEMPTY bits.
      bs.writeBits(2, 3);
      bs.ix = (bs.ix + 7) & ~7;
      return;
    }
    if (
      !shouldCompress(data, mask, lastFlushPos, bytes, numLiterals, numCommands,
        literalHistoScratch)
    ) {
      // Restore the distance cache, as its last update by CreateBackwardReferences is now unused.
      System.arraycopy(savedDistCache, 0, distCache, 0, 4);
      bs.storeUncompressedMetaBlock(isLast, data, wrappedLastFlushPos, mask, bytes);
      return;
    }
    int savedLastBytes = (bs.storage[0] & 0xFF) | ((bs.storage[1] & 0xFF) << 8);
    int savedLastBytesBits = bs.ix;
    mb.reset();
    buildSingleTypeMetaBlock(data, wrappedLastFlushPos, mask);
    optimizeHistograms();
    bs.storeMetaBlock(data, wrappedLastFlushPos, bytes, mask, prevByte, prevByte2, isLast,
      Context.LOOKUP, literalContextMode, commands, numCommands, mb);
    if (bytes + 4 < (bs.ix >>> 3)) {
      // Restore the distance cache and last byte.
      System.arraycopy(savedDistCache, 0, distCache, 0, 4);
      bs.storage[0] = (byte) savedLastBytes;
      bs.storage[1] = (byte) (savedLastBytes >>> 8);
      bs.ix = savedLastBytesBits;
      bs.storeUncompressedMetaBlock(isLast, data, wrappedLastFlushPos, mask, bytes);
    }
  }

  /** Builds a meta-block split with a single block type for each category. */
  private void buildSingleTypeMetaBlock(byte[] data, int pos, int mask) {
    mb.literalHistograms = MetaBlockSplit.ensure(mb.literalHistograms, 256);
    mb.commandHistograms = MetaBlockSplit.ensure(mb.commandHistograms, 704);
    mb.distanceHistograms = MetaBlockSplit.ensure(mb.distanceHistograms, 64);
    Arrays.fill(mb.literalHistograms, 0, 256, 0);
    Arrays.fill(mb.commandHistograms, 0, 704, 0);
    Arrays.fill(mb.distanceHistograms, 0, 64, 0);
    int nLit = 0;
    int nDist = 0;
    for (int i = 0; i < numCommands; ++i) {
      ++mb.commandHistograms[Commands.cmdPrefix(commands, i)];
      for (int j = Commands.insertLen(commands, i); j != 0; --j) {
        ++mb.literalHistograms[data[pos & mask] & 0xFF];
        ++pos;
        ++nLit;
      }
      int copyLen = Commands.copyLen(commands, i);
      pos += copyLen;
      if (copyLen != 0 && Commands.cmdPrefix(commands, i) >= 128) {
        ++mb.distanceHistograms[Commands.distPrefix(commands, i) & 0x3FF];
        ++nDist;
      }
    }
    setSingleBlock(mb.literalSplit, nLit);
    setSingleBlock(mb.commandSplit, numCommands);
    setSingleBlock(mb.distanceSplit, nDist);
    mb.literalHistogramsSize = 1;
    mb.commandHistogramsSize = 1;
    mb.distanceHistogramsSize = 1;
  }

  private static void setSingleBlock(MetaBlockSplit.BlockSplit split, int length) {
    split.ensureCapacity(1);
    split.numTypes = 1;
    split.numBlocks = 1;
    split.types[0] = 0;
    split.lengths[0] = length;
  }

  private final byte[] goodForRle = new byte[MetaBlockSplit.NUM_COMMAND_SYMBOLS];

  private void optimizeHistograms() {
    for (int i = 0; i < mb.literalHistogramsSize; ++i) {
      EntropyEncode.optimizeHuffmanCountsForRle(MetaBlockSplit.NUM_LITERAL_SYMBOLS,
        mb.literalHistograms, i * MetaBlockSplit.NUM_LITERAL_SYMBOLS, goodForRle);
    }
    for (int i = 0; i < mb.commandHistogramsSize; ++i) {
      EntropyEncode.optimizeHuffmanCountsForRle(MetaBlockSplit.NUM_COMMAND_SYMBOLS,
        mb.commandHistograms, i * MetaBlockSplit.NUM_COMMAND_SYMBOLS, goodForRle);
    }
    for (int i = 0; i < mb.distanceHistogramsSize; ++i) {
      EntropyEncode.optimizeHuffmanCountsForRle(MetaBlockSplit.NUM_DISTANCE_SYMBOLS,
        mb.distanceHistograms, i * MetaBlockSplit.NUM_DISTANCE_SYMBOLS, goodForRle);
    }
  }
}
