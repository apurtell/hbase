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
package org.apache.hadoop.hbase.io.compress.zstd;

import com.github.luben.zstd.ZstdDecompressCtx;
import com.github.luben.zstd.ZstdDictDecompress;
import com.github.luben.zstd.ZstdException;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.BlockDecompressorHelper;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Glue for ByteBuffDecompressor on top of zstd-jni. Reads both formats of {@link ZstdFormat}: block
 * format data with the dictionary of the HFile, if it has one, and frame format data, which must
 * fill the output, without a dictionary.
 */
@InterfaceAudience.Private
public class ZstdByteBuffDecompressor implements ByteBuffDecompressor {

  protected int dictId;
  protected ZstdDecompressCtx ctx;
  /** Decompresses frame format data, without a dictionary; created when first needed */
  private ZstdDecompressCtx frameCtx;
  // Intended to be set to false by some unit tests
  private boolean allowByteBuffDecompression;

  ZstdByteBuffDecompressor(@Nullable byte[] dictionaryBytes) {
    ctx = new ZstdDecompressCtx();
    if (dictionaryBytes != null) {
      this.ctx.loadDict(new ZstdDictDecompress(dictionaryBytes));
      dictId = ZstdCodec.getDictionaryId(dictionaryBytes);
    }
    allowByteBuffDecompression = true;
  }

  @Override
  public boolean canDecompress(ByteBuff output, ByteBuff input) {
    return allowByteBuffDecompression && output instanceof SingleByteBuff
      && input instanceof SingleByteBuff;
  }

  @Override
  public int decompress(ByteBuff output, ByteBuff input, int inputLen) throws IOException {
    if (inputLen >= 4 && input.remaining() >= 4 && ZstdFormat.isFrameFormat(peekIntBE(input))) {
      return decompressFrames(output, input, inputLen);
    }
    return BlockDecompressorHelper.decompress(output, input, inputLen, this::decompressRaw);
  }

  private static int peekIntBE(ByteBuff input) {
    int pos = input.position();
    return ((input.get(pos) & 0xFF) << 24) | ((input.get(pos + 1) & 0xFF) << 16)
      | ((input.get(pos + 2) & 0xFF) << 8) | (input.get(pos + 3) & 0xFF);
  }

  /**
   * Decompresses frame format data, which must fill the output from its position to its limit.
   */
  private int decompressFrames(ByteBuff output, ByteBuff input, int inputLen) throws IOException {
    if (!(output instanceof SingleByteBuff && input instanceof SingleByteBuff)) {
      throw new IllegalStateException(
        "At least one buffer is not a SingleByteBuff, this is not supported");
    }
    ByteBuffer nioOutput = output.nioByteBuffers()[0];
    ByteBuffer nioInput = input.nioByteBuffers()[0];
    final int outPos = nioOutput.position();
    final int outLen = nioOutput.limit() - outPos;
    final int inPos = nioInput.position();
    if (inputLen > nioInput.limit() - inPos) {
      throw new IOException("Compressed length " + inputLen + " exceeds the " + nioInput.remaining()
        + " bytes available");
    }
    if (frameCtx == null) {
      frameCtx = new ZstdDecompressCtx();
    }
    int n;
    try {
      if (nioOutput.isDirect() && nioInput.isDirect()) {
        n =
          frameCtx.decompressDirectByteBuffer(nioOutput, outPos, outLen, nioInput, inPos, inputLen);
      } else if (!nioOutput.isDirect() && !nioInput.isDirect()) {
        n = frameCtx.decompressByteArray(nioOutput.array(), nioOutput.arrayOffset() + outPos,
          outLen, nioInput.array(), nioInput.arrayOffset() + inPos, inputLen);
      } else if (nioOutput.isDirect()) {
        n = frameCtx.decompressByteArrayToDirectByteBuffer(nioOutput, outPos, outLen,
          nioInput.array(), nioInput.arrayOffset() + inPos, inputLen);
      } else {
        n = frameCtx.decompressDirectByteBufferToByteArray(nioOutput.array(),
          nioOutput.arrayOffset() + outPos, outLen, nioInput, inPos, inputLen);
      }
    } catch (ZstdException e) {
      throw new IOException(
        "Zstandard frames of " + inputLen + " bytes failed to decompress into " + outLen + " bytes",
        e);
    }
    if (n != outLen) {
      throw new IOException("Zstandard frames of " + inputLen + " bytes decompressed to " + n
        + " bytes, expected " + outLen);
    }
    nioOutput.position(outPos + n);
    nioInput.position(inPos + inputLen);
    return n;
  }

  private int decompressRaw(ByteBuff output, ByteBuff input, int inputLen) throws IOException {
    if (output instanceof SingleByteBuff && input instanceof SingleByteBuff) {
      ByteBuffer nioOutput = output.nioByteBuffers()[0];
      ByteBuffer nioInput = input.nioByteBuffers()[0];
      int origOutputPos = nioOutput.position();
      int n;
      if (nioOutput.isDirect() && nioInput.isDirect()) {
        n = ctx.decompressDirectByteBuffer(nioOutput, nioOutput.position(),
          nioOutput.limit() - nioOutput.position(), nioInput, nioInput.position(), inputLen);
      } else if (!nioOutput.isDirect() && !nioInput.isDirect()) {
        n = ctx.decompressByteArray(nioOutput.array(),
          nioOutput.arrayOffset() + nioOutput.position(), nioOutput.limit() - nioOutput.position(),
          nioInput.array(), nioInput.arrayOffset() + nioInput.position(), inputLen);
      } else if (nioOutput.isDirect() && !nioInput.isDirect()) {
        n = ctx.decompressByteArrayToDirectByteBuffer(nioOutput, nioOutput.position(),
          nioOutput.limit() - nioOutput.position(), nioInput.array(),
          nioInput.arrayOffset() + nioInput.position(), inputLen);
      } else if (!nioOutput.isDirect() && nioInput.isDirect()) {
        n = ctx.decompressDirectByteBufferToByteArray(nioOutput.array(),
          nioOutput.arrayOffset() + nioOutput.position(), nioOutput.limit() - nioOutput.position(),
          nioInput, nioInput.position(), inputLen);
      } else {
        throw new IllegalStateException("Unreachable line");
      }

      nioOutput.position(origOutputPos + n);
      nioInput.position(input.position() + inputLen);

      return n;
    } else {
      throw new IllegalStateException(
        "At least one buffer is not a SingleByteBuff, this is not supported");
    }
  }

  @Override
  public void reinit(@Nullable Compression.HFileDecompressionContext newHFileDecompressionContext) {
    if (newHFileDecompressionContext != null) {
      if (newHFileDecompressionContext instanceof ZstdHFileDecompressionContext) {
        ZstdHFileDecompressionContext zstdContext =
          (ZstdHFileDecompressionContext) newHFileDecompressionContext;
        allowByteBuffDecompression = zstdContext.isAllowByteBuffDecompression();
        if (zstdContext.getDict() == null && dictId != 0) {
          ctx.loadDict((byte[]) null);
          dictId = 0;
        } else if (zstdContext.getDictId() != dictId) {
          this.ctx.loadDict(zstdContext.getDict());
          this.dictId = zstdContext.getDictId();
        }
      } else {
        throw new IllegalArgumentException(
          "ZstdByteBuffDecompression#reinit() was given an HFileDecompressionContext that was not "
            + "a ZstdHFileDecompressionContext, this should never happen");
      }
    }
  }

  @Override
  public void close() {
    ctx.close();
    if (frameCtx != null) {
      frameCtx.close();
      frameCtx = null;
    }
  }

}
