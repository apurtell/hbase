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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdStreamDecoder;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdTuning;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Building blocks for codecs in other packages that write and read the formats of {@link ZstdCodec}
 * with other Zstandard kernels, such as the native kernels of hbase-compression-native: the
 * settings of {@link ZstdCodec} such a codec reads, the Java kernels, and the Hadoop compressor and
 * decompressor over any Zstandard kernel. A codec that extends {@link ZstdCodec} and creates these
 * compressors and decompressors writes and reads its formats with its streams, framing and limits.
 * <p>
 * A compressor that is not {@link ZstdCodec}'s own writes the frame format as one frame per buffer
 * of data, each recording its content size, rather than as one frame written in chunks: a stream
 * that holds more than the buffer size before it is finished becomes a sequence of frames, which
 * every Zstandard decoder reads as one.
 */
@InterfaceAudience.Private
public final class ZstdCodecSupport {

  private ZstdCodecSupport() {
  }

  /**
   * Returns the compression level {@link ZstdCodec} reads from this configuration, as configured: 0
   * selects the default level.
   */
  public static int getLevel(Configuration conf) {
    return ZstdCodec.getLevel(conf);
  }

  /** Returns whether {@link ZstdCodec} writes frames with a content checksum. */
  public static boolean getChecksum(Configuration conf) {
    return ZstdCodec.getChecksum(conf);
  }

  /**
   * Returns the settings {@link ZstdCodec}'s Java kernel applies to the level's parameters.
   * @throws IllegalArgumentException if a setting is out of its range
   */
  public static ZstdTuning getTuning(Configuration conf) {
    return ZstdCodec.getTuning(conf);
  }

  /** Returns the buffer size {@link ZstdCodec} uses with this configuration. */
  public static int getBufferSize(Configuration conf) {
    return ZstdCodec.getBufferSize(conf);
  }

  /**
   * Returns whether this configuration allows ByteBuff decompression when no HFile context says
   * otherwise, as for {@link ZstdCodec}.
   */
  public static boolean isAllowByteBuffDecompression(Configuration conf) {
    return PureHFileDecompressionContext.isAllowByteBuffDecompression(conf,
      ZstdCodec.ZSTD_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY);
  }

  /**
   * Returns {@link ZstdCodec}'s Java compression kernel for the given level, where 0 means the
   * default level, checksum setting and tuning.
   */
  public static Compressor newJavaCompressor(int level, boolean checksum, ZstdTuning tuning) {
    return ZstdCodec.createLevelCompressor(level, checksum, tuning);
  }

  /**
   * The Hadoop compressor of {@link ZstdCodec}'s formats over any Zstandard kernel that writes one
   * frame per call. It follows changes of the level, checksum and tuning settings on
   * {@link #reinit(Configuration)} by asking for a new kernel. Abstract, so that each codec has its
   * own class and the codec pool never mixes its instances with those of another codec.
   */
  @InterfaceAudience.Private
  public abstract static class KernelCompressor extends HadoopCompressor<Compressor> {

    private int level;
    private boolean checksum;
    private ZstdTuning tuning;

    /**
     * @param kernel     the kernel for the given settings
     * @param bufferSize the buffer size
     * @param level      the level as configured, 0 for the default
     * @param checksum   whether frames carry a content checksum
     * @param tuning     the tuning setting
     */
    protected KernelCompressor(Compressor kernel, int bufferSize, int level, boolean checksum,
      ZstdTuning tuning) {
      super(kernel, bufferSize);
      this.level = level;
      this.checksum = checksum;
      this.tuning = tuning;
    }

    /** Returns a kernel for the given settings, when they change on reinit. */
    protected abstract Compressor createKernel(int level, boolean checksum, ZstdTuning tuning);

    /** Returns the kernel in use. */
    public Compressor getKernel() {
      return compressor;
    }

    @Override
    final int getLevel(Configuration conf) {
      return ZstdCodec.getLevel(conf);
    }

    @Override
    final int getBufferSize(Configuration conf) {
      return ZstdCodec.getBufferSize(conf);
    }

