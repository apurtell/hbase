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
 */
package org.apache.hadoop.hbase.io.compress.pure.lib.lz4;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
public class Lz4Decompressor implements Decompressor {
  @Override
  public int decompress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) throws MalformedInputException {
    verifyRange(input, inputOffset, inputLength);
    verifyRange(output, outputOffset, maxOutputLength);

    try {
      return written(Lz4RawArrayDecompressor.INSTANCE.decompress(input, inputOffset,
        inputOffset + inputLength, output, outputOffset, outputOffset + maxOutputLength));
    } catch (IndexOutOfBoundsException e) {
      throw new MalformedInputException(inputOffset, e);
    }
  }

  @Override
  public void decompress(ByteBuffer inputBuffer, ByteBuffer outputBuffer)
    throws MalformedInputException {
    if (inputBuffer.hasArray() && outputBuffer.hasArray()) {
      int inputOffset = inputBuffer.arrayOffset() + inputBuffer.position();
      int outputOffset = outputBuffer.arrayOffset() + outputBuffer.position();
      int written;
      try {
        written = written(Lz4RawArrayDecompressor.INSTANCE.decompress(inputBuffer.array(),
          inputOffset, inputOffset + inputBuffer.remaining(), outputBuffer.array(), outputOffset,
          outputOffset + outputBuffer.remaining()));
      } catch (IndexOutOfBoundsException e) {
        throw new MalformedInputException(inputOffset, e);
      }
      outputBuffer.position(outputBuffer.position() + written);
      return;
    }
    Object inputBase = ByteAccess.base(inputBuffer);
    long inputAddress = ByteAccess.baseOffset(inputBuffer) + inputBuffer.position();
    long inputLimit = ByteAccess.baseOffset(inputBuffer) + inputBuffer.limit();
    Object outputBase = ByteAccess.base(outputBuffer);
    long outputAddress = ByteAccess.baseOffset(outputBuffer) + outputBuffer.position();
    long outputLimit = ByteAccess.baseOffset(outputBuffer) + outputBuffer.limit();

    int written;
    try {
      written = written(Lz4RawDecompressor.decompress(inputBase, inputAddress, inputLimit,
        outputBase, outputAddress, outputLimit));
    } catch (IndexOutOfBoundsException e) {
      throw new MalformedInputException(inputAddress, e);
    }
    outputBuffer.position(outputBuffer.position() + written);
  }

  /**
   * Returns the number of bytes a kernel wrote. The kernels return a negative number for a block
   * that holds data when there is no room for output at all; such a block is rejected here as any
   * other block that does not fit the output.
   */
  private static int written(int written) {
    if (written < 0) {
      throw new MalformedInputException(0, "no room for output");
    }
    return written;
  }

  /**
   * Checks that {@code [offset, offset + length)} lies within the array, without computing the end,
   * which can overflow an int.
   */
  private static void verifyRange(byte[] data, int offset, int length) {
    requireNonNull(data, "data is null");
    if (offset < 0 || length < 0 || length > data.length - offset) {
      throw new IllegalArgumentException(format(
        "Invalid offset or length (%s, %s) in array of length %s", offset, length, data.length));
    }
  }
}
