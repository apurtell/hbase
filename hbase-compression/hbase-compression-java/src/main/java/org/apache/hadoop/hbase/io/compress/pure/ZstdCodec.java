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
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.CommonConfigurationKeys;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressionCodec;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdChunkedFrameCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameOptions;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdStreamDecoder;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdTuning;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Hadoop codec implementation for Zstandard, implemented in Java, derived from aircompressor.
 * <p>
 * The codec reads and writes both formats of Zstandard data that Hadoop and HBase codecs write, see
 * {@link ZstdFormat}. By default it writes Hadoop's block stream framing, the format of HBase's
 * Zstandard codecs, this one and the zstd-jni codec in hbase-compression-zstd. With
 * {@value ZstdFormat#ZSTD_FORMAT_KEY} set to {@value ZstdFormat#FRAME} it writes plain Zstandard
 * frames instead, the format of Hadoop's native ZStandardCodec, for interoperation with data
 * written by that codec. Reading detects the format of the data from its first four bytes, on every
 * path: the codec's input streams, as HBase reads WAL values, RPC cell blocks and HFile blocks, and
 * the ByteBuff decompression of HFile blocks. So the codec reads data written by any of these
 * codecs, in either setting.
 * <p>
 * Neither Hadoop's codec nor this one uses Zstandard dictionaries. The zstd-jni codec does when
 * {@code hbase.io.compress.zstd.dictionary} is set; this codec ignores that setting, writes frames
 * that need no dictionary, and fails to read frames that need one.
 * <p>
 * The compression level is read from {@value #ZSTD_LEVEL_KEY}, falling back to Hadoop's
 * {@code io.compression.codec.zstd.level}, as the native codec does. Every level of the reference
 * implementation is supported: 1 to 22, the negative (fast) levels, and 0, which selects the
 * default level 3. Every level uses {@link ZstdLevelCompressor}, which follows the strategies and
 * parameters of the reference level tables and produces the same output as version 1.5.7 of the
 * reference implementation. Levels above 22 compress as level 22. Compressors keep their working
 * memory from one block to the next.
 * <p>
 * {@value #ZSTD_TUNING_KEY} chooses the parameters: {@value #ZSTD_TUNING_THROUGHPUT}, the default,
 * uses at levels 3 to 7 the settings of {@link ZstdTuning#throughput(int)}, which compress much
 * faster with output at most a few percent larger, and the level's own parameters elsewhere;
 * {@value #ZSTD_TUNING_REFERENCE} uses the level's own parameters at every level, so the output is
 * the same as the reference implementation's.
 * <p>
 * Every Zstandard frame the codec writes with data records its content size in a four byte field. A
 * frame carries a content checksum only when {@value #ZSTD_CHECKSUM_KEY} is true; it is false by
 * default. This applies to the frames of both formats. Decoders verify the content size and, when a
 * frame carries one, the checksum.
 */
@InterfaceAudience.Private
public class ZstdCodec implements Configurable, CompressionCodec, ByteBuffDecompressionCodec {

  public static final String ZSTD_LEVEL_KEY = "hbase.io.compress.zstd.level";
  public static final int ZSTD_LEVEL_DEFAULT = 3;
  public static final String ZSTD_BUFFER_SIZE_KEY = "hbase.io.compress.zstd.buffersize";
  public static final String ZSTD_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY =
    "hbase.io.compress.zstd.allowByteBuffDecompression";
  public static final int ZSTD_BUFFER_SIZE_DEFAULT = 256 * 1024;
  /** Whether the frames the codec writes carry a content checksum. */
  public static final String ZSTD_CHECKSUM_KEY = "hbase.io.compress.zstd.checksum";
  public static final boolean ZSTD_CHECKSUM_DEFAULT = false;
  /**
   * The minimum match length the compressor uses in place of the level's, in [3, 7], or 0 for the
   * level's. See {@link ZstdTuning}.
   */
  public static final String ZSTD_MIN_MATCH_KEY = "hbase.io.compress.zstd.minmatch";
  /**
   * The target length the compressor uses in place of the level's, in [0, 131072], or -1 for the
   * level's. With the fast strategy, a target length above 0 leaves literals uncompressed. See
   * {@link ZstdTuning}.
   */
  public static final String ZSTD_TARGET_LENGTH_KEY = "hbase.io.compress.zstd.targetlength";
  /**
   * The least gain, in percent, for which the compressor Huffman codes the literals of a block, in
   * [0, 100]; 0 for the level's rule. See {@link ZstdTuning}.
   */
  public static final String ZSTD_LITERALS_MIN_GAIN_KEY = "hbase.io.compress.zstd.literalsmingain";
  /**
   * Whether the compressor encodes sequences with the distributions the format predefines, so that
   * blocks carry no sequence table descriptions. See {@link ZstdTuning}.
   */
  public static final String ZSTD_PREDEFINED_SEQUENCES_KEY =
    "hbase.io.compress.zstd.predefinedsequences";
  /**
   * How the compressor chooses its parameters: {@value #ZSTD_TUNING_THROUGHPUT} or
   * {@value #ZSTD_TUNING_REFERENCE}. The settings of the other tuning keys apply only with
   * {@value #ZSTD_TUNING_REFERENCE}.
   */
  public static final String ZSTD_TUNING_KEY = "hbase.io.compress.zstd.tuning";
  /** The level's own parameters, those of the reference implementation, at every level. */
  public static final String ZSTD_TUNING_REFERENCE = "reference";
  /**
   * The settings of {@link ZstdTuning#throughput(int)}: at levels 3 to 7, faster compression with
   * output at most a few percent larger; elsewhere the level's own parameters.
   */
  public static final String ZSTD_TUNING_THROUGHPUT = "throughput";
  public static final String ZSTD_TUNING_DEFAULT = ZSTD_TUNING_THROUGHPUT;

  /**
   * The largest buffer size, 2^28. The buffer size bounds the blocks of the block format, which
   * must be smaller than {@link ZstdFormat#MAX_BLOCK_LENGTH}.
   */
  static final int MAX_BUFFER_SIZE = ZstdFormat.MAX_BLOCK_LENGTH / 2;

  private Configuration conf;
  private int bufferSize;
  private boolean writeFrames;

  public ZstdCodec() {
    conf = new Configuration();
    bufferSize = getBufferSize(conf);
    writeFrames = ZstdFormat.writesFrames(conf);
  }

  /**
   * Sets the configuration.
   * @throws IllegalArgumentException if {@value ZstdFormat#ZSTD_FORMAT_KEY} is set to an invalid
   *                                  value
   */
  @Override
  public void setConf(Configuration conf) {
    this.conf = conf;
    this.bufferSize = getBufferSize(conf);
    this.writeFrames = ZstdFormat.writesFrames(conf);
  }

  @Override
  public Configuration getConf() {
    return conf;
  }

  @Override
  public org.apache.hadoop.io.compress.Compressor createCompressor() {
    return new HadoopZstdCompressor();
  }

  @Override
  public Decompressor createDecompressor() {
    return new HadoopZstdDecompressor();
  }

  @Override
  public CompressionInputStream createInputStream(InputStream in) throws IOException {
    return createInputStream(in, createDecompressor());
  }

  /** Returns a stream that reads data in either format. See {@link ZstdDecompressorStream}. */
  @Override
  public CompressionInputStream createInputStream(InputStream in, Decompressor d)
    throws IOException {
    return new ZstdDecompressorStream(in, d, bufferSize);
  }

  @Override
  public CompressionOutputStream createOutputStream(OutputStream out) throws IOException {
    return createOutputStream(out, createCompressor());
  }

  /**
   * Returns a stream that writes the configured format: the block format, the default, see
   * {@link ZstdBlockCompressorStream}, or plain Zstandard frames, see
   * {@link ZstdFrameCompressorStream}. For this codec's compressor the block format is written by
   * {@link BlockCompressorStreams}, which writes the same bytes with a buffer sized to the pending
   * input.
   * @throws IllegalArgumentException for the block format, if the buffer size leaves a block no
   *                                  room for input
   */
  @Override
  public CompressionOutputStream createOutputStream(OutputStream out,
    org.apache.hadoop.io.compress.Compressor c) throws IOException {
    if (writeFrames) {
      return new ZstdFrameCompressorStream(out, c, bufferSize);
    }
    BlockCompressorStreams.checkBufferSize(bufferSize);
    int compressionOverhead = CompressionUtil.compressionOverhead(bufferSize);
    if (c instanceof HadoopCompressor) {
      // The same bytes, from a buffer sized to the pending input
      return new BlockCompressorStreams.SizedBlockCompressorStream(out, (HadoopCompressor<?>) c,
        bufferSize, compressionOverhead, ZstdBlockCompressorStream.MAX_WRITE);
    }
    return new ZstdBlockCompressorStream(out, c, bufferSize, compressionOverhead);
  }

  /** Whether the codec writes plain Zstandard frames, rather than the block format. */
  boolean isWritingFrames() {
    return writeFrames;
  }

  @Override
  public Class<? extends org.apache.hadoop.io.compress.Compressor> getCompressorType() {
    return HadoopZstdCompressor.class;
  }

  @Override
  public Class<? extends Decompressor> getDecompressorType() {
    return HadoopZstdDecompressor.class;
  }

  @Override
  public String getDefaultExtension() {
    return ".zst";
  }

  @Override
  public Class<? extends ByteBuffDecompressor> getByteBuffDecompressorType() {
    return ZstdByteBuffDecompressor.class;
  }

  @Override
  public ByteBuffDecompressor createByteBuffDecompressor() {
    return new ZstdByteBuffDecompressor(AircompressorHFileDecompressionContext
      .isAllowByteBuffDecompression(conf, ZSTD_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY));
  }

  @Override
  public Compression.HFileDecompressionContext
    getDecompressionContextFromConfiguration(Configuration conf) {
    return AircompressorHFileDecompressionContext.fromConfiguration(conf,
      ZSTD_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY);
  }

  @InterfaceAudience.Private
  public class HadoopZstdCompressor extends HadoopCompressor<Compressor> {

    private int level;
    private boolean checksum;
    private ZstdTuning tuning;
    /** Whether a frame written in chunks has begun and not yet ended */
    private boolean frameOpen;

    HadoopZstdCompressor(int level, boolean checksum, ZstdTuning tuning) {
      super(createLevelCompressor(level, checksum, tuning), ZstdCodec.getBufferSize(conf));
      this.level = level;
      this.checksum = checksum;
      this.tuning = tuning;
    }

    HadoopZstdCompressor() {
      this(ZstdCodec.getLevel(conf), ZstdCodec.getChecksum(conf), ZstdCodec.getTuning(conf));
    }

    @Override
    int getLevel(Configuration conf) {
      return ZstdCodec.getLevel(conf);
    }

    @Override
    public void reinit(Configuration conf) {
      if (conf != null) {
        // Level, checksum or tuning might have changed
        int newLevel = getLevel(conf);
        boolean newChecksum = getChecksum(conf);
        ZstdTuning newTuning = getTuning(conf);
        if (newLevel != level || newChecksum != checksum || !newTuning.equals(tuning)) {
          level = newLevel;
          checksum = newChecksum;
          tuning = newTuning;
          compressor = createLevelCompressor(level, checksum, tuning);
        }
      }
      super.reinit(conf);
    }

    @Override
    int getBufferSize(Configuration conf) {
      return ZstdCodec.getBufferSize(conf);
    }

    @Override
    public void reset() {
      super.reset();
      frameOpen = false;
    }

    /** Whether a frame written in chunks has begun and not yet ended. */
    boolean isFrameOpen() {
      return frameOpen;
    }

    /**
     * Compresses the input given since the last chunk as a chunk of a frame written in chunks of at
     * most chunkSize bytes, beginning the frame if it has not begun, and ending it if lastChunk is
     * true. The output buffer holds {@link #maxCompressedLength} of the chunk size. Returns the
     * bytes written.
     */
    int compressChunk(byte[] output, int outputOffset, int maxOutputLength, int chunkSize,
      boolean lastChunk) {
      ZstdChunkedFrameCompressor c = (ZstdChunkedFrameCompressor) compressor;
      int written = 0;
      if (!frameOpen) {
        written = c.beginFrame(output, outputOffset, maxOutputLength, chunkSize);
        frameOpen = true;
      }
      inBuf.flip();
      written += c.compressChunk(inBuf.array(), inBuf.arrayOffset() + inBuf.position(),
        inBuf.remaining(), output, outputOffset + written, maxOutputLength - written, lastChunk);
      inBuf.clear();
      bytesWritten += written;
      if (lastChunk) {
        frameOpen = false;
      }
      return written;
    }
  }

  /**
   * Decompresses one chunk of the block format at a time, as this codec's input streams and
   * Hadoop's block decompressor stream give it, and keeps the decoder this codec's input streams
   * use for the frame format, so that its working memory is reused from stream to stream along with
   * the decompressor.
   */
  @InterfaceAudience.Private
  public class HadoopZstdDecompressor extends HadoopDecompressor<ZstdDecompressor> {

    private ZstdStreamDecoder streamDecoder;

    HadoopZstdDecompressor(ZstdDecompressor decompressor) {
      super(decompressor, getBufferSize(conf), ZSTD_BUFFER_SIZE_KEY);
    }

    HadoopZstdDecompressor() {
      this(new ZstdDecompressor());
    }

    @Override
    int getDecompressedLength(ByteBuffer input) throws IOException {
      return DecompressedLength.zstd(input);
    }

    @Override
    boolean isDecompressedLengthRecorded(ByteBuffer input) throws IOException {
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
    void decompressLarge(int length) throws IOException {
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
    ZstdStreamDecoder getStreamDecoder() {
      if (streamDecoder == null) {
        streamDecoder = newStreamDecoder();
      }
      return streamDecoder;
    }

    /**
     * Prepares for a new stream, as the codec pool does when the decompressor is borrowed and when
     * it is returned. The frame format decoder releases its buffers beyond
     * {@link #STREAM_DECODER_RETAINED_BUFFER}, so a pooled decompressor holds little memory however
     * large the frames it last read.
     */
    @Override
    public void reset() {
      super.reset();
      if (streamDecoder != null) {
        streamDecoder.reset();
      }
    }

  }

  /**
   * The largest window buffer, and the largest input buffer, that the frame format decoder of a
   * decompressor keeps from one stream to the next.
   */
  static final int STREAM_DECODER_RETAINED_BUFFER = 1 << 20;

  // Package private

  static int getLevel(Configuration conf) {
    return conf.getInt(ZSTD_LEVEL_KEY,
      conf.getInt(CommonConfigurationKeys.IO_COMPRESSION_CODEC_ZSTD_LEVEL_KEY,
        CommonConfigurationKeys.IO_COMPRESSION_CODEC_ZSTD_LEVEL_DEFAULT));
  }

  static boolean getChecksum(Configuration conf) {
    return conf.getBoolean(ZSTD_CHECKSUM_KEY, ZSTD_CHECKSUM_DEFAULT);
  }

  /**
   * The settings applied to the level's parameters.
   * @throws IllegalArgumentException if a setting is out of its range
   */
  static ZstdTuning getTuning(Configuration conf) {
    String tuning = conf.getTrimmed(ZSTD_TUNING_KEY, ZSTD_TUNING_DEFAULT);
    if (ZSTD_TUNING_THROUGHPUT.equalsIgnoreCase(tuning)) {
      int level = getLevel(conf);
      return ZstdTuning.throughput(level == 0 ? ZSTD_LEVEL_DEFAULT : level);
    }
    if (!ZSTD_TUNING_REFERENCE.equalsIgnoreCase(tuning)) {
      throw new IllegalArgumentException("Illegal Zstandard tuning " + tuning);
    }
    return ZstdTuning.of(conf.getInt(ZSTD_MIN_MATCH_KEY, 0),
      conf.getInt(ZSTD_TARGET_LENGTH_KEY, -1), conf.getInt(ZSTD_LITERALS_MIN_GAIN_KEY, 0),
      conf.getBoolean(ZSTD_PREDEFINED_SEQUENCES_KEY, false));
  }

  /** The frame options of the codec: a four byte content size, and a checksum if configured. */
  static ZstdFrameOptions frameOptions(boolean checksum) {
    return ZstdFrameOptions.of(checksum, true);
  }

  /**
   * The level compressor for the given level, where 0 means the default level 3, writing frames
   * with the codec's frame options and the given settings.
   */
  static Compressor createLevelCompressor(int level, boolean checksum, ZstdTuning tuning) {
    return new ZstdLevelCompressor(level == 0 ? ZSTD_LEVEL_DEFAULT : level, frameOptions(checksum),
      tuning);
  }

  static int getBufferSize(Configuration conf) {
    int size = conf.getInt(ZSTD_BUFFER_SIZE_KEY,
      conf.getInt(CommonConfigurationKeys.IO_COMPRESSION_CODEC_ZSTD_BUFFER_SIZE_KEY,
        CommonConfigurationKeys.IO_COMPRESSION_CODEC_ZSTD_BUFFER_SIZE_DEFAULT));
    return size > 0 ? Math.min(size, MAX_BUFFER_SIZE) : ZSTD_BUFFER_SIZE_DEFAULT;
  }

  /**
   * A decoder for the frame format, which keeps window and input buffers of up to
   * {@link #STREAM_DECODER_RETAINED_BUFFER} each from one stream to the next.
   */
  static ZstdStreamDecoder newStreamDecoder() {
    return new ZstdStreamDecoder(STREAM_DECODER_RETAINED_BUFFER);
  }

}