    @Override
    public void reinit(Configuration conf) {
      if (conf != null) {
        int newLevel = ZstdCodec.getLevel(conf);
        boolean newChecksum = ZstdCodec.getChecksum(conf);
        ZstdTuning newTuning = ZstdCodec.getTuning(conf);
        if (newLevel != level || newChecksum != checksum || !newTuning.equals(tuning)) {
          level = newLevel;
          checksum = newChecksum;
          tuning = newTuning;
          compressor = createKernel(level, checksum, tuning);
        }
      }
      super.reinit(conf);
    }
  }

  /**
   * The Hadoop decompressor of {@link ZstdCodec}'s formats over any Zstandard kernel, with the same
   * limits on a chunk (see {@link ChunkLimits}). It decompresses one chunk of the block format at a
   * time with the kernel, and keeps the Java decoder that {@link ZstdCodec}'s input streams use for
   * the frame format, and for a chunk larger than the output buffer, so that its working memory is
   * reused from stream to stream along with the decompressor. Abstract for the same reason as
   * {@link KernelCompressor}.
   */
  @InterfaceAudience.Private
  public abstract static class KernelDecompressor extends HadoopDecompressor<Decompressor> {

    private ZstdStreamDecoder streamDecoder;

    protected KernelDecompressor(Decompressor kernel, int bufferSize) {
      super(kernel, bufferSize, ZstdCodec.ZSTD_BUFFER_SIZE_KEY);
    }

    /** Returns the kernel in use. */
    public Decompressor getKernel() {
      return decompressor;
    }

    @Override
    final int getDecompressedLength(ByteBuffer input) throws IOException {
      return DecompressedLength.zstd(input);
    }

    @Override
    final boolean isDecompressedLengthRecorded(ByteBuffer input) throws IOException {
      boolean[] recorded = new boolean[1];
      DecompressedLength.zstd(input, recorded);
      return recorded[0];
    }

    /**
     * Decompresses a chunk larger than the output buffer with the frame decoder, into a buffer that
     * grows with the data decoded. The length is the chunk's content size when its frames record
     * one, and otherwise counts each compressed block as the largest a block may be, so it can be
     * far more than the chunk decompresses to; the buffer is never sized by it alone, and never
     * grows beyond the limit on a chunk, see {@link ChunkLimits}: decoding fails when the data
     * decoded reaches the limit and more follows. The frame decoder applies the window limit, the
     * content size and the checksum as it does for the frame format, and holds a window no larger
     * than the limit.
     */
    @Override
    final void decompressLarge(int length) throws IOException {
      ZstdStreamDecoder decoder = getStreamDecoder();
      decoder.reset();
      try {
        InputStream in = new ByteArrayInputStream(inBuf.array(),
          inBuf.arrayOffset() + inBuf.position(), inBuf.remaining());
        final int bound = Math.min(length, maxChunkLength());
        byte[] out = new byte[(int) Math.min(bound, 2L * outBuf.capacity())];
        int pos = 0;
        while (true) {
          if (pos == out.length && pos < bound) {
            out = Arrays.copyOf(out, (int) Math.min(bound, 2L * pos));
          }
          int n = pos < out.length
            ? decoder.read(in, out, pos, out.length - pos)
            : decoder.read(in, new byte[1], 0, 1);
          if (n < 0) {
            break;
          }
          if (pos == out.length) {
            if (length > bound) {
              throw chunkTooLarge(null);
            }
            throw new IOException(
              "Malformed compressed input: decompresses to more than " + length + " bytes");
          }
          pos += n;
        }
        outBuf = ByteBuffer.wrap(out);
        outBuf.position(pos);
      } finally {
        // Releases the buffers the decoder grew for the chunk beyond what a pooled decompressor
        // keeps
        decoder.reset();
      }
    }

    /** The decoder for the frame format, created when first needed. */
    final ZstdStreamDecoder getStreamDecoder() {
      if (streamDecoder == null) {
        streamDecoder = ZstdCodec.newStreamDecoder();
      }
      return streamDecoder;
    }

    /**
     * Prepares for a new stream, as the codec pool does when the decompressor is borrowed and when
     * it is returned. The frame format decoder releases its buffers beyond
     * {@link ZstdCodec#STREAM_DECODER_RETAINED_BUFFER}, so a pooled decompressor holds little
     * memory however large the frames it last read.
     */
    @Override
    public void reset() {
      super.reset();
      if (streamDecoder != null) {
        streamDecoder.reset();
      }
    }
  }
}
