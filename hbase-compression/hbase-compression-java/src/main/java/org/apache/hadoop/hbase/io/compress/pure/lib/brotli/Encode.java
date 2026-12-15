/* Copyright 2013 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit 028fb5a23661f123017c060daa546b55cf4bde29 (v1.2.0),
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
  private static final int MIN_QUALITY_FOR_CONTEXT_MODELING = 5;
  private static final int MIN_QUALITY_FOR_HQ_CONTEXT_MODELING = 7;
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

  // Backward reference search.
  private final BackwardReferences br = new BackwardReferences();
  private HashForgetfulChain forgetfulChain;
  private HashLongestMatch longestMatch;
  private HashLongestMatch64 longestMatch64;
  /** Hasher of the current stream; null until the first input block is processed. */
  private Hasher hasher;
  private int extendedBytes;
  private int extendedPos;

  private final BitStream bs = new BitStream();
  private final MetaBlockSplit mb = new MetaBlockSplit();

  /** Output of the stream; its length is {@link #outLen}. */
  private byte[] out = new byte[1];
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
    if (len == 0) {
      // An empty stream is one byte: a window of 16 bits, ISLAST and ISEMPTY.
      out[0] = 6;
      outLen = 1;
      return;
    }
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
    hasher = null;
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

  /** Chooses the hasher for the stream, by window and size hint. */
  private Hasher chooseHasher() {
    if (lgwin <= 16) {
      if (forgetfulChain == null) {
        forgetfulChain = new HashForgetfulChain(quality);
      }
      return forgetfulChain;
    } else if (sizeHint >= (1 << 20) && lgwin >= 19) {
      if (longestMatch64 == null) {
        longestMatch64 = new HashLongestMatch64(quality - 1, 4);
      }
      return longestMatch64;
    } else {
      if (longestMatch == null) {
        longestMatch = new HashLongestMatch(quality < 7 ? 14 : 15, quality - 1, 4);
      }
      return longestMatch;
    }
  }

  private void initOrStitchToPreviousBlock(byte[] data, int mask, int position, int inputSize,
    boolean isLast) {
    if (hasher == null) {
      boolean oneShot = position == 0 && isLast;
      hasher = chooseHasher();
      hasher.resetDictionaryStatistics();
      hasher.prepare(oneShot, inputSize, data);
    }
    hasher.stitchToPreviousBlock(inputSize, position, data, mask);
  }

  /**
   * Extends the copy of the last command while the input continues to repeat at its distance. Sets
   * {@link #extendedBytes} and {@link #extendedPos} to the input left after it.
   */
  private void extendLastCommand(byte[] data, int mask, int bytes, int wrappedLastProcessedPos) {
    final int last = numCommands - 1;
    final long maxBackwardDistance = (1L << lgwin) - WINDOW_GAP;
    final long lastCopyLen = Commands.copyLen(commands, last);
    final long lastProcessed = lastProcessedPos - lastCopyLen;
    final long maxDistance = Math.min(lastProcessed, maxBackwardDistance);
    final long cmdDist = distCache[0];
    final int distanceCode = Commands.restoreDistanceCode(commands, last, 0, 0);
    if (
      distanceCode < Commands.NUM_DISTANCE_SHORT_CODES
        || distanceCode - (Commands.NUM_DISTANCE_SHORT_CODES - 1) == cmdDist
    ) {
      if (cmdDist >= 0 && cmdDist <= maxDistance) {
        final int base = last * Commands.STRIDE;
        while (
          bytes != 0 && data[wrappedLastProcessedPos & mask]
              == data[(wrappedLastProcessedPos - (int) cmdDist) & mask]
        ) {
          commands[base + 1]++;
          bytes--;
          wrappedLastProcessedPos++;
        }
      }
      // The copy length is at most the meta-block size, and thus expressible.
      int raw = Commands.copyLenRaw(commands, last);
      Commands.setCmdPrefix(commands, last,
        Commands.getLengthCode(Commands.insertLen(commands, last), (raw & 0x1FFFFFF) + (raw >>> 25),
          (Commands.distPrefix(commands, last) & 0x3FF) == 0));
    }
    extendedBytes = bytes;
    extendedPos = wrappedLastProcessedPos;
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
    initOrStitchToPreviousBlock(data, mask, wrappedLastProcessedPos, bytes, isLast);
    if (numCommands > 0 && lastInsertLen == 0) {
      extendLastCommand(data, mask, bytes, wrappedLastProcessedPos);
      bytes = extendedBytes;
      wrappedLastProcessedPos = extendedPos;
    }
    br.lastInsertLen = (int) lastInsertLen;
    br.createBackwardReferences(bytes, wrappedLastProcessedPos, data, mask, lgwin, hasher,
      distCache, commands, numCommands);
    lastInsertLen = br.lastInsertLen;
    numCommands += br.numCommandsAdded;
    numLiterals += br.numLiteralsAdded;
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
        final double bitCostThreshold = (double) bytes * minEntropy * INV_SAMPLE_RATE;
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

  private static final double INV_SAMPLE_RATE = 1.0 / 13.0;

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
    decideOverLiteralContextModeling(data, wrappedLastFlushPos, bytes, mask);
    greedy.build(data, wrappedLastFlushPos, mask, prevByte, prevByte2, Context.LOOKUP,
      literalContextMode << 9, numLiteralContexts, literalContextMap, commands, numCommands, mb);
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

  private static final int[] STATIC_CONTEXT_MAP_CONTINUATION = { 1, 1, 2, 2, 0, 0, 0, 0, 0, 0, 0, 0,
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
  private static final int[] STATIC_CONTEXT_MAP_SIMPLE_UTF8 = { 0, 0, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0,
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
  private static final int[] STATIC_CONTEXT_MAP_COMPLEX_UTF8 = { 11, 11, 12, 12, // 0 special
    0, 0, 0, 0, // 4 lf
    1, 1, 9, 9, // 8 space
    2, 2, 2, 2, // !, first after space/lf and after something else.
    1, 1, 1, 1, // "
    8, 3, 3, 3, // %
    1, 1, 1, 1, // ({[
    2, 2, 2, 2, // }])
    8, 4, 4, 4, // :;
    8, 7, 4, 4, // .
    8, 0, 0, 0, // >
    3, 3, 3, 3, // [0..9]
    5, 5, 10, 5, // [A-Z]
    5, 5, 10, 5, //
    6, 6, 6, 6, // [a-z]
    6, 6, 6, 6, //
  };
  private static final int[] UTF8_PREFIX_LUT = { 0, 0, 1, 2 };

  private final MetaBlockGreedy greedy = new MetaBlockGreedy();
  private final int[] arena = new int[14 * 32];
  private final int[] monogramHisto = new int[3];
  private final int[] twoPrefixHisto = new int[6];
  private int numLiteralContexts;
  private int[] literalContextMap;

  /** Returns the Shannon entropy estimate of a population, in bits. */
  private static double estimateEntropy(int[] population, int offset, int size) {
    long total = 0;
    double result = 0;
    for (int i = 0; i < size; ++i) {
      long p = population[offset + i] & 0xFFFFFFFFL;
      total += p;
      result += (double) p * FastLog.fastLog2(p);
    }
    result = (double) total * FastLog.fastLog2(total) - result;
    return result;
  }

  /**
   * Decides about the context map based on the ability of the prediction ability of the previous
   * byte UTF8-prefix on the next byte. The prediction ability is calculated as Shannon entropy.
   * Here we need Shannon entropy instead of 'BitsEntropy' since the prefix will be encoded with the
   * remaining 6 bits of the following byte, and BitsEntropy will assume that symbol to be stored
   * alone using Huffman coding.
   */
  private void chooseContextMap(int[] bigramHisto) {
    Arrays.fill(monogramHisto, 0);
    Arrays.fill(twoPrefixHisto, 0);
    for (int i = 0; i < 9; ++i) {
      monogramHisto[i % 3] += bigramHisto[i];
      twoPrefixHisto[i % 6] += bigramHisto[i];
    }
    double entropy1 = estimateEntropy(monogramHisto, 0, 3);
    double entropy2 = estimateEntropy(twoPrefixHisto, 0, 3) + estimateEntropy(twoPrefixHisto, 3, 3);
    double entropy3 = 0;
    for (int i = 0; i < 3; ++i) {
      entropy3 += estimateEntropy(bigramHisto, 3 * i, 3);
    }
    long total = (long) monogramHisto[0] + monogramHisto[1] + monogramHisto[2];
    double entropy0 = 1.0 / (double) total;
    entropy1 *= entropy0;
    entropy2 *= entropy0;
    entropy3 *= entropy0;
    if (quality < MIN_QUALITY_FOR_HQ_CONTEXT_MODELING) {
      // 3 context models is a bit slower, don't use it at lower qualities.
      entropy3 = entropy1 * 10;
    }
    // If expected savings by symbol are less than 0.2 bits, skip the context modeling -- in
    // exchange for faster decoding speed.
    if (entropy1 - entropy2 < 0.2 && entropy1 - entropy3 < 0.2) {
      numLiteralContexts = 1;
    } else if (entropy2 - entropy3 < 0.02) {
      numLiteralContexts = 2;
      literalContextMap = STATIC_CONTEXT_MAP_SIMPLE_UTF8;
    } else {
      numLiteralContexts = 3;
      literalContextMap = STATIC_CONTEXT_MAP_CONTINUATION;
    }
  }

  /**
   * Decides if we want to use a more complex static context map containing 13 context values, based
   * on the entropy reduction of histograms over the first 5 bits of literals.
   */
  private boolean shouldUseComplexStaticContextMap(byte[] input, int startPos, int length,
    int mask) {
    // Try the more complex static context map only for long data.
    if (sizeHint < (1 << 20)) {
      return false;
    }
    final int endPos = startPos + length;
    // To make entropy calculations faster, we collect histograms over the 5 most significant
    // bits of literals. One histogram without context and 13 additional histograms for each
    // context value.
    final int combinedHisto = 0;
    final int contextHisto = 32;
    long total = 0;
    final int lutOffset = CONTEXT_UTF8 << 9;
    Arrays.fill(arena, 0, 32 * 14, 0);
    for (; startPos + 64 <= endPos; startPos += 4096) {
      final int strideEndPos = startPos + 64;
      int prev2 = input[startPos & mask] & 0xFF;
      int prev1 = input[(startPos + 1) & mask] & 0xFF;
      // To make the analysis of the data faster we only examine 64 byte long strides at every
      // 4kB intervals.
      for (int pos = startPos + 2; pos < strideEndPos; ++pos) {
        final int literal = input[pos & mask] & 0xFF;
        final int context = STATIC_CONTEXT_MAP_COMPLEX_UTF8[Context.LOOKUP[lutOffset + prev1]
          | Context.LOOKUP[lutOffset + 256 + prev2]];
        ++total;
        ++arena[combinedHisto + (literal >> 3)];
        ++arena[contextHisto + (context << 5) + (literal >> 3)];
        prev2 = prev1;
        prev1 = literal;
      }
    }
    double entropy1 = estimateEntropy(arena, combinedHisto, 32);
    double entropy2 = 0;
    for (int i = 0; i < 13; ++i) {
      entropy2 += estimateEntropy(arena, contextHisto + (i << 5), 32);
    }
    double entropy0 = 1.0 / (double) total;
    entropy1 *= entropy0;
    entropy2 *= entropy0;
    // The triggering heuristics below were tuned by compressing the individual files of the
    // silesia corpus. If we skip this kind of context modeling for not very well compressible
    // input (i.e. entropy using context modeling is 60% of maximal entropy) or if expected
    // savings by symbol are less than 0.2 bits, then in every case when it triggers, the final
    // compression ratio is improved. Note however that this heuristics might be too strict for
    // some cases and could be tuned further.
    if (entropy2 > 3.0 || entropy1 - entropy2 < 0.2) {
      return false;
    } else {
      numLiteralContexts = 13;
      literalContextMap = STATIC_CONTEXT_MAP_COMPLEX_UTF8;
      return true;
    }
  }

  private void decideOverLiteralContextModeling(byte[] input, int startPos, int length, int mask) {
    numLiteralContexts = 1;
    literalContextMap = null;
    if (quality < MIN_QUALITY_FOR_CONTEXT_MODELING || length < 64) {
      return;
    } else if (shouldUseComplexStaticContextMap(input, startPos, length, mask)) {
      // Context map was already set, nothing else to do.
      return;
    }
    // Gather bi-gram data of the UTF8 byte prefixes. To make the analysis of UTF8 data faster we
    // only examine 64 byte long strides at every 4kB intervals.
    final int endPos = startPos + length;
    Arrays.fill(arena, 0, 9, 0);
    for (; startPos + 64 <= endPos; startPos += 4096) {
      final int strideEndPos = startPos + 64;
      int prev = UTF8_PREFIX_LUT[(input[startPos & mask] & 0xFF) >> 6] * 3;
      for (int pos = startPos + 1; pos < strideEndPos; ++pos) {
        final int literal = input[pos & mask] & 0xFF;
        ++arena[prev + UTF8_PREFIX_LUT[literal >> 6]];
        prev = UTF8_PREFIX_LUT[literal >> 6] * 3;
      }
    }
    chooseContextMap(arena);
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
