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

import java.io.IOException;
import java.nio.ByteBuffer;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Decodes complete Brotli streams (RFC 7932) held in memory.
 * <p>
 * A stream is decoded either at once, into an output range whose length bounds the decompressed
 * size ({@link #decompress(byte[], int, int, byte[], int, int)} and
 * {@link #decompress(ByteBuffer, ByteBuffer)}), or in steps, into output ranges the caller gives
 * one after another ({@link #reset(byte[], int, int)} and {@link #read(byte[], int, int)}). The
 * input must hold exactly one stream: input that ends before the stream does, and bytes after its
 * end, are malformed.
 * <p>
 * Malformed input ends in an {@link IOException}. The memory used is bounded by the format and, for
 * the decoding at once, by the output length: the length each meta-block declares is added up and
 * checked against the output length before the window is sized for it, so the window is never
 * larger than twice the output length, or 16 KiB. Streams that use the large window extension are
 * refused.
 * <p>
 * A decoder keeps its working memory, its tables and its window, from one stream to the next, so
 * that decoding many similar streams, such as the blocks of an HFile, allocates little after the
 * first. Each stream is decoded exactly as by a new decoder. A window larger than 1 MiB, and
 * Huffman tables larger than streams of that size need, are released when the next stream starts. A
 * decoder is not safe for use by more than one thread at a time.
 */
@InterfaceAudience.Private
public final class BrotliDecoder {

  private static final byte[] EMPTY = new byte[0];
  /** The input scratch array is released after a call if it is larger than this. */
  private static final int MAX_KEPT_INPUT_SCRATCH = 1 << 20;
  /** The most the output scratch array takes, and the largest chunk decoded through it. */
  private static final int OUTPUT_SCRATCH = 1 << 16;

  /** The decoder's state, kept from one stream to the next; package-private for tests. */
  final State state = new State();
  /** Whether a stream was set with {@link #reset(byte[], int, int)} and has output left. */
  private boolean active;
  /** Scratch arrays for buffers without an accessible array; package-private for tests. */
  byte[] inputScratch = EMPTY;
  byte[] outputScratch = EMPTY;

  /**
   * Decodes the complete stream {@code in[inOff, inOff + inLen)} into
   * {@code out[outOff, outOff + maxOut)}. Bytes of the output range after the decompressed bytes
   * are not written; bytes inside it may be written even if the stream turns out to be malformed.
   * @return the decompressed length
   * @throws IOException if the stream is malformed, does not fill exactly the input range, or would
   *                     decompress to more than {@code maxOut} bytes
   */
  public int decompress(byte[] in, int inOff, int inLen, byte[] out, int outOff, int maxOut)
    throws IOException {
    checkRange(in, inOff, inLen, "input");
    checkRange(out, outOff, maxOut, "output");
    active = false;
    final State s = newState();
    try {
      Decode.initState(s, in, inOff, inLen, maxOut);
      final int result = Decode.decompressInto(s, out, outOff, maxOut);
      if (result != BrotliError.BROTLI_OK_DONE) {
        throw new IOException(
          "Brotli stream decompresses to more than the " + maxOut + " bytes of output space");
      }
      return s.outputUsed;
    } catch (RuntimeException e) {
      // The decoder's errors, and any other unchecked exception, such as an index out of bounds,
      // mean malformed input
      throw malformed(e);
    } finally {
      Decode.detach(s);
    }
  }

  /**
   * Decodes the complete stream between the position and the limit of {@code in} into {@code out},
   * from its position up to its limit. On success the position of {@code in} is advanced to its
   * limit and the position of {@code out} past the decompressed bytes; on failure neither changes,
   * though bytes of {@code out} between its position and its limit may have been written.
   * <p>
   * An input without an accessible array is copied into a scratch array, which is kept for the next
   * call unless it is larger than 1 MiB. An output without an accessible array is written through a
   * scratch array of at most 64 KiB: the stream is decoded in chunks of that size, with the same
   * bound on the decompressed size, checked against the lengths the stream declares, as when
   * decoding into an array.
   * @return the decompressed length
   * @throws IOException as {@link #decompress(byte[], int, int, byte[], int, int)}
   */
  public int decompress(ByteBuffer in, ByteBuffer out) throws IOException {
    final int inLen = in.remaining();
    final int maxOut = out.remaining();
    final byte[] input;
    final int inOff;
    if (in.hasArray()) {
      input = in.array();
      inOff = in.arrayOffset() + in.position();
    } else {
      if (inputScratch.length < inLen) {
        inputScratch = new byte[inLen];
      }
      in.duplicate().get(inputScratch, 0, inLen);
      input = inputScratch;
      inOff = 0;
    }
    final int n;
    try {
      if (out.hasArray()) {
        n =
          decompress(input, inOff, inLen, out.array(), out.arrayOffset() + out.position(), maxOut);
      } else {
        n = decompressInChunks(input, inOff, inLen, out.duplicate(), maxOut);
      }
    } finally {
      if (inputScratch.length > MAX_KEPT_INPUT_SCRATCH) {
        inputScratch = EMPTY;
      }
    }
    in.position(in.limit());
    out.position(out.position() + n);
    return n;
  }

  /**
   * Decodes the complete stream {@code in[inOff, inOff + inLen)} into {@code out}, which has
   * {@code maxOut} bytes remaining, in chunks: each is decoded into the output scratch array and
   * then copied into {@code out}. The stream may decompress to at most {@code maxOut} bytes, as for
   * {@link #decompress(byte[], int, int, byte[], int, int)}.
   */
  private int decompressInChunks(byte[] in, int inOff, int inLen, ByteBuffer out, int maxOut)
    throws IOException {
    checkRange(in, inOff, inLen, "input");
    final int scratchLength = Math.min(maxOut, OUTPUT_SCRATCH);
    if (outputScratch.length < scratchLength) {
      outputScratch = new byte[scratchLength];
    }
    active = false;
    final State s = newState();
    try {
      try {
        Decode.initState(s, in, inOff, inLen, maxOut);
      } catch (RuntimeException e) {
        throw malformed(e);
      }
      int total = 0;
      while (true) {
        final int result;
        try {
          result = Decode.decompressInto(s, outputScratch, 0,
            Math.min(outputScratch.length, maxOut - total));
        } catch (RuntimeException e) {
          throw malformed(e);
        }
        out.put(outputScratch, 0, s.outputUsed);
        total += s.outputUsed;
        if (result == BrotliError.BROTLI_OK_DONE) {
          return total;
        }
        if (total == maxOut) {
          throw new IOException(
            "Brotli stream decompresses to more than the " + maxOut + " bytes of output space");
        }
      }
    } finally {
      Decode.detach(s);
    }
  }

  /**
   * Starts decoding the complete stream {@code in[off, off + len)} in steps. The decoder reads the
   * input until the stream ends, so the caller must not change it before then. There is no bound on
   * the decompressed size other than the caller's calls to {@link #read(byte[], int, int)}.
   * @throws IOException if the input is malformed at its start
   */
  public void reset(byte[] in, int off, int len) throws IOException {
    checkRange(in, off, len, "input");
    active = false;
    final State s = newState();
    try {
      Decode.initState(s, in, off, len, Long.MAX_VALUE);
    } catch (RuntimeException e) {
      Decode.detach(s);
      throw malformed(e);
    }
    active = true;
  }

  /**
   * Decodes the stream set with {@link #reset(byte[], int, int)} into {@code out[off, off + len)}.
   * @return the number of bytes written, which is less than {@code len} only if the stream has
   *         ended, or -1 if the stream has ended and all of its output was returned before
   * @throws IOException if the stream is malformed or does not fill exactly its input range; the
   *                     decoder has then finished with the stream
   */
  public int read(byte[] out, int off, int len) throws IOException {
    checkRange(out, off, len, "output");
    if (!active) {
      return -1;
    }
    if (len == 0) {
      return 0;
    }
    final State s = state;
    try {
      final int result = Decode.decompressInto(s, out, off, len);
      if (result == BrotliError.BROTLI_OK_DONE) {
        active = false;
        Decode.detach(s);
      } else {
        s.output = null;
      }
      return s.outputUsed;
    } catch (RuntimeException e) {
      active = false;
      Decode.detach(s);
      throw malformed(e);
    }
  }

  /** Whether the stream set with {@link #reset(byte[], int, int)} has ended or failed. */
  public boolean finished() {
    return !active;
  }

  /** The state for the next stream: the decoder's state, reset. */
  private State newState() {
    state.reset();
    return state;
  }

  private static IOException malformed(RuntimeException e) {
    return new IOException("Malformed Brotli stream: " + e.getMessage(), e);
  }

  private static void checkRange(byte[] b, int off, int len, String what) {
    if (b == null) {
      throw new NullPointerException(what);
    }
    if (off < 0 || len < 0 || off > b.length - len) {
      throw new IndexOutOfBoundsException(
        what + " range [" + off + ", " + off + " + " + len + ") of an array of " + b.length);
    }
  }
}
