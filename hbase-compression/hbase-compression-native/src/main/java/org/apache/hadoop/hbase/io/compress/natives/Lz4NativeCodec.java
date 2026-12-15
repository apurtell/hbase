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
package org.apache.hadoop.hbase.io.compress.natives;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary;
import org.apache.hadoop.hbase.io.compress.natives.lz4.Lz4NativeCompressor;
import org.apache.hadoop.hbase.io.compress.natives.lz4.Lz4NativeDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.Lz4Codec;
import org.apache.hadoop.hbase.io.compress.pure.Lz4CodecSupport;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The LZ4 codec with the kernels of the native compression library of this module. It writes and
 * reads exactly what {@link Lz4Codec} does, and inherits its configuration, framing and streams;
 * only the kernels differ. Opt in by configuring this class as the LZ4 codec,
 * {@code hbase.io.compress.lz4.codec}.
 * <p>
 * The choice of native or Java kernel per direction, and what happens when the native library is
 * unavailable, are the settings every codec with native kernels shares; see {@link NativeKernels}.
 * Native kernels leave short inputs to the Java kernels, below the sizes {@link NativeKernels}
 * gives for LZ4. The settings of {@link Lz4Codec} apply unchanged,
 * {@code hbase.io.compress.lz4.buffersize} among them. Compressors and decompressors keep the
 * kernel chosen when they were created. Their classes are this codec's own, so the codec pool never
 * mixes them with those of {@link Lz4Codec}.
 * <p>
 * Only the LZ4 fast compressor is used: the LZ4 codecs have no level setting.
 */
@InterfaceAudience.Private
public class Lz4NativeCodec extends Lz4Codec {

  private boolean nativeCompress;
  private boolean nativeDecompress;

  public Lz4NativeCodec() {
    super();
    configureKernels(getConf());
  }

  @Override
  public void setConf(Configuration conf) {
    super.setConf(conf);
    configureKernels(conf);
  }

  private void configureKernels(Configuration conf) {
    NativeKernels kernels = NativeKernels.select(conf, "LZ4");
    this.nativeCompress = kernels.compress();
    this.nativeDecompress = kernels.decompress();
  }

  /** Whether new compressors use the native kernel. */
  public boolean isNativeCompress() {
    return nativeCompress;
  }

  /** Whether new decompressors use the native kernel. */
  public boolean isNativeDecompress() {
    return nativeDecompress;
  }

  private Compressor compressorKernel() {
    return nativeCompress
      ? new SizeRoutedCompressor(new Lz4Compressor(),
        new Lz4NativeCompressor(NativeCompressionLibrary.lz4()),
        NativeKernels.LZ4_NATIVE_COMPRESS_MIN)
      : new Lz4Compressor();
  }

  private Decompressor decompressorKernel() {
    return nativeDecompress
      ? new SizeRoutedDecompressor(new Lz4Decompressor(),
        new Lz4NativeDecompressor(NativeCompressionLibrary.lz4()),
        NativeKernels.LZ4_NATIVE_DECOMPRESS_MIN)
      : new Lz4Decompressor();
  }

  @Override
  public org.apache.hadoop.io.compress.Compressor createCompressor() {
    return new HadoopLz4NativeCompressor(compressorKernel(),
      Lz4CodecSupport.getBufferSize(getConf()));
  }

  @Override
  public org.apache.hadoop.io.compress.Decompressor createDecompressor() {
    return new HadoopLz4NativeDecompressor(decompressorKernel(),
      Lz4CodecSupport.getBufferSize(getConf()));
  }

  @Override
  public Class<? extends org.apache.hadoop.io.compress.Compressor> getCompressorType() {
    return HadoopLz4NativeCompressor.class;
  }

  @Override
  public Class<? extends org.apache.hadoop.io.compress.Decompressor> getDecompressorType() {
    return HadoopLz4NativeDecompressor.class;
  }

  @Override
  public Class<? extends ByteBuffDecompressor> getByteBuffDecompressorType() {
    return Lz4NativeByteBuffDecompressor.class;
  }

  @Override
  public ByteBuffDecompressor createByteBuffDecompressor() {
    return new Lz4NativeByteBuffDecompressor(decompressorKernel(), nativeDecompress,
      Lz4CodecSupport.isAllowByteBuffDecompression(getConf()));
  }

  /** The Hadoop compressor of this codec, over the native or the Java kernel. */
  @InterfaceAudience.Private
  public static final class HadoopLz4NativeCompressor extends Lz4CodecSupport.KernelCompressor {

    HadoopLz4NativeCompressor(Compressor kernel, int bufferSize) {
      super(kernel, bufferSize);
    }
  }

  /** The Hadoop decompressor of this codec, over the native or the Java kernel. */
  @InterfaceAudience.Private
  public static final class HadoopLz4NativeDecompressor extends Lz4CodecSupport.KernelDecompressor {

    HadoopLz4NativeDecompressor(Decompressor kernel, int bufferSize) {
      super(kernel, bufferSize);
    }
  }
}
