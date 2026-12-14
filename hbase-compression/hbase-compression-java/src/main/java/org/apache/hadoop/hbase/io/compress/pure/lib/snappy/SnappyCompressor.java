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
package org.apache.hadoop.hbase.io.compress.pure.lib.snappy;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
public class SnappyCompressor implements Compressor {
  private final short[] table = new short[SnappyRawCompressor.MAX_HASH_TABLE_SIZE];

  @Override
  public int maxCompressedLength(int uncompressedSize) {
    return SnappyRawCompressor.maxCompressedLength(uncompressedSize);
  }

  @Override
  public int compress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) {
    verifyRange(input, inputOffset, inputLength);
    verifyRange(output, outputOffset, maxOutputLength);

    return SnappyRawArrayCompressor.INSTANCE.compress(input, inputOffset, inputOffset + inputLength,
      output, outputOffset, outputOffset + maxOutputLength, table);
  }

  @Override
  public void compress(ByteBuffer inputBuffer, ByteBuffer outputBuffer) {
    if (inputBuffer.hasArray() && outputBuffer.hasArray()) {
      int inputOffset = inputBuffer.arrayOffset() + inputBuffer.position();
      int outputOffset = outputBuffer.arrayOffset() + outputBuffer.position();
      int written = SnappyRawArrayCompressor.INSTANCE.compress(inputBuffer.array(), inputOffset,
        inputOffset + inputBuffer.remaining(), outputBuffer.array(), outputOffset,
        outputOffset + outputBuffer.remaining(), table);
      outputBuffer.position(outputBuffer.position() + written);
      return;
    }
    Object inputBase = ByteAccess.base(inputBuffer);
    long inputAddress = ByteAccess.baseOffset(inputBuffer) + inputBuffer.position();
    long inputLimit = ByteAccess.baseOffset(inputBuffer) + inputBuffer.limit();
    Object outputBase = ByteAccess.base(outputBuffer);
    long outputAddress = ByteAccess.baseOffset(outputBuffer) + outputBuffer.position();
    long outputLimit = ByteAccess.baseOffset(outputBuffer) + outputBuffer.limit();

    int written = SnappyRawCompressor.compress(inputBase, inputAddress, inputLimit, outputBase,
      outputAddress, outputLimit, table);
    outputBuffer.position(outputBuffer.position() + written);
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
