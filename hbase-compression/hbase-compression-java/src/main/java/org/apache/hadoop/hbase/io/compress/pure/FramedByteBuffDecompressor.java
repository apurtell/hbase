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
package org.apache.hadoop.hbase.io.compress.pure;

import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Decompresses data written by a Hadoop block compressor stream directly from one {@link ByteBuff}
 * into another, for the Java codecs.
 * <p>
 * The codecs write their output through Hadoop's block compressor stream, which frames it as a
 * sequence of blocks. Each block starts with its uncompressed length as a 4 byte big-endian
 * integer, followed by one or more chunks, each a 4 byte big-endian compressed length and that many
 * bytes of the codec's own format. The chunks of a block together decompress to the block's
 * uncompressed length. This is the framing the block decompressor stream reads, and decoding it
 * here gives the same result, without the stream, its buffers, or the copies between them. As in
 * the stream, a chunk with a compressed length of zero is skipped, and a block with an uncompressed
 * length of zero ends the data: anything after it is not read.
 * <p>
 * Each chunk is decompressed in one call to the codec's kernel on byte arrays. A chunk in a single
 * heap buffer is decompressed in place. A chunk in direct memory, or spanning more than one buffer
 * of a multi-buffer ByteBuff, is copied into, or decompressed out of, a scratch array kept by this
 * instance: the kernels are faster on arrays by more than the cost of the copies. The scratch
 * arrays grow to the largest chunk seen and are only ever read after being written in the same
 * call.
 * <p>
 * As {@link ByteBuffDecompressor} requires, the data must fill the output buffer, from its position
 * to its limit: for an HFile block, that is the block's uncompressed size. The framing is validated
 * as it is read: every length must be consistent with the remaining input and with the space left
 * in the output, every chunk must decompress to at least one byte and no more than what remains of
 * its block, and the input must end at a block boundary or with a block of length zero. Data that
 * does not fill the output, and malformed input, fail with an {@link IOException} and leave the
 * positions of both buffers unchanged.
 * <p>
 * For Zstandard, which has a second format, the data may instead be plain Zstandard frames, as
 * Hadoop's native codec writes them, detected from the first four bytes as {@link ZstdFormat}
 * describes. Such data is decompressed in one call to the kernel, which decodes the frames one
 * after another, and must fill the output exactly in the same way.
 */
@InterfaceAudience.Private
public abstract class FramedByteBuffDecompressor implements ByteBuffDecompressor {

  private static final int INT_SIZE = Integer.BYTES;
  private static final byte[] EMPTY = new byte[0];

  private final Decompressor decompressor;
  private final boolean allowByDefault;
  /** Whether the data may also be plain Zstandard frames, see {@link ZstdFormat}. */
  private final boolean zstdFrames;
  /** The largest block length accepted. */
  private final int maxBlockLength;
  private boolean allowByteBuffDecompression;
  private byte[] inputScratch = EMPTY;
  private byte[] outputScratch = EMPTY;
  private ByteBuff outputScratchBuff;

  /**
   * @param decompressor   the codec's kernel
   * @param allowByDefault whether ByteBuff decompression is allowed when no HFile context says
   *                       otherwise, from the codec's configuration
   */
  protected FramedByteBuffDecompressor(Decompressor decompressor, boolean allowByDefault) {
    this(decompressor, allowByDefault, false);
  }

  /**
   * @param decompressor   the codec's kernel
   * @param allowByDefault whether ByteBuff decompression is allowed when no HFile context says
   *                       otherwise, from the codec's configuration
   * @param zstdFrames     whether the kernel is the Zstandard kernel, so that the data may also be
   *                       plain Zstandard frames, and block lengths are limited as
   *                       {@link ZstdFormat} requires
   */
  protected FramedByteBuffDecompressor(Decompressor decompressor, boolean allowByDefault,
    boolean zstdFrames) {
    this.decompressor = decompressor;
    this.allowByDefault = allowByDefault;
    this.allowByteBuffDecompression = allowByDefault;
    this.zstdFrames = zstdFrames;
    this.maxBlockLength = maxBlockLength(zstdFrames);
  }

  @Override
  public boolean canDecompress(ByteBuff output, ByteBuff input) {
    if (!allowByteBuffDecompression) {
      return false;
    }
    for (ByteBuffer bb : output.nioByteBuffers()) {
      if (bb.isReadOnly()) {
        return false;
      }
    }
    return true;
  }

