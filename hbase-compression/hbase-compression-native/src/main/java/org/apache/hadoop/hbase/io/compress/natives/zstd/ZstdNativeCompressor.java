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
package org.apache.hadoop.hbase.io.compress.natives.zstd;

import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.natives.lib.BlockKernel;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The Zstandard compressor of the native library, behind the same interface as
 * {@link ZstdLevelCompressor}: each call writes one frame that records its content size, readable
 * by any Zstandard decoder. The level and checksum setting are the kernel's.
 * <p>
 * Contract, as {@link ZstdLevelCompressor}: invalid array ranges, and an output capacity below
 * {@link #maxCompressedLength(int)}, throw {@link IllegalArgumentException} before any native call.
 * The ByteBuffer method compresses the input between its position and limit into the output from
 * its position, advances the output position by the bytes written, and leaves the input position
 * unchanged. Heap buffers with accessible arrays go through the kernel's array method, direct
 * buffers through its direct buffer method; any other pairing is copied through heap arrays.
 * <p>
 * Instances are stateless and safe for concurrent use; so is the kernel, which keeps its working
 * memory per thread.
 */
@InterfaceAudience.Private
public final class ZstdNativeCompressor implements Compressor {

  private final BlockKernel kernel;

  public ZstdNativeCompressor(BlockKernel kernel) {
    this.kernel = kernel;
  }

  @Override
  public int maxCompressedLength(int uncompressedSize) {
    return kernel.maxCompressedLength(uncompressedSize);
  }

  @Override
  public int compress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) {
    checkOutputLength(inputLength, maxOutputLength);
    // The kernel validates the ranges, once on the Java side, before its native call
    try {
      return kernel.compress(input, inputOffset, inputLength, output, outputOffset,
        maxOutputLength);
    } catch (IndexOutOfBoundsException e) {
      throw ZstdNativeDecompressor.invalidRange(e);
    }
  }

  @Override
  public void compress(ByteBuffer input, ByteBuffer output) {
    int inLength = input.remaining();
    int outCapacity = output.remaining();
    checkOutputLength(inLength, outCapacity);
    int written;
    if (input.hasArray() && output.hasArray()) {
      written = kernel.compress(input.array(), input.arrayOffset() + input.position(), inLength,
        output.array(), output.arrayOffset() + output.position(), outCapacity);
    } else if (input.isDirect() && output.isDirect() && !output.isReadOnly()) {
      written =
        kernel.compress(input, input.position(), inLength, output, output.position(), outCapacity);
    } else {
      byte[] in = new byte[inLength];
      input.duplicate().get(in);
      byte[] out = new byte[outCapacity];
      written = kernel.compress(in, 0, inLength, out, 0, outCapacity);
      output.duplicate().put(out, 0, written);
    }
    output.position(output.position() + written);
  }

  private void checkOutputLength(int inputLength, int maxOutputLength) {
    int bound = maxCompressedLength(inputLength);
    if (maxOutputLength < bound) {
      throw new IllegalArgumentException(
        "Max output length must be larger than " + bound + ", was " + maxOutputLength);
    }
  }

  @Override
  public String toString() {
    return "ZstdNativeCompressor[" + kernel + "]";
  }
}
