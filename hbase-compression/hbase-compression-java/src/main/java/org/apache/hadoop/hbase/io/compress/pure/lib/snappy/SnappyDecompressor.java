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
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.DirectBufferScratch;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
public class SnappyDecompressor implements Decompressor {
  /** Whether buffers without an accessible array are staged through arrays. */
  private final boolean stageBuffers;
  /** Arrays for buffers without an accessible array, created when first needed. */
  private DirectBufferScratch scratch;

  /** Creates a decompressor that stages buffers without an accessible array through arrays. */
  public SnappyDecompressor() {
    this(true);
  }

  /**
   * Creates a decompressor. With {@code stageBuffers} false, buffers without an accessible array
   * are always decoded by the kernel for any kind of memory, as buffers too large to stage are in
   * any case; tests use that to cover that kernel with small buffers.
   */
  public SnappyDecompressor(boolean stageBuffers) {
    this.stageBuffers = stageBuffers;
  }

  private DirectBufferScratch scratch() {
    if (scratch == null) {
      scratch = new DirectBufferScratch();
    }
    return scratch;
  }

  public static int getUncompressedLength(byte[] compressed, int compressedOffset) {
    long compressedAddress = compressedOffset;
    long compressedLimit = compressed.length;

    try {
      return SnappyRawDecompressor.getUncompressedLength(compressed, compressedAddress,
        compressedLimit);
    } catch (IndexOutOfBoundsException e) {
      throw new MalformedInputException(compressedAddress, e);
    }
  }

  @Override
  public int decompress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) throws MalformedInputException {
    verifyRange(input, inputOffset, inputLength);
    verifyRange(output, outputOffset, maxOutputLength);

    try {
      return SnappyRawArrayDecompressor.INSTANCE.decompress(input, inputOffset,
        inputOffset + inputLength, output, outputOffset, outputOffset + maxOutputLength);
    } catch (IndexOutOfBoundsException e) {
      throw new MalformedInputException(inputOffset, e);
    }
  }

  /**
   * Decompresses the bytes between the position and the limit of the input buffer into the output
   * buffer from its position, and advances the position of the output buffer past the bytes
   * written. Buffers without an accessible array, such as direct buffers, are staged through arrays
   * this instance keeps, see {@link DirectBufferScratch}, unless they are too large or staging is
   * off; so an instance is not thread safe.
   */
  @Override
  public void decompress(ByteBuffer inputBuffer, ByteBuffer outputBuffer)
    throws MalformedInputException {
    int inputLength = inputBuffer.remaining();
    int maxOutputLength = outputBuffer.remaining();
    if (
      (inputBuffer.hasArray() && outputBuffer.hasArray())
        || (stageBuffers && DirectBufferScratch.fits(inputLength, maxOutputLength))
    ) {
      final byte[] input;
      final int inputOffset;
      if (inputBuffer.hasArray()) {
        input = inputBuffer.array();
        inputOffset = inputBuffer.arrayOffset() + inputBuffer.position();
      } else {
        input = scratch().copyInput(inputBuffer);
        inputOffset = 0;
      }
      final byte[] output;
      final int outputOffset;
      final boolean stagedOutput = !outputBuffer.hasArray();
      if (stagedOutput) {
        output = scratch().output(maxOutputLength);
        outputOffset = 0;
      } else {
        output = outputBuffer.array();
        outputOffset = outputBuffer.arrayOffset() + outputBuffer.position();
      }
      int written;
      try {
        written = SnappyRawArrayDecompressor.INSTANCE.decompress(input, inputOffset,
          inputOffset + inputLength, output, outputOffset, outputOffset + maxOutputLength);
      } catch (IndexOutOfBoundsException e) {
        throw new MalformedInputException(inputOffset, e);
      }
      if (stagedOutput && written > 0) {
        DirectBufferScratch.copyOutput(output, written, outputBuffer);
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
      written = SnappyRawDecompressor.decompress(inputBase, inputAddress, inputLimit, outputBase,
        outputAddress, outputLimit);
    } catch (IndexOutOfBoundsException e) {
      throw new MalformedInputException(inputAddress, e);
    }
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
