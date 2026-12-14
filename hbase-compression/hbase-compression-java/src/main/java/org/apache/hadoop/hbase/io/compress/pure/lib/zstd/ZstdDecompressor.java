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
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
public class ZstdDecompressor implements Decompressor {
  private final ZstdFrameDecompressor decompressor = new ZstdFrameDecompressor();

  @Override
  public int decompress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) throws MalformedInputException {
    verifyRange(input, inputOffset, inputLength);
    verifyRange(output, outputOffset, maxOutputLength);

    long inputAddress = inputOffset;
    long inputLimit = inputAddress + inputLength;
    long outputAddress = outputOffset;
    long outputLimit = outputAddress + maxOutputLength;

    try {
      return decompressor.decompress(input, inputAddress, inputLimit, output, outputAddress,
        outputLimit);
    } catch (IndexOutOfBoundsException e) {
      throw new MalformedInputException(inputAddress, e);
    }
  }

  @Override
  public void decompress(ByteBuffer inputBuffer, ByteBuffer outputBuffer)
    throws MalformedInputException {
    Object inputBase = ByteAccess.base(inputBuffer);
    long inputAddress = ByteAccess.baseOffset(inputBuffer) + inputBuffer.position();
    long inputLimit = ByteAccess.baseOffset(inputBuffer) + inputBuffer.limit();
    Object outputBase = ByteAccess.base(outputBuffer);
    long outputAddress = ByteAccess.baseOffset(outputBuffer) + outputBuffer.position();
    long outputLimit = ByteAccess.baseOffset(outputBuffer) + outputBuffer.limit();

    int written;
    try {
      written = decompressor.decompress(inputBase, inputAddress, inputLimit, outputBase,
        outputAddress, outputLimit);
    } catch (IndexOutOfBoundsException e) {
      throw new MalformedInputException(inputAddress, e);
    }
    outputBuffer.position(outputBuffer.position() + written);
  }

  public static long getDecompressedSize(byte[] input, int offset, int length) {
    verifyRange(input, offset, length);
    int baseAddress = offset;
    try {
      return ZstdFrameDecompressor.getDecompressedSize(input, baseAddress, baseAddress + length);
    } catch (IndexOutOfBoundsException e) {
      throw new MalformedInputException(baseAddress, e);
    }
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
