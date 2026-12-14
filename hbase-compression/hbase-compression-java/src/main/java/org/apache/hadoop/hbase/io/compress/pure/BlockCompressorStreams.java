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
 * Creates the compressor streams of the Java Snappy, LZ4, LZO and Brotli codecs.
 * <p>
 * The streams write Hadoop's block format: each block is the uncompressed length followed by
 * length-prefixed compressed chunks, and a block holds at most the buffer size less
 * {@link CompressionUtil#compressionOverhead(int)} bytes of input. For the compressors of these
 * codecs the stream's output buffer starts with room for no data and grows as the pending input
 * needs it, up to the buffer size, so a stream that writes a few KB of data, such as an RPC cell
 * block, holds a buffer of about that size whatever the codec's buffer size.
 * <p>
 * The stream writes each length in one write to the output, together with the chunk that follows it
 * or alone, rather than a byte at a time. That matters where the output is a synchronized stream
 * written after every small write, as in WAL value compression.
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
   * Returns a block compressor stream over the given output. For a compressor of these codecs, a
   * {@link PendingInputCompressor}, the stream allocates its output buffer as it needs it; any
   * other compressor gets a {@link BlockCompressorStream}.
   * @throws IllegalArgumentException if the buffer size is less than {@link #MIN_BUFFER_SIZE}
   */
  static CompressionOutputStream create(OutputStream out, Compressor compressor, int bufferSize) {
    checkBufferSize(bufferSize);
    int compressionOverhead = CompressionUtil.compressionOverhead(bufferSize);
    if (compressor instanceof PendingInputCompressor) {
      return new SizedBlockCompressorStream(out, compressor, bufferSize, compressionOverhead);
    }
    return new BlockCompressorStream(out, compressor, bufferSize, compressionOverhead);
  }

  /**
   * A block compressor stream whose output buffer is sized to the compressed length of the pending
   * input, up to the buffer size.
   * <p>
   * Before each call to the compressor the stream makes sure its buffer holds the smaller of the
   * buffer size and {@link PendingInputCompressor#maxCompressedLengthOfPendingInput()}, growing it
   * when it does not to the next power of two above that length, but never past the buffer size.
   * The buffer only grows, and holds no data between calls.
   * <p>
   * When the buffer holds the compressed length of the pending input, the compressor writes the
   * whole compressed chunk into it in one call. When that length is more than the buffer size, the
   * buffer is exactly the buffer size, and the compressor holds the chunk itself and returns it in
   * pieces of the buffer size, each written as a chunk of its own. The compressors' output does not
   * depend on room beyond the compressed length, so the bytes written depend only on the calls
   * made, the buffer size and the compression overhead, and not on the buffer's length at the time.
   * <p>
   * The buffer has four more bytes in front of the part handed to the compressor, where the stream
   * puts each length before writing it; the lengths above count only the part handed to the
   * compressor.
   */
  static final class SizedBlockCompressorStream extends CompressorStream {

    /** The size of a length in the block format: a big-endian int. */
    private static final int LENGTH_SIZE = 4;

    private final PendingInputCompressor pendingInputCompressor;
    private final int bufferSize;
    /** The most input a block holds: the buffer size less the compression overhead. */
    private final int maxInputSize;
    /** The largest piece of one write that is written as one call, see {@link #write}. */
    private final int maxWrite;

    /**
     * @throws IllegalArgumentException if the buffer size is not positive, or a block holds no
     *                                  input or more than {@link Integer#MAX_VALUE} bytes
     */
    SizedBlockCompressorStream(OutputStream out, Compressor compressor, int bufferSize,
      int compressionOverhead) {
      this(out, compressor, bufferSize, compressionOverhead, Integer.MAX_VALUE);
    }

    /**
     * With a largest write: a longer write is written as consecutive writes of at most
     * {@code maxWrite} bytes, the last one shorter, as {@link ZstdBlockCompressorStream} hands them
     * to {@link BlockCompressorStream}.
     * @throws IllegalArgumentException as the other constructor does, or if the largest write is
     *                                  not positive
     */
    SizedBlockCompressorStream(OutputStream out, Compressor compressor, int bufferSize,
      int compressionOverhead, int maxWrite) {
      super(out);
      if (out == null || compressor == null) {
        throw new NullPointerException();
      }
      this.maxInputSize = maxInputSize(bufferSize, compressionOverhead);
      if (maxWrite <= 0) {
        throw new IllegalArgumentException("Illegal largest write " + maxWrite);
      }
      this.maxWrite = maxWrite;
      this.compressor = compressor;
      this.pendingInputCompressor = (PendingInputCompressor) compressor;
      this.bufferSize = bufferSize;
      // The output buffer starts with room for a length: the length of the chunk the compressor
      // writes after it, so that both go to the output in one write, or a block's uncompressed
      // length, written alone. It grows when there is pending input.
      this.buffer = new byte[LENGTH_SIZE];
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      if (compressor.finished()) {
        throw new IOException("write beyond end of stream");
      }
      if (b == null) {
        throw new NullPointerException();
      } else if ((off < 0) || (off > b.length) || (len < 0) || (len > b.length - off)) {
        throw new IndexOutOfBoundsException();
      } else if (len == 0) {
        return;
      }
      while (len > maxWrite) {
        writePiece(b, off, maxWrite);
        off += maxWrite;
        len -= maxWrite;
      }
      writePiece(b, off, len);
    }

    /** Writes {@code len > 0} bytes as {@link BlockCompressorStream} writes one write. */
    private void writePiece(byte[] b, int off, int len) throws IOException {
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
      int needed = Math.min(bufferSize, pendingInputCompressor.maxCompressedLengthOfPendingInput());
      if (buffer.length - LENGTH_SIZE < needed) {
        // The next power of two, so a stream over growing blocks allocates a few times at most,
        // but never more than the buffer size, after the room for the length
        buffer = new byte[LENGTH_SIZE + Math.min(bufferSize, CompressionUtil.roundInt2(needed))];
      }
      int len = compressor.compress(buffer, LENGTH_SIZE, buffer.length - LENGTH_SIZE);
      if (len > 0) {
        putInt(buffer, len);
        out.write(buffer, 0, LENGTH_SIZE + len);
      }
    }

    /** The length of the output buffer handed to the compressor, for tests. */
    int bufferLength() {
      return buffer.length - LENGTH_SIZE;
    }

    private void rawWriteInt(int v) throws IOException {
      putInt(buffer, v);
      out.write(buffer, 0, LENGTH_SIZE);
    }

    /** Writes {@code v} big-endian into the first four bytes of {@code b}. */
    private static void putInt(byte[] b, int v) {
      b[0] = (byte) (v >>> 24);
      b[1] = (byte) (v >>> 16);
      b[2] = (byte) (v >>> 8);
      b[3] = (byte) v;
    }
  }
}
