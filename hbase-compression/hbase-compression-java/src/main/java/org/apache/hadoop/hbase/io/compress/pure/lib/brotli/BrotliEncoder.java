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
package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.nio.ByteBuffer;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Compresses data held in memory into complete Brotli (RFC 7932) streams, one stream per call.
 * <p>
 * The quality and window size are fixed when the encoder is created. The output is the stream the
 * reference encoder, as of its version 1.2.0, writes for the same input, quality and window when
 * given all of the input at once. The encoder keeps its working memory from one stream to the next;
 * it is not thread safe.
 */
@InterfaceAudience.Private
public final class BrotliEncoder {

  /** Lowest supported quality. */
  public static final int MIN_QUALITY = 5;
  /** Highest supported quality. */
  public static final int MAX_QUALITY = 6;
  /** Smallest window size, in bits. */
  public static final int MIN_WINDOW_BITS = Encode.MIN_WINDOW_BITS;
  /** Largest window size, in bits. */
  public static final int MAX_WINDOW_BITS = Encode.MAX_WINDOW_BITS;
  /** Largest input of one stream, in bytes. */
  public static final int MAX_INPUT_LENGTH = Encode.MAX_INPUT_LENGTH;

  private final Encode encode;
  private byte[] heapIn = new byte[0];

  /**
   * Creates an encoder.
   * @param quality    the quality, from {@link #MIN_QUALITY} to {@link #MAX_QUALITY}
   * @param windowBits the base two logarithm of the window size, from {@link #MIN_WINDOW_BITS} to
   *                   {@link #MAX_WINDOW_BITS}
   */
  public BrotliEncoder(int quality, int windowBits) {
    if (quality < MIN_QUALITY || quality > MAX_QUALITY) {
      throw new IllegalArgumentException("Unsupported Brotli quality " + quality
        + "; supported qualities are " + MIN_QUALITY + " to " + MAX_QUALITY);
    }
    if (windowBits < MIN_WINDOW_BITS || windowBits > MAX_WINDOW_BITS) {
      throw new IllegalArgumentException("Unsupported Brotli window size " + windowBits
        + "; supported sizes are " + MIN_WINDOW_BITS + " to " + MAX_WINDOW_BITS + " bits");
    }
    this.encode = new Encode(quality, windowBits);
  }

  public int quality() {
    return encode.quality;
  }

  public int windowBits() {
    return encode.lgwin;
  }

  /**
   * Returns the largest stream this encoder writes for an input of the given length.
   */
  public static int maxCompressedLength(int inputLength) {
    if (inputLength < 0 || inputLength > MAX_INPUT_LENGTH) {
      throw new IllegalArgumentException("Illegal input length " + inputLength);
    }
    if (inputLength == 0) {
      return 2;
    }
    // Window bits, then up to 4 bytes of meta-block overhead per 16 KiB, then the last block.
    int numLargeBlocks = inputLength >>> 14;
    return inputLength + 2 + 4 * numLargeBlocks + 3 + 1;
  }

  /**
   * Compresses {@code in[inOff, inOff + inLen)} into one stream written to
   * {@code out[outOff, outOff + maxOut)}.
   * @return the length of the stream
   * @throws IllegalArgumentException if the stream does not fit in {@code maxOut} bytes, or the
   *                                  input is longer than {@link #MAX_INPUT_LENGTH}
   */
  public int compress(byte[] in, int inOff, int inLen, byte[] out, int outOff, int maxOut) {
    checkRange(in, inOff, inLen, "input");
    checkRange(out, outOff, maxOut, "output");
    if (inLen > MAX_INPUT_LENGTH) {
      throw new IllegalArgumentException(
        "Input of " + inLen + " bytes is longer than " + MAX_INPUT_LENGTH);
    }
    encode.compress(in, inOff, inLen);
    int n = encode.outputLength();
    if (n > maxOut) {
      throw new IllegalArgumentException(
        "Output buffer too small: " + n + " bytes needed, " + maxOut + " available");
    }
    System.arraycopy(encode.output(), 0, out, outOff, n);
    return n;
  }

  /**
   * Compresses the remaining bytes of {@code in} into one stream written to the remaining space of
   * {@code out}. On return the input is consumed and the output position is after the stream.
   * @throws IllegalArgumentException if the stream does not fit in the remaining space of
   *                                  {@code out}; then neither buffer is changed
   */
  public void compress(ByteBuffer in, ByteBuffer out) {
    int inLen = in.remaining();
    if (inLen > MAX_INPUT_LENGTH) {
      throw new IllegalArgumentException(
        "Input of " + inLen + " bytes is longer than " + MAX_INPUT_LENGTH);
    }
    if (out.isReadOnly()) {
      throw new IllegalArgumentException("Read-only output buffer");
    }
    if (in.hasArray()) {
      encode.compress(in.array(), in.arrayOffset() + in.position(), inLen);
    } else {
      if (heapIn.length < inLen) {
        heapIn = new byte[inLen];
      }
      in.duplicate().get(heapIn, 0, inLen);
      encode.compress(heapIn, 0, inLen);
    }
    int n = encode.outputLength();
    if (n > out.remaining()) {
      throw new IllegalArgumentException(
        "Output buffer too small: " + n + " bytes needed, " + out.remaining() + " available");
    }
    out.put(encode.output(), 0, n);
    in.position(in.limit());
  }

  private static void checkRange(byte[] array, int off, int len, String what) {
    if (array == null) {
      throw new NullPointerException(what);
    }
    if (off < 0 || len < 0 || off > array.length - len) {
      throw new IndexOutOfBoundsException(
        what + " range [" + off + ", " + off + " + " + len + ") of array of " + array.length);
    }
  }
}
