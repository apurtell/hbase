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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.CommonConfigurationKeys;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressionCodec;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.hadoop.io.compress.BlockCompressorStream;
import org.apache.hadoop.io.compress.BlockDecompressorStream;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Hadoop codec implementation for Zstandard, implemented with aircompressor.
 * <p>
 * Unlike the other codecs this one should be considered as under development and unstable (as in
 * changing), reflecting the status of aircompressor's zstandard implementation.
 * <p>
 * NOTE: This codec is NOT data format compatible with the Hadoop native zstandard codec. There are
 * issues with both framing and limitations of the aircompressor zstandard compressor. This codec
 * can be used as an alternative to the native codec, if the native codec cannot be made available
 * and/or an eventual migration will never be necessary (i.e. this codec's performance meets
 * anticipated requirements). Once you begin using this alternative you will be locked into it.
 * <p>
 * The compression level is read from {@value #ZSTD_LEVEL_KEY}, falling back to Hadoop's
 * {@code io.compression.codec.zstd.level}, as the native codec does. The default level, 3, and
 * level 0 use the original aircompressor compressor. Any other level, including the negative
 * levels, uses {@link ZstdLevelCompressor}, which implements every strategy of the reference level
 * tables.
 */
@InterfaceAudience.Private
public class ZstdCodec implements Configurable, CompressionCodec, ByteBuffDecompressionCodec {

  public static final String ZSTD_LEVEL_KEY = "hbase.io.compress.zstd.level";
  public static final int ZSTD_LEVEL_DEFAULT = 3;
  public static final String ZSTD_BUFFER_SIZE_KEY = "hbase.io.compress.zstd.buffersize";
  public static final String ZSTD_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY =
    "hbase.io.compress.zstd.allowByteBuffDecompression";
  public static final int ZSTD_BUFFER_SIZE_DEFAULT = 256 * 1024;

  private Configuration conf;
  private int bufferSize;

  public ZstdCodec() {
    conf = new Configuration();
    bufferSize = getBufferSize(conf);
  }

  @Override
  public void setConf(Configuration conf) {
    this.conf = conf;
    this.bufferSize = getBufferSize(conf);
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

  @Override
  public CompressionInputStream createInputStream(InputStream in, Decompressor d)
    throws IOException {
    return new BlockDecompressorStream(in, d, bufferSize);
  }

  @Override
  public CompressionOutputStream createOutputStream(OutputStream out) throws IOException {
    return createOutputStream(out, createCompressor());
  }

  @Override
  public CompressionOutputStream createOutputStream(OutputStream out,
    org.apache.hadoop.io.compress.Compressor c) throws IOException {
    return new BlockCompressorStream(out, c, bufferSize,
      CompressionUtil.compressionOverhead(bufferSize));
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

    HadoopZstdCompressor(int level) {
      super(createLevelCompressor(level), ZstdCodec.getBufferSize(conf));
      this.level = level;
    }

    HadoopZstdCompressor() {
      this(ZstdCodec.getLevel(conf));
    }

    @Override
    int getLevel(Configuration conf) {
      return ZstdCodec.getLevel(conf);
    }

    @Override
    public void reinit(Configuration conf) {
      if (conf != null) {
        // Level might have changed
        int newLevel = getLevel(conf);
        if (newLevel != level) {
          level = newLevel;
          compressor = createLevelCompressor(level);
        }
      }
      super.reinit(conf);
    }

    @Override
    int getBufferSize(Configuration conf) {
      return ZstdCodec.getBufferSize(conf);
    }

  }

  @InterfaceAudience.Private
  public class HadoopZstdDecompressor extends HadoopDecompressor<ZstdDecompressor> {

    HadoopZstdDecompressor(ZstdDecompressor decompressor) {
      super(decompressor, getBufferSize(conf));
    }

    HadoopZstdDecompressor() {
      this(new ZstdDecompressor());
    }

    @Override
    int getDecompressedLength(ByteBuffer input) throws IOException {
      return DecompressedLength.zstd(input);
    }

  }

  // Package private

  static int getLevel(Configuration conf) {
    return conf.getInt(ZSTD_LEVEL_KEY,
      conf.getInt(CommonConfigurationKeys.IO_COMPRESSION_CODEC_ZSTD_LEVEL_KEY,
        CommonConfigurationKeys.IO_COMPRESSION_CODEC_ZSTD_LEVEL_DEFAULT));
  }

  /**
   * The original aircompressor compressor for the default level (3, or 0 which means the default),
   * the full level implementation for every other level.
   */
  static Compressor createLevelCompressor(int level) {
    if (level == 0 || level == ZSTD_LEVEL_DEFAULT) {
      return new ZstdCompressor();
    }
    return new ZstdLevelCompressor(level);
  }

  static int getBufferSize(Configuration conf) {
    int size = conf.getInt(ZSTD_BUFFER_SIZE_KEY,
      conf.getInt(CommonConfigurationKeys.IO_COMPRESSION_CODEC_ZSTD_BUFFER_SIZE_KEY,
        CommonConfigurationKeys.IO_COMPRESSION_CODEC_ZSTD_BUFFER_SIZE_DEFAULT));
    return size > 0 ? size : ZSTD_BUFFER_SIZE_DEFAULT;
  }

}
