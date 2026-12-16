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
package org.apache.hadoop.hbase.io.compress.natives.snappy;

import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.natives.lib.BlockKernel;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionException;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The Snappy block decoder of the native library, behind the same interface as
 * {@link SnappyDecompressor}, reading the same format and accepting exactly the blocks it accepts.
 * <p>
 * Contract, as {@link SnappyDecompressor}: invalid array ranges, and a block that declares more
 * bytes than the output capacity, throw {@link IllegalArgumentException}, the latter before
 * anything is written; input that is not a valid Snappy block throws
 * {@link MalformedInputException}, with the offset of the start of the input. Nothing outside the
 * output range is written. The ByteBuffer method decompresses the input between its position and
 * limit into the output between its position and limit, advances the output position by the bytes
 * written, and leaves the input position unchanged. Heap buffers with accessible arrays go through
 * the kernel's array method, direct buffers through its direct buffer method; any other pairing is
 * copied through heap arrays.
 * <p>
 * Instances are stateless and safe for concurrent use; so is the kernel.
 */
@InterfaceAudience.Private
public final class SnappyNativeDecompressor implements Decompressor {

  private final BlockKernel kernel;

  public SnappyNativeDecompressor(BlockKernel kernel) {
    this.kernel = kernel;
  }

  @Override
  public int decompress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) throws MalformedInputException {
    // The kernel validates the ranges, once on the Java side, before its native call
    try {
      return kernel.decompress(input, inputOffset, inputLength, output, outputOffset,
        maxOutputLength);
    } catch (IndexOutOfBoundsException e) {
      throw invalidRange(e);
    } catch (NativeCompressionException e) {
      throw failure(inputOffset, maxOutputLength, e);
    }
  }

  @Override
  public void decompress(ByteBuffer input, ByteBuffer output) throws MalformedInputException {
    int inLength = input.remaining();
    int outCapacity = output.remaining();
    int written;
    try {
      if (input.hasArray() && output.hasArray()) {
        written = kernel.decompress(input.array(), input.arrayOffset() + input.position(), inLength,
          output.array(), output.arrayOffset() + output.position(), outCapacity);
      } else if (input.isDirect() && output.isDirect() && !output.isReadOnly()) {
        written = kernel.decompress(input, input.position(), inLength, output, output.position(),
          outCapacity);
      } else {
        byte[] in = new byte[inLength];
        input.duplicate().get(in);
        byte[] out = new byte[outCapacity];
        written = kernel.decompress(in, 0, inLength, out, 0, outCapacity);
        output.duplicate().put(out, 0, written);
      }
    } catch (NativeCompressionException e) {
      throw failure(input.position(), outCapacity, e);
    }
    output.position(output.position() + written);
  }

  /**
   * The exception the Java decoder throws for a native status: malformed input for a malformed
   * input status, and an illegal argument for a block declaring more bytes than the output holds;
   * any other native status is a defect here.
   */
  private static RuntimeException failure(long offset, int capacity, NativeCompressionException e) {
    if (e.isMalformedInput()) {
      MalformedInputException m = new MalformedInputException(offset, e.getMessage());
      m.initCause(e);
      return m;
    }
    if (e.getCode() == NativeCompressionException.ERR_DST_TOO_SMALL) {
      return new IllegalArgumentException(
        "Uncompressed length is more than the output capacity " + capacity, e);
    }
    return e;
  }

  @Override
  public String toString() {
    return "SnappyNativeDecompressor[" + kernel + "]";
  }

  /**
   * The kernel reports an array range outside its array with an IndexOutOfBoundsException; the
   * codec contract, as the Java kernels have it, is an IllegalArgumentException.
   */
  static IllegalArgumentException invalidRange(IndexOutOfBoundsException e) {
    return new IllegalArgumentException("Invalid offset or length: " + e.getMessage(), e);
  }
}
