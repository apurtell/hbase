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
 * single frame with content size and checksum, readable by any Zstandard decoder.
 * <p>
 * This compressor works on byte arrays with explicit little-endian access and needs no privileged
 * JDK API. Direct buffers are copied to and from heap arrays. As with {@link ZstdCompressor}, the
 * input buffer position is left unchanged.
 */
@InterfaceAudience.Private
public class ZstdLevelCompressor implements Compressor {

  private final int level;

  public ZstdLevelCompressor(int level) {
    this.level = level;
  }

  public int getLevel() {
    return level;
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
    return ZstdFrameWriter.compress(input, inputOffset, inputLength, output, outputOffset,
      maxOutputLength, level);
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
      in = new byte[inLen];
      input.duplicate().get(in);
      inOff = 0;
    }
    int written;
    if (output.hasArray()) {
      written = ZstdFrameWriter.compress(in, inOff, inLen, output.array(),
        output.arrayOffset() + output.position(), output.remaining(), level);
      output.position(output.position() + written);
    } else {
      byte[] out = new byte[Math.min(output.remaining(), maxCompressedLength(inLen))];
      written = ZstdFrameWriter.compress(in, inOff, inLen, out, 0, out.length, level);
      output.put(out, 0, written);
    }
  }

  private static void verifyRange(byte[] data, int offset, int length) {
    if (data == null) {
      throw new NullPointerException("data is null");
    }
    if (offset < 0 || length < 0 || offset > data.length - length) {
      throw new IllegalArgumentException(String.format(
        "Invalid offset or length (%s, %s) in array of length %s", offset, length, data.length));
    }
  }
}
