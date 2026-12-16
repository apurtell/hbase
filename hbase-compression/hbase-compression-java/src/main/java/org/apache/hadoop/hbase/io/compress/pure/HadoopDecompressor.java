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
import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Hadoop decompressor glue for aircompressor decompressors.
 */
@InterfaceAudience.Private
public class HadoopDecompressor<T extends Decompressor>
  implements org.apache.hadoop.io.compress.Decompressor {

  protected T decompressor;
  protected ByteBuffer inBuf, outBuf;
  protected int inLen;
  protected boolean finished;
  /** The configured buffer size, to which buffers grown for a large chunk return on reset. */
  private final int bufferSize;
  /** The configuration key of the buffer size, for error messages. */
  private final String bufferSizeKey;
  /** The most bytes one chunk may decompress to, see {@link ChunkLimits}. */
  private final int maxChunkLength;

  HadoopDecompressor(T decompressor, int bufferSize, String bufferSizeKey) {
    this.decompressor = decompressor;
    this.bufferSize = bufferSize;
    this.bufferSizeKey = bufferSizeKey;
    this.maxChunkLength = ChunkLimits.maxDecompressedLength(bufferSize);
    this.inBuf = ByteBuffer.allocate(bufferSize);
    this.outBuf = ByteBuffer.allocate(bufferSize);
    this.outBuf.position(bufferSize);
  }

  @Override
  public int decompress(byte[] b, int off, int len) throws IOException {
    if (outBuf.hasRemaining()) {
      int remaining = outBuf.remaining(), n = Math.min(remaining, len);
      outBuf.get(b, off, n);
      return n;
    }
    if (inBuf.position() > 0) {
      inBuf.flip();
      int remaining = inBuf.remaining();
      inLen -= remaining;
      decompressInput();
      inBuf.rewind();
      inBuf.limit(inBuf.capacity());
      final int written = outBuf.position();
      outBuf.flip();
      int n = Math.min(written, len);
      outBuf.get(b, off, n);
      return n;
    }
    finished = true;
    return 0;
  }

  /**
   * Decompresses the accumulated input, one compressed chunk, into the output buffer.
   * <p>
   * A chunk can decompress to more than the configured buffer size when it was written by a codec
   * configured with a larger buffer, for example by another implementation of the same format with
   * a larger default. If the chunk does not fit, the decompressed length is computed from the
   * chunk's format, the output buffer grows to hold it, and the chunk is decompressed again (see
   * {@link #decompressLarge(int)}). The larger buffer is kept for later chunks of the same stream
   * and returns to the configured size on {@link #reset()}, so the memory a pooled decompressor
   * holds stays in proportion to the input it is given. Malformed input fails with an IOException.
   * <p>
   * The output buffer never grows beyond the limit of {@link ChunkLimits}. A chunk whose format
   * records a decompressed length above the limit fails before anything is allocated for it, and
   * any other chunk that decompresses to more than the limit fails when its output reaches the
   * limit.
   */
  private void decompressInput() throws IOException {
    outBuf.clear();
    try {
      decompressor.decompress(inBuf, outBuf);
      return;
    } catch (RuntimeException e) {
      // The decompressors report malformed input, and output that does not fit, with unchecked
      // exceptions. Find out whether the chunk needs a larger output buffer.
      int length = getDecompressedLength(inBuf);
      if (length <= outBuf.capacity()) {
        throw new IOException("Malformed compressed input", e);
      }
      if (length > maxChunkLength && isDecompressedLengthRecorded(inBuf)) {
        throw new IOException("Compressed chunk decompresses to " + length + " bytes, more than "
          + ChunkLimits.describe(maxChunkLength, bufferSizeKey), e);
      }
      decompressLarge(length);
    }
  }

  /**
   * Decompresses the accumulated input, a chunk that decompresses to at most {@code length} bytes,
   * more than the output buffer holds, into a larger output buffer. Leaves the output buffer's
   * position at the end of the output. The length is exact for formats that record it, and for
   * others a bound computed from the input's size. The buffer holds the length or the limit on a
   * chunk, whichever is less.
   */
  void decompressLarge(int length) throws IOException {
    int size = Math.min(length, maxChunkLength);
    outBuf = ByteBuffer.allocate(
      size < (1 << 30) ? Math.min(CompressionUtil.roundInt2(size), maxChunkLength) : size);
    try {
      decompressor.decompress(inBuf, outBuf);
    } catch (RuntimeException e) {
      if (length > maxChunkLength) {
        throw chunkTooLarge(e);
      }
      throw new IOException("Malformed compressed input", e);
    }
  }

  /** The most bytes one chunk may decompress to. */
  int maxChunkLength() {
    return maxChunkLength;
  }

  /**
   * The failure of a chunk whose decompressed length is not known and whose output did not fit the
   * limit.
   */
  IOException chunkTooLarge(Throwable cause) {
    return new IOException("Malformed compressed input, or a chunk that decompresses to more than "
      + ChunkLimits.describe(maxChunkLength, bufferSizeKey), cause);
  }

  /**
   * Whether {@link #getDecompressedLength(ByteBuffer)} of the given chunk is the length the chunk
   * records, to which it must decompress exactly, rather than a bound.
   */
  boolean isDecompressedLengthRecorded(ByteBuffer input) throws IOException {
    return false;
  }

  /** The capacity of the output buffer, which tests use to check memory use. */
  int outputBufferCapacity() {
    return outBuf.capacity();
  }

  /**
   * Returns the number of bytes the compressed chunk between the position and limit of the given
   * buffer decompresses to, or -1 if the format does not allow it to be computed. Must not change
   * the buffer. Throws an IOException if the chunk is malformed.
   */
  int getDecompressedLength(ByteBuffer input) throws IOException {
    return -1;
  }

  @Override
  public void end() {
  }

  @Override
  public boolean finished() {
    return finished;
  }

  @Override
  public int getRemaining() {
    return inLen;
  }

  @Override
  public boolean needsDictionary() {
    return false;
  }

  /**
   * Prepares for a new stream. Buffers that grew for large input return to the configured size.
   */
  @Override
  public void reset() {
    if (inBuf.capacity() != bufferSize) {
      inBuf = ByteBuffer.allocate(bufferSize);
    }
    if (outBuf.capacity() != bufferSize) {
      outBuf = ByteBuffer.allocate(bufferSize);
    }
    inBuf.rewind();
    inBuf.limit(inBuf.capacity());
    inLen = 0;
    outBuf.rewind();
    outBuf.limit(0);
    finished = false;
  }

  @Override
  public boolean needsInput() {
    return inBuf.position() == 0;
  }

  @Override
  public void setDictionary(byte[] b, int off, int len) {
    throw new UnsupportedOperationException("setDictionary is not supported");
  }

  @Override
  public void setInput(byte[] b, int off, int len) {
    if (inBuf.remaining() < len) {
      // Get a new buffer that can accomodate the accumulated input plus the additional
      // input that would cause a buffer overflow without reallocation.
      // This condition should be fortunately rare, because it is expensive.
      int needed = ChunkLimits.grownInputCapacity((long) inBuf.capacity() + len,
        (long) inBuf.position() + len);
      ByteBuffer newBuf = ByteBuffer.allocate(needed);
      inBuf.flip();
      newBuf.put(inBuf);
      inBuf = newBuf;
    }
    inBuf.put(b, off, len);
    inLen += len;
    finished = false;
  }

}