  @Override
  public int decompress(ByteBuff output, ByteBuff input, int inputLen) throws IOException {
    final int inStart = input.position();
    if (inputLen < 0 || inputLen > input.limit() - inStart) {
      throw new IOException(
        "Compressed length " + inputLen + " exceeds the " + input.remaining() + " bytes available");
    }
    final int inEnd = inStart + inputLen;
    final int outStart = output.position();
    final int outEnd = output.limit();
    if (zstdFrames && inputLen >= INT_SIZE && ZstdFormat.isFrameFormat(readInt(input, inStart))) {
      return decompressFrames(output, input, inputLen);
    }
    int inPos = inStart;
    int outPos = outStart;
    while (inPos < inEnd) {
      if (inEnd - inPos < INT_SIZE) {
        throw new IOException("Truncated block header at compressed offset " + (inPos - inStart));
      }
      final int blockLength = readInt(input, inPos);
      inPos += INT_SIZE;
      checkBlockLength(blockLength, outEnd - outPos, maxBlockLength);
      if (blockLength == 0) {
        // the end of the data, as for the block decompressor stream
        break;
      }
      int remaining = blockLength;
      while (remaining > 0) {
        if (inEnd - inPos < INT_SIZE) {
          throw new IOException("Truncated chunk header at compressed offset " + (inPos - inStart));
        }
        final int chunkLength = readInt(input, inPos);
        inPos += INT_SIZE;
        if (chunkLength < 0 || chunkLength > inEnd - inPos) {
          throw new IOException("Invalid compressed chunk length " + chunkLength + " with "
            + (inEnd - inPos) + " bytes of input left");
        }
        if (chunkLength == 0) {
          // skipped, as by the block decompressor stream
          continue;
        }
        final int n = decompressChunk(input, inPos, chunkLength, output, outPos, remaining);
        if (n <= 0 || n > remaining) {
          throw new IOException("Compressed chunk of " + chunkLength + " bytes decompressed to " + n
            + " bytes, with " + remaining + " bytes of its block left");
        }
        inPos += chunkLength;
        outPos += n;
        remaining -= n;
      }
    }
    if (outPos != outEnd) {
      throw new IOException("Compressed data of " + inputLen + " bytes decompressed to "
        + (outPos - outStart) + " bytes, expected " + (outEnd - outStart));
    }
    input.position(inEnd);
    output.position(outPos);
    return outPos - outStart;
  }

  /**
   * Checks a block length read from the data: it must be at least zero, at most the output space
   * left, and at most the largest block length accepted, {@link ZstdFormat#MAX_BLOCK_LENGTH} - 1
   * for the Zstandard kernel.
   */
  static void checkBlockLength(int blockLength, int outputLeft, int maxBlockLength)
    throws IOException {
    if (blockLength < 0 || blockLength > outputLeft || blockLength > maxBlockLength) {
      throw new IOException("Invalid uncompressed block length " + blockLength + " with "
        + outputLeft + " bytes of output space left");
    }
  }

  /** The largest block length accepted, for the Zstandard kernel or another. */
  static int maxBlockLength(boolean zstdFrames) {
    return zstdFrames ? ZstdFormat.MAX_BLOCK_LENGTH - 1 : Integer.MAX_VALUE;
  }

  /**
   * Decompresses plain Zstandard frames, which must fill the output from its position to its limit.
   */
  private int decompressFrames(ByteBuff output, ByteBuff input, int inputLen) throws IOException {
    final int inStart = input.position();
    final int outStart = output.position();
    final int outLength = output.limit() - outStart;
    final int n = decompressChunk(input, inStart, inputLen, output, outStart, outLength);
    if (n != outLength) {
      throw new IOException("Zstandard frames of " + inputLen + " bytes decompressed to " + n
        + " bytes, expected " + outLength);
    }
    input.position(inStart + inputLen);
    output.position(outStart + n);
    return n;
  }

