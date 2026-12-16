/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.hadoop.hbase.io.compress.pure;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import org.apache.hadoop.io.compress.BlockDecompressorStream;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Creates the decompressor streams of the Java codecs.
 */
@InterfaceAudience.Private
final class BlockDecompressorStreams {

  /**
   * The size the buffer of a decompressor stream starts at, when the codec's buffer size is larger.
   * The stream holds one compressed chunk at a time in this buffer and grows it to fit a larger
   * chunk, so starting small costs one reallocation for a large chunk, and saves allocating and
   * zeroing a buffer of the full size for every stream over small data, such as the cell blocks of
   * an RPC, which are a few KB.
   */
  static final int INITIAL_BUFFER_SIZE = 4 * 1024;

  /**
   * Returned by {@link #readLength(InputStream)} when the input ends before the first byte of a
   * length.
   */
  static final long END_OF_INPUT = -1L;

  private BlockDecompressorStreams() {
  }

  /**
   * Reads a four byte big-endian length of the block framing, with the four reads of the input
   * Hadoop's block decompressor stream makes, and returns it as an unsigned value. Returns
   * {@link #END_OF_INPUT} if all four reads find the end of the input, as they do after the last
   * block of a cell block or other data read to its end.
   * @throws EOFException if the input ends within the length
   */
  static long readLength(InputStream in) throws IOException {
    final int b1 = in.read();
    final int b2 = in.read();
    final int b3 = in.read();
    final int b4 = in.read();
    if ((b1 | b2 | b3 | b4) < 0) {
      if ((b1 & b2 & b3 & b4) < 0) {
        return END_OF_INPUT;
      }
      throw new EOFException();
    }
    return ((b1 << 24) | (b2 << 16) | (b3 << 8) | b4) & 0xFFFFFFFFL;
  }

  /**
   * Returns a block decompressor stream over the given input, whose buffer starts at the smaller of
   * the codec's buffer size and {@link #INITIAL_BUFFER_SIZE} and is replaced by one of the length
   * of the first longer chunk. A chunk may be as long as {@link ChunkLimits} allows for the buffer
   * size.
   * @param bufferSizeKey the configuration key of the codec's buffer size, for error messages
   */
  static CompressionInputStream create(InputStream in, Decompressor decompressor, int bufferSize,
    String bufferSizeKey) throws IOException {
    return new Stream(in, decompressor, bufferSize, bufferSizeKey);
  }

  /**
   * A block decompressor stream that reads a compressed chunk as {@link ChunkLimits} reads it: a
   * chunk no longer than a writer with the codec's buffer size produces into a buffer of its
   * length, allocated once and kept for the chunks that follow, and a longer one into a buffer that
   * grows with the bytes read. A chunk length that is negative, or more than the limit on a
   * compressed chunk, is rejected with an IOException before any of the chunk is read.
   * <p>
   * Blocks are read with the logic of Hadoop's {@link BlockDecompressorStream}: the same calls to
   * the decompressor, the same handling of a block of length zero and of input that ends, and the
   * same results. When the input ends where the next block would start, as it does after the last
   * block of data read to its end, a read returns -1 without an exception being constructed and
   * caught, which the stream of every RPC cell block meets once.
   */
  static final class Stream extends BlockDecompressorStream {

    private final int codecBufferSize;
    private final int maxChunkLength;
    private final String bufferSizeKey;
    /** The uncompressed length of the current block. */
    private int originalBlockSize;
    /** The data decompressed from the current block so far. */
    private int noUncompressedBytes;

    Stream(InputStream in, Decompressor decompressor, int bufferSize, String bufferSizeKey)
      throws IOException {
      super(in, decompressor, Math.min(bufferSize, INITIAL_BUFFER_SIZE));
      this.codecBufferSize = bufferSize;
      this.maxChunkLength = ChunkLimits.maxCompressedLength(bufferSize);
      this.bufferSizeKey = bufferSizeKey;
    }

    @Override
    protected int decompress(byte[] b, int off, int len) throws IOException {
      if (noUncompressedBytes == originalBlockSize) {
        // The start of a block: its uncompressed length, or the end of the data
        final long length;
        try {
          length = readLength(in);
        } catch (EOFException e) {
          return -1;
        }
        if (length == END_OF_INPUT) {
          return -1;
        }
        originalBlockSize = (int) length;
        noUncompressedBytes = 0;
        // A block of length zero ends the data, as for a compressed empty stream
        if (originalBlockSize == 0) {
          eof = true;
          return -1;
        }
      }
      int n;
      while ((n = decompressor.decompress(b, off, len)) == 0) {
        if (decompressor.finished() || decompressor.needsDictionary()) {
          if (noUncompressedBytes >= originalBlockSize) {
            eof = true;
            return -1;
          }
        }
        if (decompressor.needsInput()) {
          final int m;
          try {
            m = readChunk();
          } catch (EOFException e) {
            eof = true;
            return -1;
          }
          if (m < 0) {
            eof = true;
            return -1;
          }
          decompressor.setInput(buffer, 0, m);
        }
      }
      noUncompressedBytes += n;
      return n;
    }

    @Override
    protected int getCompressedData() throws IOException {
      final int len = readChunk();
      if (len < 0) {
        throw new EOFException();
      }
      return len;
    }

    /**
     * Reads the next compressed chunk into the buffer and returns its length, or -1 if the input
     * ends before the chunk's length.
     * @throws EOFException if the input ends within the chunk or its length
     * @throws IOException  if the chunk length is negative or more than the limit
     */
    private int readChunk() throws IOException {
      checkStream();
      final long length = readLength(in);
      if (length == END_OF_INPUT) {
        return -1;
      }
      final int len = (int) length;
      ChunkLimits.checkCompressedLength(len, maxChunkLength, bufferSizeKey);
      buffer = ChunkLimits.read(in, buffer, len, codecBufferSize);
      return len;
    }

    @Override
    public void resetState() throws IOException {
      originalBlockSize = 0;
      noUncompressedBytes = 0;
      super.resetState();
    }
  }
}
