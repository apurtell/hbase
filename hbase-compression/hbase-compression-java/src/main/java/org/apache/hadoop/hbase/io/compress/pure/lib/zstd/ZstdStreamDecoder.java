/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Derived from ZstdInputStream of aircompressor (https://github.com/airlift/aircompressor).
 */
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import static java.lang.Math.max;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Decodes a plain Zstandard stream, a sequence of Zstandard frames and skippable frames, read from
 * an input stream, into the caller's buffers, as {@link ZstdInputStream} does, with working memory
 * that can be kept from one stream to the next.
 * <p>
 * Decoding follows the reference decoder's streaming behaviour: frames follow each other with
 * nothing between them, skippable frames are skipped, and the data may end only at the end of a
 * frame. A read returns -1 when the input ends at the end of a frame; input that ends with one to
 * three bytes after the last frame, too few for another frame, is an error, as are four or more
 * bytes that do not start a frame. The input stream may report its end more than once and then
 * supply more data, as a stream over one segment of a larger input does: decoding continues where
 * it stopped.
 * <p>
 * Input is read in pieces of up to the size of an internal buffer, so this may read past the end of
 * the Zstandard data, as Hadoop's decompressor streams do.
 * <p>
 * Not thread safe.
 */
@InterfaceAudience.Private
public final class ZstdStreamDecoder {

  private static final int MIN_BUFFER_SIZE = 4096;

  /**
   * The most consecutive reads of the input stream that may return no data. A read for a nonzero
   * length returns at least one byte or reports the end of the stream, by the contract of
   * InputStream; a stream that keeps returning no data makes no progress, and decoding fails rather
   * than read forever.
   */
  public static final int MAX_EMPTY_READS = 16;

  private final ZstdIncrementalFrameDecompressor decompressor =
    new ZstdIncrementalFrameDecompressor();
  private final int maxRetainedBuffer;

  private byte[] inputBuffer = new byte[0];
  private int inputBufferOffset;
  private int inputBufferLimit;

  /**
   * @param maxRetainedBuffer the largest window buffer and input buffer kept by {@link #reset()};
   *                          larger ones, grown for large frames, are released
   */
  public ZstdStreamDecoder(int maxRetainedBuffer) {
    this.maxRetainedBuffer = maxRetainedBuffer;
  }

  /**
   * Prepares to decode a new stream. Input buffered from the previous stream, if any, is discarded.
   */
  public void reset() {
    decompressor.resetStream(maxRetainedBuffer);
    inputBufferOffset = 0;
    inputBufferLimit = 0;
    if (inputBuffer.length > maxRetainedBuffer) {
      inputBuffer = new byte[0];
    }
  }

  /**
   * Gives the decoder input to use before reading from the stream, as if it had been read from it.
   * Called at the start of a stream, after {@link #reset()}, with bytes the caller has already
   * read, such as the bytes it looked at to detect the format.
   */
  public void prepend(byte[] b, int off, int len) {
    checkRange(b, off, len);
    if (inputBufferLimit - inputBufferOffset + len > inputBuffer.length) {
      inputBuffer = Arrays.copyOf(inputBuffer,
        max(MIN_BUFFER_SIZE, inputBufferLimit - inputBufferOffset + len));
    }
    System.arraycopy(inputBuffer, inputBufferOffset, inputBuffer, len,
      inputBufferLimit - inputBufferOffset);
    System.arraycopy(b, off, inputBuffer, 0, len);
    inputBufferLimit = inputBufferLimit - inputBufferOffset + len;
    inputBufferOffset = 0;
  }

  /**
   * Decodes up to {@code len} bytes into the buffer. Returns the number of bytes decoded, at least
   * one if {@code len} is not zero, or -1 if the input ends at the end of a frame.
   * @throws EOFException if the input ends inside a frame
   * @throws IOException  if the input is not a valid Zstandard stream, or reading fails
   */
  public int read(InputStream in, byte[] b, int off, int len) throws IOException {
    checkRange(b, off, len);
    if (len == 0) {
      return 0;
    }
    final int limit = off + len;
    int used = 0;
    while (used < len) {
      if (!fillInputBufferIfNecessary(in, decompressor.getInputRequired())) {
        if (used > 0) {
          // Return what was decoded; the next read reports the truncation, unless more input
          // arrives
          return used;
        }
        if (decompressor.isAtStoppingPoint()) {
          int left = inputBufferLimit - inputBufferOffset;
          if (left == 0) {
            return -1;
          }
          throw new EOFException("Zstandard stream ends with " + left
            + " bytes after its last frame, too few for a frame");
        }
        throw new EOFException("Zstandard stream ends inside a frame");
      }
      try {
        decompressor.partialDecompress(inputBuffer, inputBufferOffset, inputBufferLimit, b,
          off + used, limit);
      } catch (RuntimeException e) {
        // The decoder reports malformed input with unchecked exceptions
        throw new IOException("Malformed Zstandard stream", e);
      }
      inputBufferOffset += decompressor.getInputConsumed();
      used += decompressor.getOutputBufferUsed();
    }
    return used;
  }

  /** Fails unless {@code [off, off + len)} lies within the array. */
  private static void checkRange(byte[] b, int off, int len) {
    if ((off | len | (off + len) | (b.length - (off + len))) < 0) {
      throw new IndexOutOfBoundsException(
        "Range [" + off + ", " + off + " + " + len + ") out of bounds for length " + b.length);
    }
  }

  /** The bytes held by the window and input buffers, which tests use to check memory use. */
  public long bufferCapacity() {
    return (long) decompressor.windowBufferCapacity() + inputBuffer.length;
  }

  /** The decoder's window buffer size, which tests use to check its bound. */
  int windowBufferCapacity() {
    return decompressor.windowBufferCapacity();
  }

  /** The bytes of window data the decoder has copied, which tests count. */
  long windowBytesMoved() {
    return decompressor.windowBytesMoved();
  }

  /** An estimate of the bytes that can be read without reading more input, as InputStream does. */
  public int available() {
    return decompressor.getRequestedOutputSize();
  }

  private boolean fillInputBufferIfNecessary(InputStream in, int requiredSize) throws IOException {
    if (inputBufferLimit - inputBufferOffset >= requiredSize) {
      return true;
    }
    // compact buffered data to the front of the buffer
    if (inputBufferOffset > 0) {
      int copySize = inputBufferLimit - inputBufferOffset;
      System.arraycopy(inputBuffer, inputBufferOffset, inputBuffer, 0, copySize);
      inputBufferOffset = 0;
      inputBufferLimit = copySize;
    }
    if (inputBuffer.length < requiredSize) {
      inputBuffer = Arrays.copyOf(inputBuffer, max(requiredSize, MIN_BUFFER_SIZE));
    }
    int emptyReads = 0;
    while (inputBufferLimit < inputBuffer.length) {
      int n = in.read(inputBuffer, inputBufferLimit, inputBuffer.length - inputBufferLimit);
      if (n < 0) {
        break;
      }
      if (n == 0) {
        checkEmptyReads(++emptyReads);
        continue;
      }
      emptyReads = 0;
      inputBufferLimit += n;
      if (inputBufferLimit - inputBufferOffset >= requiredSize) {
        break;
      }
    }
    return inputBufferLimit - inputBufferOffset >= requiredSize;
  }

  /**
   * Fails when the given number of consecutive reads of an input stream returned no data reaches
   * {@link #MAX_EMPTY_READS}.
   */
  public static void checkEmptyReads(int emptyReads) throws IOException {
    if (emptyReads >= MAX_EMPTY_READS) {
      throw new IOException("The input stream returned no data in " + emptyReads
        + " consecutive reads, neither data nor its end");
    }
  }
}
