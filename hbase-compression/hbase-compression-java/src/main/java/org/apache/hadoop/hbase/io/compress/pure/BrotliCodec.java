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
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressionCodec;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliEncoder;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A Brotli codec built on a pure Java decoder and a pure Java encoder.
 * <p>
 * It reads and writes the data that HBase's Brotli codec, {@code org.apache.hadoop.hbase.io.
 * compress.brotli.BrotliCodec}, writes: Hadoop's block stream framing, in which each compressed
 * chunk is one complete Brotli stream. It needs no native library, and is selected by setting
 * {@code hbase.io.compress.brotli.codec} to this class. HFile blocks are decompressed directly
 * between ByteBuffs, as with the other codecs in this module, unless
 * {@code hbase.io.compress.brotli.allowByteBuffDecompression} is false.
 * <p>
 * It compresses at qualities 5 and 6, writing for each chunk the stream that Brotli's reference
 * encoder writes at the same quality and window size. It shares its settings with HBase's Brotli4j
 * codec: {@code hbase.io.compress.brotli.level}, default 6, and
 * {@code hbase.io.compress.brotli.window}, from 10 to 24 bits, default 22, which -1 also selects.
 * The other levels the Brotli4j codec accepts are written at the nearest supported quality, with a
 * warning: levels 0 to 4 at quality 5, and levels 7 to 11 and -1, the reference encoder's default
 * of 11, at quality 6. Any Brotli decoder reads the streams; only the compression ratio and speed
 * differ from those of the requested level. Levels and window sizes outside these ranges are
 * refused.
 */
@InterfaceAudience.Private
public class BrotliCodec implements Configurable, CompressionCodec, ByteBuffDecompressionCodec {

  public static final String BROTLI_LEVEL_KEY = "hbase.io.compress.brotli.level";
  public static final int BROTLI_LEVEL_DEFAULT = 6;
  public static final String BROTLI_WINDOW_KEY = "hbase.io.compress.brotli.window";
  public static final int BROTLI_WINDOW_DEFAULT = 22;
  public static final String BROTLI_BUFFER_SIZE_KEY = "hbase.io.compress.brotli.buffersize";
  public static final int BROTLI_BUFFER_SIZE_DEFAULT = 256 * 1024;
  public static final String BROTLI_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY =
    "hbase.io.compress.brotli.allowByteBuffDecompression";

  private static final Logger LOG = LoggerFactory.getLogger(BrotliCodec.class);
  private static final AtomicBoolean WARNED_LEVEL = new AtomicBoolean();

  private Configuration conf;
  private int bufferSize;
  private int quality;
  private int window;

  public BrotliCodec() {
    setConf(new Configuration());
  }

  @Override
  public Configuration getConf() {
    return conf;
  }

  /**
   * @throws IllegalArgumentException if the configured level or window size is refused
   */
  @Override
  public void setConf(Configuration conf) {
    int newQuality = getQuality(conf);
    int newWindow = getWindow(conf);
    this.conf = conf;
    this.bufferSize = getBufferSize(conf);
    this.quality = newQuality;
    this.window = newWindow;
  }

  @Override
  public Compressor createCompressor() {
    return new BrotliHadoopCompressor(quality, window, bufferSize);
  }

  @Override
  public Decompressor createDecompressor() {
    return new BrotliHadoopDecompressor(bufferSize);
  }

  @Override
  public CompressionInputStream createInputStream(InputStream in) throws IOException {
    return createInputStream(in, createDecompressor());
  }

  @Override
  public CompressionInputStream createInputStream(InputStream in, Decompressor d)
    throws IOException {
    return BlockDecompressorStreams.create(in, d, bufferSize, BROTLI_BUFFER_SIZE_KEY);
  }

  @Override
  public CompressionOutputStream createOutputStream(OutputStream out) throws IOException {
    BlockCompressorStreams.checkBufferSize(bufferSize);
    return createOutputStream(out, createCompressor());
  }

  @Override
  public CompressionOutputStream createOutputStream(OutputStream out, Compressor c)
    throws IOException {
    return BlockCompressorStreams.create(out, c, bufferSize);
  }

  @Override
  public Class<? extends Compressor> getCompressorType() {
    return BrotliHadoopCompressor.class;
  }

  @Override
  public Class<? extends Decompressor> getDecompressorType() {
    return BrotliHadoopDecompressor.class;
  }

  @Override
  public String getDefaultExtension() {
    return ".br";
  }

  @Override
  public Class<? extends ByteBuffDecompressor> getByteBuffDecompressorType() {
    return BrotliByteBuffDecompressor.class;
  }

  @Override
  public ByteBuffDecompressor createByteBuffDecompressor() {
    return new BrotliByteBuffDecompressor(AircompressorHFileDecompressionContext
      .isAllowByteBuffDecompression(conf, BROTLI_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY));
  }

  @Override
  public Compression.HFileDecompressionContext
    getDecompressionContextFromConfiguration(Configuration conf) {
    return AircompressorHFileDecompressionContext.fromConfiguration(conf,
      BROTLI_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY);
  }

  // Package private

  static int getBufferSize(Configuration conf) {
    return conf.getInt(BROTLI_BUFFER_SIZE_KEY, BROTLI_BUFFER_SIZE_DEFAULT);
  }

  /**
   * Returns the quality the encoder writes at for the configured level: the level itself at 5 and
   * 6, and the nearest supported quality for the other levels.
   * @throws IllegalArgumentException if the level is not -1 or from 0 to 11
   */
  static int getQuality(Configuration conf) {
    int level = conf.getInt(BROTLI_LEVEL_KEY, BROTLI_LEVEL_DEFAULT);
    if (level < -1 || level > 11) {
      throw new IllegalArgumentException("Illegal Brotli level " + level + " for "
        + BROTLI_LEVEL_KEY + "; levels are -1 and 0 to 11");
    }
    if (level >= BrotliEncoder.MIN_QUALITY && level <= BrotliEncoder.MAX_QUALITY) {
      return level;
    }
    int q = level >= 0 && level < BrotliEncoder.MIN_QUALITY
      ? BrotliEncoder.MIN_QUALITY
      : BrotliEncoder.MAX_QUALITY;
    if (WARNED_LEVEL.compareAndSet(false, true)) {
      LOG.warn("Brotli level {} from {} is written at quality {}: {} writes qualities {} to {}",
        level, BROTLI_LEVEL_KEY, q, BrotliCodec.class.getName(), BrotliEncoder.MIN_QUALITY,
        BrotliEncoder.MAX_QUALITY);
    }
    return q;
  }

  /**
   * Returns the configured window size in bits, with -1 selecting the default.
   * @throws IllegalArgumentException if the window size is not -1 or from 10 to 24
   */
  static int getWindow(Configuration conf) {
    int window = conf.getInt(BROTLI_WINDOW_KEY, BROTLI_WINDOW_DEFAULT);
    if (window == -1) {
      return BROTLI_WINDOW_DEFAULT;
    }
    if (window < BrotliEncoder.MIN_WINDOW_BITS || window > BrotliEncoder.MAX_WINDOW_BITS) {
      throw new IllegalArgumentException(
        "Illegal Brotli window size " + window + " for " + BROTLI_WINDOW_KEY + "; sizes are -1 and "
          + BrotliEncoder.MIN_WINDOW_BITS + " to " + BrotliEncoder.MAX_WINDOW_BITS + " bits");
    }
    return window;
  }
}
