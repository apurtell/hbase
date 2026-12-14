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

import java.io.IOException;
import java.io.OutputStream;
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.io.compress.BlockCompressorStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.CompressorStream;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Creates the compressor streams of the Java codecs.
 * <p>
 * The streams write Hadoop's block format, as {@link BlockCompressorStream} does: each block is the
 * uncompressed length followed by length-prefixed compressed chunks, and a block holds at most the
 * buffer size less {@link CompressionUtil#compressionOverhead(int)} bytes of input. For the
 * compressors of these codecs the stream sizes its output buffer to what the pending input can
 * compress to, rather than allocating and zeroing a buffer of the full size when the stream is
 * created. That matters where a stream is created for a few KB of data, such as an RPC cell block,
 * with a codec buffer of 256 KB. The bytes written are the same as {@link BlockCompressorStream}
 * writes for the same calls.
 */
@InterfaceAudience.Private
final class BlockCompressorStreams {

  /**
   * The smallest buffer size whose largest block holds at least one byte of input after
   * {@link CompressionUtil#compressionOverhead(int)}.
   */
  static final int MIN_BUFFER_SIZE = minBufferSize();

  private BlockCompressorStreams() {
  }

  private static int minBufferSize() {
    int size = 1;
    while (size - CompressionUtil.compressionOverhead(size) < 1) {
      size++;
    }
    return size;
  }

  /**
   * Checks that a block written with the given buffer size and
   * {@link CompressionUtil#compressionOverhead(int)} holds at least one byte of input.
   * @return the buffer size
   * @throws IllegalArgumentException if the buffer size is less than {@link #MIN_BUFFER_SIZE}
   */
  static int checkBufferSize(int bufferSize) {
    if (bufferSize < MIN_BUFFER_SIZE) {
      throw new IllegalArgumentException("Compression buffer size " + bufferSize
        + " leaves no room for input in a block; the smallest buffer size is " + MIN_BUFFER_SIZE);
    }
    return bufferSize;
  }

  /**
   * Returns the most input a block holds with the given buffer size and compression overhead.
   * @throws IllegalArgumentException if the buffer size is not positive, or the block holds no
   *                                  input or more than {@link Integer#MAX_VALUE} bytes
   */
  static int maxInputSize(int bufferSize, int compressionOverhead) {
    long maxInputSize = (long) bufferSize - compressionOverhead;
    if (bufferSize <= 0 || maxInputSize < 1) {
      throw new IllegalArgumentException("Compression buffer size " + bufferSize
        + " leaves no room for input in a block with a compression overhead of "
        + compressionOverhead + " bytes; the smallest buffer size is "
        + Math.max(1, (long) compressionOverhead + 1));
    }
    if (maxInputSize > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Compression buffer size " + bufferSize
        + " with a compression overhead of " + compressionOverhead + " bytes gives a block of "
        + maxInputSize + " bytes, more than " + Integer.MAX_VALUE);
    }
    return (int) maxInputSize;
  }

  /**
   * Returns a block compressor stream over the given output. For a compressor of these codecs the
   * stream allocates its output buffer as it needs it, any other compressor gets a
   * {@link BlockCompressorStream}.
   * @throws IllegalArgumentException if the buffer size is less than {@link #MIN_BUFFER_SIZE}
   */
  static CompressionOutputStream create(OutputStream out, Compressor compressor, int bufferSize) {
    checkBufferSize(bufferSize);
    int compressionOverhead = CompressionUtil.compressionOverhead(bufferSize);
    if (compressor instanceof HadoopCompressor) {
      return new SizedBlockCompressorStream(out, (HadoopCompressor<?>) compressor, bufferSize,
        compressionOverhead);
    }
    return new BlockCompressorStream(out, compressor, bufferSize, compressionOverhead);
  }

  /**
   * A block compressor stream whose output buffer is sized to the compressed length of the pending
   * input, up to the buffer size.
   * <p>
   * {@link BlockCompressorStream} hands the compressor a buffer of the full buffer size on every
   * call. {@link HadoopCompressor} writes a whole compressed chunk into the buffer it is handed
   * when the buffer can hold {@link HadoopCompressor#maxCompressedLengthOfPendingInput()} bytes,
   * and otherwise holds the chunk itself and returns it in pieces of the buffer's length. So this
   * stream hands it a buffer of at least that length, grown to the next power of two, or of the
   * full buffer size when that is smaller: in the first case both streams receive the whole chunk
   * from one call, in the second the buffers have the same length. Either way the same bytes reach
   * the output.
   */
  static final class SizedBlockCompressorStream extends CompressorStream {

    private static final byte[] EMPTY = new byte[0];

    private final HadoopCompressor<?> hadoopCompressor;
    private final int bufferSize;
    /** The most input a block holds, as {@link BlockCompressorStream} computes it. */
    private final int maxInputSize;

    /**
     * @throws IllegalArgumentException if the buffer size is not positive, or a block holds no
     *                                  input or more than {@link Integer#MAX_VALUE} bytes
     */
    SizedBlockCompressorStream(OutputStream out, HadoopCompressor<?> compressor, int bufferSize,
      int compressionOverhead) {
      super(out);
      if (out == null || compressor == null) {
        throw new NullPointerException();
      }
      this.maxInputSize = maxInputSize(bufferSize, compressionOverhead);
      this.compressor = compressor;
      this.hadoopCompressor = compressor;
      this.bufferSize = bufferSize;
      this.buffer = EMPTY;
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      if (compressor.finished()) {
        throw new IOException("write beyond end of stream");
      }
      if (b == null) {
        throw new NullPointerException();
      } else if ((off < 0) || (off > b.length) || (len < 0) || ((off + len) > b.length)) {
        throw new IndexOutOfBoundsException();
      } else if (len == 0) {
        return;
      }

      long pending = compressor.getBytesRead();
      if (len + pending > maxInputSize && pending > 0) {
        // This write would make the block too large: end the block first
        finish();
        compressor.reset();
      }

      if (len > maxInputSize) {
        // Too large for one block: the earlier input has been written, so write this input as a
        // block of chunks of at most maxInputSize bytes
        rawWriteInt(len);
        do {
          int chunk = Math.min(len, maxInputSize);
          compressor.setInput(b, off, chunk);
          compressor.finish();
          while (!compressor.finished()) {
            compress();
          }
          compressor.reset();
          off += chunk;
          len -= chunk;
        } while (len > 0);
        return;
      }

      compressor.setInput(b, off, len);
      if (!compressor.needsInput()) {
        rawWriteInt((int) compressor.getBytesRead());
        do {
          compress();
        } while (!compressor.needsInput());
      }
    }

    @Override
    public void finish() throws IOException {
      if (!compressor.finished()) {
        rawWriteInt((int) compressor.getBytesRead());
        compressor.finish();
        while (!compressor.finished()) {
          compress();
        }
      }
    }

    @Override
    protected void compress() throws IOException {
      int needed = Math.min(bufferSize, hadoopCompressor.maxCompressedLengthOfPendingInput());
      if (buffer.length < needed) {
        // The next power of two, so a stream over growing blocks allocates a few times at most,
        // but never more than the buffer size
        buffer = new byte[Math.min(bufferSize, CompressionUtil.roundInt2(needed))];
      }
      int len = compressor.compress(buffer, 0, buffer.length);
      if (len > 0) {
        rawWriteInt(len);
        out.write(buffer, 0, len);
      }
    }

    /** The length of the output buffer, for tests. */
    int bufferLength() {
      return buffer.length;
    }

    private void rawWriteInt(int v) throws IOException {
      out.write((v >>> 24) & 0xFF);
      out.write((v >>> 16) & 0xFF);
      out.write((v >>> 8) & 0xFF);
      out.write(v & 0xFF);
    }
  }
}
