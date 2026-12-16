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
import org.apache.hadoop.hbase.io.compress.natives.snappy.SnappyNativeCompressor;
import org.apache.hadoop.hbase.io.compress.natives.snappy.SnappyNativeDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.SnappyCodec;
import org.apache.hadoop.hbase.io.compress.pure.SnappyCodecSupport;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The Snappy codec with the kernels of the native compression library of this module. It writes and
 * reads the format {@link SnappyCodec} does, and inherits its configuration, framing and streams;
 * only the kernels differ. Opt in by configuring this class as the Snappy codec,
 * {@code hbase.io.compress.snappy.codec}.
 * <p>
 * The choice of native or Java kernel per direction, and what happens when the native library is
 * unavailable, are the settings every codec with native kernels shares; see {@link NativeKernels}.
 * Native kernels leave short inputs to the Java kernels, below the sizes {@link NativeKernels}
 * gives for Snappy. The settings of {@link SnappyCodec} apply unchanged,
 * {@code hbase.io.compress.snappy.buffersize} among them. Compressors and decompressors keep the
 * kernel chosen when they were created. Their classes are this codec's own, so the codec pool never
 * mixes them with those of {@link SnappyCodec}.
 * <p>
 * The native encoder is the library's own: its output is valid Snappy that every Snappy decoder
 * reads, though not necessarily byte for byte that of the Java encoder.
 */
@InterfaceAudience.Private
public class SnappyNativeCodec extends SnappyCodec {

  private boolean nativeCompress;
  private boolean nativeDecompress;

  public SnappyNativeCodec() {
    super();
    configureKernels(getConf());
  }

  @Override
  public void setConf(Configuration conf) {
    super.setConf(conf);
    configureKernels(conf);
  }

  private void configureKernels(Configuration conf) {
    NativeKernels kernels = NativeKernels.select(conf, "Snappy");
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
      ? new SizeRoutedCompressor(new SnappyCompressor(),
        new SnappyNativeCompressor(NativeCompressionLibrary.snappy()),
        NativeKernels.SNAPPY_NATIVE_COMPRESS_MIN)
      : new SnappyCompressor();
  }

  private Decompressor decompressorKernel() {
    return nativeDecompress
      ? new SizeRoutedDecompressor(new SnappyDecompressor(),
        new SnappyNativeDecompressor(NativeCompressionLibrary.snappy()),
        NativeKernels.SNAPPY_NATIVE_DECOMPRESS_MIN)
      : new SnappyDecompressor();
  }

  @Override
  public org.apache.hadoop.io.compress.Compressor createCompressor() {
    return new HadoopSnappyNativeCompressor(compressorKernel(),
      SnappyCodecSupport.getBufferSize(getConf()));
  }

  @Override
  public org.apache.hadoop.io.compress.Decompressor createDecompressor() {
    return new HadoopSnappyNativeDecompressor(decompressorKernel(),
      SnappyCodecSupport.getBufferSize(getConf()));
  }

  @Override
  public Class<? extends org.apache.hadoop.io.compress.Compressor> getCompressorType() {
    return HadoopSnappyNativeCompressor.class;
  }

  @Override
  public Class<? extends org.apache.hadoop.io.compress.Decompressor> getDecompressorType() {
    return HadoopSnappyNativeDecompressor.class;
  }

  @Override
  public Class<? extends ByteBuffDecompressor> getByteBuffDecompressorType() {
    return SnappyNativeByteBuffDecompressor.class;
  }

  @Override
  public ByteBuffDecompressor createByteBuffDecompressor() {
    return new SnappyNativeByteBuffDecompressor(decompressorKernel(), nativeDecompress,
      SnappyCodecSupport.isAllowByteBuffDecompression(getConf()));
  }

  /** The Hadoop compressor of this codec, over the native or the Java kernel. */
  @InterfaceAudience.Private
  public static final class HadoopSnappyNativeCompressor
    extends SnappyCodecSupport.KernelCompressor {

    HadoopSnappyNativeCompressor(Compressor kernel, int bufferSize) {
      super(kernel, bufferSize);
    }
  }

  /** The Hadoop decompressor of this codec, over the native or the Java kernel. */
  @InterfaceAudience.Private
  public static final class HadoopSnappyNativeDecompressor
    extends SnappyCodecSupport.KernelDecompressor {

    HadoopSnappyNativeDecompressor(Decompressor kernel, int bufferSize) {
      super(kernel, bufferSize);
    }
  }
}
