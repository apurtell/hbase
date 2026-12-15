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
package org.apache.hadoop.hbase.io.compress.natives;

import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Compresses inputs shorter than a threshold with one compressor and the rest with another, both
 * writing the same format. A codec with native kernels uses it to keep short inputs, where the
 * fixed cost of a native call outweighs the native kernel's speed, on the Java kernel; see
 * {@link NativeKernels}. Thread safety is that of the two compressors.
 */
@InterfaceAudience.Private
public final class SizeRoutedCompressor implements Compressor {

  private final Compressor small;
  private final Compressor large;
  private final int minLarge;

  /**
   * @param small    compresses inputs of fewer than {@code minLarge} bytes
   * @param large    compresses the other inputs
   * @param minLarge the input length from which {@code large} is used
   */
  public SizeRoutedCompressor(Compressor small, Compressor large, int minLarge) {
    this.small = small;
    this.large = large;
    this.minLarge = minLarge;
  }

  @Override
  public int maxCompressedLength(int uncompressedSize) {
    return Math.max(small.maxCompressedLength(uncompressedSize),
      large.maxCompressedLength(uncompressedSize));
  }

  @Override
  public int compress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) {
    return (inputLength < minLarge ? small : large).compress(input, inputOffset, inputLength,
      output, outputOffset, maxOutputLength);
  }

  @Override
  public void compress(ByteBuffer input, ByteBuffer output) {
    (input.remaining() < minLarge ? small : large).compress(input, output);
  }

  @Override
  public String toString() {
    return "SizeRoutedCompressor[" + small + " below " + minLarge + " bytes, else " + large + "]";
  }
}
