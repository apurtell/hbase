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
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MAX_BLOCK_SIZE;

import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The Zstandard compressor for the default level 3. An instance keeps its tables and buffers from
 * call to call, so that a compressor that is reused, as codec pools do, allocates nothing at steady
 * state; the output for an input does not depend on what the instance compressed before. An
 * instance is not thread safe.
 */
@InterfaceAudience.Private
public class ZstdCompressor implements Compressor, ZstdChunkedFrameCompressor {
  private final CompressionContext context = new CompressionContext(
    CompressionParameters.compute(CompressionParameters.DEFAULT_COMPRESSION_LEVEL, 1), 0, 1);
  private final ZstdFrameOptions options;
  /** The parameters and checksum of the frame being written in chunks, if any */
  private CompressionParameters chunkParameters;
  private XxHash64 chunkHash;
  private boolean firstChunk;

  /** A compressor writing frames with {@link ZstdFrameOptions#DEFAULT}. */
  public ZstdCompressor() {
    this(ZstdFrameOptions.DEFAULT);
  }

  /** A compressor writing frames with the given options. */
  public ZstdCompressor(ZstdFrameOptions options) {
    this.options = requireNonNull(options, "options is null");
  }

  public ZstdFrameOptions getFrameOptions() {
    return options;
  }

  @Override
  public int maxCompressedLength(int uncompressedSize) {
    int result = uncompressedSize + (uncompressedSize >>> 8);

    if (uncompressedSize < MAX_BLOCK_SIZE) {
      result += (MAX_BLOCK_SIZE - uncompressedSize) >>> 11;
    }

    return result;
  }

  @Override
  public int compress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) {
    verifyRange(input, inputOffset, inputLength);
    verifyRange(output, outputOffset, maxOutputLength);

    long inputAddress = inputOffset;
    long outputAddress = outputOffset;

    return ZstdFrameCompressor.compress(input, inputAddress, inputAddress + inputLength, output,
      outputAddress, outputAddress + maxOutputLength,
      CompressionParameters.DEFAULT_COMPRESSION_LEVEL, context, options);
  }

  @Override
  public void compress(ByteBuffer inputBuffer, ByteBuffer outputBuffer) {
    Object inputBase = ByteAccess.base(inputBuffer);
    long inputAddress = ByteAccess.baseOffset(inputBuffer) + inputBuffer.position();
    long inputLimit = ByteAccess.baseOffset(inputBuffer) + inputBuffer.limit();
    Object outputBase = ByteAccess.base(outputBuffer);
    long outputAddress = ByteAccess.baseOffset(outputBuffer) + outputBuffer.position();
    long outputLimit = ByteAccess.baseOffset(outputBuffer) + outputBuffer.limit();

    int written =
      ZstdFrameCompressor.compress(inputBase, inputAddress, inputLimit, outputBase, outputAddress,
        outputLimit, CompressionParameters.DEFAULT_COMPRESSION_LEVEL, context, options);
    outputBuffer.position(outputBuffer.position() + written);
  }

  @Override
  public int beginFrame(byte[] output, int outputOffset, int maxOutputLength, int chunkSize) {
    verifyRange(output, outputOffset, maxOutputLength);
    if (chunkSize <= 0) {
      throw new IllegalArgumentException("Illegal chunk size " + chunkSize);
    }
    CompressionParameters parameters =
      CompressionParameters.compute(CompressionParameters.DEFAULT_COMPRESSION_LEVEL, chunkSize);
    int written = ZstdFrameCompressor.beginFrame(output, outputOffset,
      (long) outputOffset + maxOutputLength, parameters, options.checksum());
    chunkParameters = parameters;
    chunkHash = options.checksum() ? new XxHash64() : null;
    firstChunk = true;
    return written;
  }

  @Override
  public int compressChunk(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength, boolean lastChunk) {
    verifyRange(input, inputOffset, inputLength);
    verifyRange(output, outputOffset, maxOutputLength);
    if (chunkParameters == null) {
      throw new IllegalStateException("No frame was begun");
    }
    long outputLimit = (long) outputOffset + maxOutputLength;
    int written =
      ZstdFrameCompressor.compressChunk(input, inputOffset, (long) inputOffset + inputLength,
        output, outputOffset, outputLimit, chunkParameters, context, firstChunk, lastChunk);
    firstChunk = false;
    if (chunkHash != null) {
      chunkHash.update(input, inputOffset, inputLength);
    }
    if (lastChunk) {
      if (chunkHash != null) {
        if (outputLimit - outputOffset - written < Integer.BYTES) {
          throw new IllegalArgumentException("Output buffer too small");
        }
        writeIntLE(output, outputOffset + written, (int) chunkHash.hash());
        written += Integer.BYTES;
      }
      chunkParameters = null;
      chunkHash = null;
    }
    return written;
  }

  private static void writeIntLE(byte[] b, int off, int v) {
    b[off] = (byte) v;
    b[off + 1] = (byte) (v >>> 8);
    b[off + 2] = (byte) (v >>> 16);
    b[off + 3] = (byte) (v >>> 24);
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
