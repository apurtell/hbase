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
 * uncompressed length. A block with an uncompressed length of zero has no chunks. This is the
 * framing the block decompressor stream reads, and decoding it here gives the same result, without
 * the stream, its buffers, or the copies between them.
 * <p>
 * Each chunk is decompressed in one call to the codec's kernel, directly between the input and
 * output buffers when each is a single buffer. A chunk that spans more than one buffer of a
 * multi-buffer ByteBuff is copied into, or decompressed out of, a scratch array kept by this
 * instance, and so is a chunk in direct memory when the subclass asks for that because its kernel
 * is faster on arrays. The scratch arrays grow to the largest chunk seen and are only ever read
 * after being written in the same call.
 * <p>
 * The framing is validated as it is read: every length must be non-negative and consistent with the
 * remaining input and with the space left in the output, every chunk must decompress to at least
 * one byte and no more than what remains of its block, and the input must end exactly at a block
 * boundary. Malformed input fails with an {@link IOException} and leaves the positions of both
 * buffers unchanged.
 */
@InterfaceAudience.Private
public abstract class FramedByteBuffDecompressor implements ByteBuffDecompressor {

  private static final int INT_SIZE = Integer.BYTES;
  private static final byte[] EMPTY = new byte[0];

  private final Decompressor decompressor;
  private final boolean allowByDefault;
  private final boolean directViaArrays;
  private boolean allowByteBuffDecompression;
  private byte[] inputScratch = EMPTY;
  private byte[] outputScratch = EMPTY;
  private ByteBuff outputScratchBuff;

  /**
   * @param decompressor    the codec's kernel
   * @param allowByDefault  whether ByteBuff decompression is allowed when no HFile context says
   *                        otherwise, from the codec's configuration
   * @param directViaArrays whether chunks in direct memory are copied into a scratch array before
   *                        decompression, and decompressed into a scratch array and copied out,
   *                        instead of being passed to the kernel as direct buffers. Chosen per
   *                        codec by measurement: some kernels are faster on arrays by more than the
   *                        cost of the copies.
   */
  protected FramedByteBuffDecompressor(Decompressor decompressor, boolean allowByDefault,
    boolean directViaArrays) {
    this.decompressor = decompressor;
    this.allowByDefault = allowByDefault;
    this.allowByteBuffDecompression = allowByDefault;
    this.directViaArrays = directViaArrays;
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
    int inPos = inStart;
    int outPos = outStart;
    while (inPos < inEnd) {
      if (inEnd - inPos < INT_SIZE) {
        throw new IOException("Truncated block header at compressed offset " + (inPos - inStart));
      }
      final int blockLength = readInt(input, inPos);
      inPos += INT_SIZE;
      if (blockLength < 0 || blockLength > outEnd - outPos) {
        throw new IOException("Invalid uncompressed block length " + blockLength + " with "
          + (outEnd - outPos) + " bytes of output space left");
      }
      int remaining = blockLength;
      while (remaining > 0) {
        if (inEnd - inPos < INT_SIZE) {
          throw new IOException("Truncated chunk header at compressed offset " + (inPos - inStart));
        }
        final int chunkLength = readInt(input, inPos);
        inPos += INT_SIZE;
        if (chunkLength <= 0 || chunkLength > inEnd - inPos) {
          throw new IOException("Invalid compressed chunk length " + chunkLength + " with "
            + (inEnd - inPos) + " bytes of input left");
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
    input.position(inEnd);
    output.position(outPos);
    return outPos - outStart;
  }

  /**
   * Decompresses one chunk and returns the number of bytes written to the output, which is at most
   * {@code maxOutput}. Positions and limits of the buffers are not changed.
   */
  private int decompressChunk(ByteBuff input, int inOffset, int inLength, ByteBuff output,
    int outOffset, int maxOutput) throws IOException {
    // Resolve the input to an array range or a buffer range
    byte[] inArray = null;
    int inArrayOffset = 0;
    ByteBuffer inBuffer = null;
    ByteBuffer in = singleBuffer(input);
    if (in != null && in.hasArray()) {
      inArray = in.array();
      inArrayOffset = in.arrayOffset() + inOffset;
    } else if (in != null && !directViaArrays) {
      inBuffer = range(in, inOffset, inLength);
    } else {
      inArray = inputScratch(inLength);
      input.get(inOffset, inArray, 0, inLength);
    }
    // Resolve the output the same way. Scratch output is copied out after decompression.
    byte[] outArray = null;
    int outArrayOffset = 0;
    ByteBuffer outBuffer = null;
    boolean scratchOutput = false;
    ByteBuffer out = singleBuffer(output);
    if (out != null && out.hasArray()) {
      outArray = out.array();
      outArrayOffset = out.arrayOffset() + outOffset;
    } else if (out != null && !directViaArrays) {
      outBuffer = range(out, outOffset, maxOutput);
    } else {
      outArray = outputScratch(maxOutput);
      scratchOutput = true;
    }
    int n;
    try {
      if (inArray != null && outArray != null) {
        n = decompressor.decompress(inArray, inArrayOffset, inLength, outArray, outArrayOffset,
          maxOutput);
      } else {
        if (inBuffer == null) {
          inBuffer = ByteBuffer.wrap(inArray, inArrayOffset, inLength);
        }
        if (outBuffer == null) {
          outBuffer = ByteBuffer.wrap(outArray, outArrayOffset, maxOutput);
        }
        final int outBufferStart = outBuffer.position();
        decompressor.decompress(inBuffer, outBuffer);
        n = outBuffer.position() - outBufferStart;
      }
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

  /** Returns the backing buffer of a single buffer ByteBuff, or null for any other ByteBuff. */
  private static ByteBuffer singleBuffer(ByteBuff buff) {
    return buff instanceof SingleByteBuff ? buff.nioByteBuffers()[0] : null;
  }

  /** A view of the given range of a buffer, by absolute index, not changing the buffer. */
  private static ByteBuffer range(ByteBuffer buffer, int offset, int length) {
    ByteBuffer view = buffer.duplicate();
    view.clear();
    view.position(offset);
    view.limit(offset + length);
    return view;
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
    } else if (context instanceof AircompressorHFileDecompressionContext) {
      allowByteBuffDecompression =
        ((AircompressorHFileDecompressionContext) context).isAllowByteBuffDecompression();
    } else {
      throw new IllegalArgumentException(
        getClass().getSimpleName() + "#reinit() was given an HFileDecompressionContext of type "
          + context.getClass().getName() + ", expected AircompressorHFileDecompressionContext");
    }
  }

  @Override
  public void close() {
    inputScratch = EMPTY;
    outputScratch = EMPTY;
    outputScratchBuff = null;
  }
}
