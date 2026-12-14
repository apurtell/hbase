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
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliDecoder;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Hadoop decompressor glue for the pure Java Brotli decoder, used by the block decompressor stream.
 * <p>
 * The input given since the last stream ended is one compressed chunk, one complete Brotli stream.
 * It is decoded in steps straight into the caller's buffers, so a chunk can decompress to more than
 * the configured buffer size, as chunks written by a codec configured with a larger buffer do, and
 * the memory used stays bounded by the stream's window rather than by its decompressed size.
 * Malformed input, including a chunk that ends before its stream does or has bytes after its end,
 * ends in an IOException.
 */
@InterfaceAudience.Private
public class BrotliHadoopDecompressor implements Decompressor {

  private static final byte[] EMPTY = new byte[0];

  private final BrotliDecoder decoder = new BrotliDecoder();
  /** The configured buffer size, to which the input buffer returns on reset. */
  private final int bufferSize;
  private byte[] input = EMPTY;
  private int inputLength;
  /** Whether the decoder holds a stream with output left. */
  private boolean decoding;
  private boolean finished;

  BrotliHadoopDecompressor(int bufferSize) {
    this.bufferSize = bufferSize;
  }

  @Override
  public void setInput(byte[] b, int off, int len) {
    if (off < 0 || len < 0 || off > b.length - len) {
      throw new ArrayIndexOutOfBoundsException();
    }
    if (decoding) {
      throw new IllegalStateException("Input given before the previous chunk was decompressed");
    }
    if (input.length - inputLength < len) {
      long needed = (long) inputLength + len;
      if (needed > Integer.MAX_VALUE - 8) {
        throw new IllegalArgumentException("Compressed chunk too large: " + needed + " bytes");
      }
      // Grown in powers of two, from the size of the first chunk, not the configured size
      byte[] grown = new byte[Math.max((int) needed, CompressionUtil.roundInt2((int) needed))];
      System.arraycopy(input, 0, grown, 0, inputLength);
      input = grown;
    }
    System.arraycopy(b, off, input, inputLength, len);
    inputLength += len;
    finished = false;
  }

  @Override
  public int decompress(byte[] b, int off, int len) throws IOException {
    if (!decoding && inputLength > 0) {
      decoder.reset(input, 0, inputLength);
      inputLength = 0;
      decoding = true;
    }
    if (decoding) {
      // At least one byte while the stream has output left, fewer than len at its end
      int n = decoder.read(b, off, len);
      if (decoder.finished()) {
        decoding = false;
      }
      return Math.max(n, 0);
    }
    finished = true;
    return 0;
  }

  @Override
  public boolean needsInput() {
    return !decoding && inputLength == 0;
  }

  @Override
  public boolean finished() {
    return finished;
  }

  @Override
  public int getRemaining() {
    return inputLength;
  }

  @Override
  public boolean needsDictionary() {
    return false;
  }

  @Override
  public void setDictionary(byte[] b, int off, int len) {
    throw new UnsupportedOperationException("setDictionary is not supported");
  }

  /**
   * Prepares for a new stream. An input buffer that grew for a large chunk returns to the
   * configured size.
   */
  @Override
  public void reset() {
    if (input.length > bufferSize) {
      input = EMPTY;
    }
    inputLength = 0;
    decoding = false;
    finished = false;
  }

  @Override
  public void end() {
    input = EMPTY;
    inputLength = 0;
    decoding = false;
  }
}