  /**
   * Decompresses one chunk and returns the number of bytes written to the output, which is at most
   * {@code maxOutput}. Positions and limits of the buffers are not changed.
   */
  private int decompressChunk(ByteBuff input, int inOffset, int inLength, ByteBuff output,
    int outOffset, int maxOutput) throws IOException {
    if (decompressesDirectBuffers()) {
      ByteBuffer in = singleBuffer(input);
      ByteBuffer out = singleBuffer(output);
      if (in != null && out != null && in.isDirect() && out.isDirect()) {
        return decompressDirectChunk(in, inOffset, inLength, out, outOffset, maxOutput);
      }
    }
    // The input, in place in a heap buffer, or copied to scratch
    final byte[] inArray;
    final int inArrayOffset;
    ByteBuffer in = singleBuffer(input);
    if (in != null && in.hasArray()) {
      inArray = in.array();
      inArrayOffset = in.arrayOffset() + inOffset;
    } else {
      inArray = inputScratch(inLength);
      inArrayOffset = 0;
      input.get(inOffset, inArray, 0, inLength);
    }
    // The output, in place in a heap buffer, or decompressed to scratch and copied out
    final byte[] outArray;
    final int outArrayOffset;
    final boolean scratchOutput;
    ByteBuffer out = singleBuffer(output);
    if (out != null && out.hasArray()) {
      outArray = out.array();
      outArrayOffset = out.arrayOffset() + outOffset;
      scratchOutput = false;
    } else {
      outArray = outputScratch(maxOutput);
      outArrayOffset = 0;
      scratchOutput = true;
    }
    int n;
    try {
      n = decompressor.decompress(inArray, inArrayOffset, inLength, outArray, outArrayOffset,
        maxOutput);
    } catch (RuntimeException e) {
      // The kernels report malformed input, including output that would not fit, with unchecked
      // exceptions
      throw new IOException("Malformed compressed chunk of " + inLength + " bytes", e);
    }
    if (scratchOutput && n > 0 && n <= maxOutput) {
      output.put(outOffset, outputScratchBuff, 0, n);
    }
    return n;
  }

  /**
   * Whether chunks between two direct single buffer ByteBuffs go to the kernel ByteBuffer method,
   * in place, rather than through byte arrays. False here, so the Java kernels always take the
   * array path; a kernel whose ByteBuffer method works on direct memory without copying, such as a
   * native kernel, returns true.
   */
  protected boolean decompressesDirectBuffers() {
    return false;
  }

  /** Decompresses one chunk in place between direct buffers, by absolute index. */
  private int decompressDirectChunk(ByteBuffer in, int inOffset, int inLength, ByteBuffer out,
    int outOffset, int maxOutput) throws IOException {
    ByteBuffer src = in.duplicate();
    src.limit(inOffset + inLength).position(inOffset);
    ByteBuffer dst = out.duplicate();
    dst.limit(outOffset + maxOutput).position(outOffset);
    try {
      decompressor.decompress(src, dst);
    } catch (RuntimeException e) {
      throw new IOException("Malformed compressed chunk of " + inLength + " bytes", e);
    }
    return dst.position() - outOffset;
  }

  /** Returns the backing buffer of a single buffer ByteBuff, or null for any other ByteBuff. */
  private static ByteBuffer singleBuffer(ByteBuff buff) {
    return buff instanceof SingleByteBuff ? buff.nioByteBuffers()[0] : null;
  }

  private byte[] inputScratch(int length) {
    if (inputScratch.length < length) {
      inputScratch = new byte[length];
    }
    return inputScratch;
  }

  private byte[] outputScratch(int length) {
    if (outputScratch.length < length) {
      outputScratch = new byte[length];
      outputScratchBuff = new SingleByteBuff(ByteBuffer.wrap(outputScratch));
    }
    return outputScratch;
  }

  /** Reads a big-endian int at the given index, as the block compressor stream writes it. */
  private static int readInt(ByteBuff buff, int index) {
    return ((buff.get(index) & 0xff) << 24) | ((buff.get(index + 1) & 0xff) << 16)
      | ((buff.get(index + 2) & 0xff) << 8) | (buff.get(index + 3) & 0xff);
  }

  /**
   * Required by {@link ByteBuffDecompressor}. The only setting taken from the HFile's context is
   * whether ByteBuff decompression is allowed; with no context the codec's configured default
   * applies, so nothing carries over from an earlier use of a pooled instance.
   */
  @Override
  public void reinit(@Nullable Compression.HFileDecompressionContext context) {
    if (context == null) {
      allowByteBuffDecompression = allowByDefault;
    } else if (context instanceof PureHFileDecompressionContext) {
      allowByteBuffDecompression =
        ((PureHFileDecompressionContext) context).isAllowByteBuffDecompression();
    } else {
      throw new IllegalArgumentException(
        getClass().getSimpleName() + "#reinit() was given an HFileDecompressionContext of type "
          + context.getClass().getName() + ", expected PureHFileDecompressionContext");
    }
  }

  @Override
  public void close() {
    inputScratch = EMPTY;
    outputScratch = EMPTY;
    outputScratchBuff = null;
  }
}
