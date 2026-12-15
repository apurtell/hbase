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
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * A Zstandard compressor for every compression level of the reference implementation (1.5.7):
 * levels 1 to 22, the negative (fast acceleration) levels, and 0 for the default level 3. It
 * selects the strategy and parameters of the reference level tables for the input size and writes a
 * single frame with content size, and with the frame header and checksum its
 * {@link ZstdFrameOptions} give, readable by any Zstandard decoder.
 * <p>
 * This compressor works on byte arrays with explicit little-endian access and needs no privileged
 * JDK API. Direct buffers are copied to and from heap arrays. As with {@link ZstdCompressor}, the
 * input buffer position is left unchanged.
 * <p>
 * An instance keeps its match tables and other working memory from call to call, so a compressor
 * that is reused, as codec pools do, allocates nothing at steady state. The output for an input
 * does not depend on what the instance compressed before. An instance is not thread safe.
 */
@InterfaceAudience.Private
public class ZstdLevelCompressor implements Compressor, ZstdChunkedFrameCompressor {

  private final int level;
  private final ZstdFrameOptions options;
  private final ZstdTuning tuning;
  private final ZstdFrameWriter writer;
  /** copies of direct buffer contents, grown as needed */
  private byte[] inCopy = new byte[0];
  private byte[] outCopy = new byte[0];

  /** A compressor at the given level writing frames with {@link ZstdFrameOptions#DEFAULT}. */
  public ZstdLevelCompressor(int level) {
    this(level, ZstdFrameOptions.DEFAULT);
  }

  /** A compressor at the given level writing frames with the given options. */
  public ZstdLevelCompressor(int level, ZstdFrameOptions options) {
    this(level, options, ZstdTuning.REFERENCE);
  }

  /**
   * A compressor at the given level writing frames with the given options, with the given settings
   * applied to the level's parameters.
   */
  public ZstdLevelCompressor(int level, ZstdFrameOptions options, ZstdTuning tuning) {
    if (options == null) {
      throw new NullPointerException("options is null");
    }
    if (tuning == null) {
      throw new NullPointerException("tuning is null");
    }
    this.level = level;
    this.options = options;
    this.tuning = tuning;
    this.writer = new ZstdFrameWriter(tuning);
  }

  public int getLevel() {
    return level;
  }

  public ZstdFrameOptions getFrameOptions() {
    return options;
  }

  public ZstdTuning getTuning() {
    return tuning;
  }

  @Override
  public int maxCompressedLength(int uncompressedSize) {
    int result = uncompressedSize + (uncompressedSize >>> 8);
    if (uncompressedSize < ZstdCompressInternal.ZSTD_BLOCKSIZE_MAX) {
      result += (ZstdCompressInternal.ZSTD_BLOCKSIZE_MAX - uncompressedSize) >>> 11;
    }
    return result;
  }

  @Override
  public int compress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) {
    verifyRange(input, inputOffset, inputLength);
    verifyRange(output, outputOffset, maxOutputLength);
    return writer.compress(input, inputOffset, inputLength, output, outputOffset, maxOutputLength,
      level, options);
  }

  @Override
  public void compress(ByteBuffer input, ByteBuffer output) {
    byte[] in;
    int inOff;
    int inLen = input.remaining();
    if (input.hasArray()) {
      in = input.array();
      inOff = input.arrayOffset() + input.position();
    } else {
      if (inCopy.length < inLen) {
        inCopy = new byte[inLen];
      }
      in = inCopy;
      input.duplicate().get(in, 0, inLen);
      inOff = 0;
    }
    int written;
    if (output.hasArray()) {
      written = writer.compress(in, inOff, inLen, output.array(),
        output.arrayOffset() + output.position(), output.remaining(), level, options);
      output.position(output.position() + written);
    } else {
      int outLen = Math.min(output.remaining(), maxCompressedLength(inLen));
      if (outCopy.length < outLen) {
        outCopy = new byte[outLen];
      }
      byte[] out = outCopy;
      written = writer.compress(in, inOff, inLen, out, 0, outLen, level, options);
      output.put(out, 0, written);
    }
  }

  @Override
  public int beginFrame(byte[] output, int outputOffset, int maxOutputLength, int chunkSize) {
    verifyRange(output, outputOffset, maxOutputLength);
    if (chunkSize <= 0) {
      throw new IllegalArgumentException("Illegal chunk size " + chunkSize);
    }
    return writer.beginFrame(output, outputOffset, maxOutputLength, level, chunkSize, options);
  }

  @Override
  public int compressChunk(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength, boolean lastChunk) {
    verifyRange(input, inputOffset, inputLength);
    verifyRange(output, outputOffset, maxOutputLength);
    return writer.compressChunk(input, inputOffset, inputLength, output, outputOffset,
      maxOutputLength, lastChunk);
  }

  /**
   * Checks that {@code [offset, offset + length)} lies within the array, without computing the end,
   * which can overflow an int.
   */
  private static void verifyRange(byte[] data, int offset, int length) {
    if (data == null) {
      throw new NullPointerException("data is null");
    }
    if (offset < 0 || length < 0 || length > data.length - offset) {
      throw new IllegalArgumentException(String.format(
        "Invalid offset or length (%s, %s) in array of length %s", offset, length, data.length));
    }
  }
}
