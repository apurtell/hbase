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
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Decompresses inputs shorter than a threshold with one decompressor and the rest with another,
 * both reading the same format and accepting the same inputs. The length tested is that of the
 * compressed input, the one length every caller knows; the output capacity is often a whole buffer.
 * A codec with native kernels uses it to keep short inputs on the Java kernel; see
 * {@link NativeKernels}. Thread safety is that of the two decompressors.
 */
@InterfaceAudience.Private
public final class SizeRoutedDecompressor implements Decompressor {

  private final Decompressor small;
  private final Decompressor large;
  private final int minLarge;

  /**
   * @param small    decompresses inputs of fewer than {@code minLarge} bytes
   * @param large    decompresses the other inputs
   * @param minLarge the input length from which {@code large} is used
   */
  public SizeRoutedDecompressor(Decompressor small, Decompressor large, int minLarge) {
    this.small = small;
    this.large = large;
    this.minLarge = minLarge;
  }

  @Override
  public int decompress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) throws MalformedInputException {
    return (inputLength < minLarge ? small : large).decompress(input, inputOffset, inputLength,
      output, outputOffset, maxOutputLength);
  }

  @Override
  public void decompress(ByteBuffer input, ByteBuffer output) throws MalformedInputException {
    (input.remaining() < minLarge ? small : large).decompress(input, output);
  }

  @Override
  public String toString() {
    return "SizeRoutedDecompressor[" + small + " below " + minLarge + " bytes, else " + large + "]";
  }
}
