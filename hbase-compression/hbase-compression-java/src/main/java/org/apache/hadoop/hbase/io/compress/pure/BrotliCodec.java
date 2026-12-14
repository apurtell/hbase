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
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressionCodec;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * A Brotli codec that reads with a pure Java decoder and does not write.
 * <p>
 * It reads the data that HBase's Brotli codec, {@code org.apache.hadoop.hbase.io.compress.brotli.
 * BrotliCodec}, writes: Hadoop's block stream framing, in which each compressed chunk is one
 * complete Brotli stream. It needs no native library, so a process that only reads Brotli data,
 * such as a tool or a MapReduce job reading HFiles, can read it where Brotli4j's native library is
 * not available, by setting {@code hbase.io.compress.brotli.codec} to this class. HFile blocks are
 * decompressed directly between ByteBuffs, as with the other codecs in this module, unless
 * {@code hbase.io.compress.brotli.allowByteBuffDecompression} is false.
 * <p>
 * Compression is not available: {@link #createCompressor()} and the output stream methods throw
 * {@link UnsupportedOperationException}, so a process that writes Brotli data must use HBase's
 * Brotli4j codec.
 */
@InterfaceAudience.Private
public class BrotliCodec implements Configurable, CompressionCodec, ByteBuffDecompressionCodec {

  public static final String BROTLI_BUFFER_SIZE_KEY = "hbase.io.compress.brotli.buffersize";
  public static final int BROTLI_BUFFER_SIZE_DEFAULT = 256 * 1024;
  public static final String BROTLI_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY =
    "hbase.io.compress.brotli.allowByteBuffDecompression";

  static final String NO_COMPRESSION = "The pure Java Brotli codec " + BrotliCodec.class.getName()
    + " only decompresses. To compress with Brotli, use"
    + " org.apache.hadoop.hbase.io.compress.brotli.BrotliCodec, from hbase-compression-brotli,"
    + " which needs Brotli4j's native library";

  private Configuration conf;
  private int bufferSize;

  public BrotliCodec() {
    conf = new Configuration();
    bufferSize = getBufferSize(conf);
  }

  @Override
  public Configuration getConf() {
    return conf;
  }

  @Override
  public void setConf(Configuration conf) {
    this.conf = conf;
    this.bufferSize = getBufferSize(conf);
  }

  /** Not supported: this codec only decompresses. */
  @Override
  public Compressor createCompressor() {
    throw new UnsupportedOperationException(NO_COMPRESSION);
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
    return BlockDecompressorStreams.create(in, d, bufferSize);
  }

  /** Not supported: this codec only decompresses. */
  @Override
  public CompressionOutputStream createOutputStream(OutputStream out) throws IOException {
    throw new UnsupportedOperationException(NO_COMPRESSION);
  }

  /** Not supported: this codec only decompresses. */
  @Override
  public CompressionOutputStream createOutputStream(OutputStream out, Compressor c)
    throws IOException {
    throw new UnsupportedOperationException(NO_COMPRESSION);
  }

  /**
   * Returns the {@link Compressor} interface, the type of no compressor that exists, so that a
   * compressor pool keyed by type has none to lend and asks {@link #createCompressor()}, which says
   * that compression is not available.
   */
  @Override
  public Class<? extends Compressor> getCompressorType() {
    return Compressor.class;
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
}
