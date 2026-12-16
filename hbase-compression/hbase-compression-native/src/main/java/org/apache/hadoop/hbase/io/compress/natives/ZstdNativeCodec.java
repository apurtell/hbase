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
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.ZstdJniKernel;
import org.apache.hadoop.hbase.io.compress.natives.zstd.ZstdNativeCompressor;
import org.apache.hadoop.hbase.io.compress.natives.zstd.ZstdNativeDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.ZstdCodec;
import org.apache.hadoop.hbase.io.compress.pure.ZstdCodecSupport;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdTuning;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The Zstandard codec with the kernels of the native compression library of this module. It writes
 * and reads the formats of {@link ZstdCodec}, and inherits its configuration, framing, streams and
 * limits; only the kernels differ. Opt in by configuring this class as the Zstandard codec,
 * {@code hbase.io.compress.zstd.codec}.
 * <p>
 * The output is not byte for byte that of {@link ZstdCodec}, but it is the same format: data
 * written by either codec, by the zstd-jni codec or by Hadoop's native codec is read by all of
 * them. By default the codec writes the block format; with {@code hbase.io.compress.zstd.format}
 * set to {@code frame} it writes plain Zstandard frames, one frame for each buffer of data, each
 * recording its content size (see {@link ZstdCodecSupport}). Reading detects the format as
 * {@link ZstdCodec} does. The native kernel decompresses the block format and, for HFile blocks,
 * the frame format; the input streams read the frame format with {@link ZstdCodec}'s Java decoder.
 * <p>
 * The settings of {@link ZstdCodec} apply, with one exception: the level, from
 * {@code hbase.io.compress.zstd.level}; the content checksum,
 * {@code hbase.io.compress.zstd.checksum}; the buffer size,
 * {@code hbase.io.compress.zstd.buffersize}; and whether HFile blocks are decompressed between
 * ByteBuffs. The native kernel compresses with the level's own parameters, those of the reference
 * implementation: {@code hbase.io.compress.zstd.tuning} and the tuning keys it governs do not apply
 * to it, and apply only when the codec falls back to the Java kernel. Every level the Java codec
 * accepts is accepted and taken the same way: 0 is the default level, 3, and levels above 22
 * compress as 22.
 * <p>
 * The choice of native or Java kernel per direction, and what happens when the native library is
 * unavailable, are the settings every codec with native kernels shares; see {@link NativeKernels}.
 * Compressors and decompressors keep the kernel chosen when they were created. Their classes are
 * this codec's own, so the codec pool never mixes them with those of {@link ZstdCodec}.
 */
@InterfaceAudience.Private
public class ZstdNativeCodec extends ZstdCodec {

  private boolean nativeCompress;
  private boolean nativeDecompress;

  public ZstdNativeCodec() {
    super();
    configureKernels(getConf());
  }

  @Override
  public void setConf(Configuration conf) {
    super.setConf(conf);
    configureKernels(conf);
  }

  private void configureKernels(Configuration conf) {
    NativeKernels kernels = NativeKernels.select(conf, "Zstandard");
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

  private static Compressor compressorKernel(boolean nativeKernel, int level, boolean checksum,
    ZstdTuning tuning) {
    return nativeKernel
      ? new ZstdNativeCompressor(NativeCompressionLibrary.zstd(level, checksum))
      : ZstdCodecSupport.newJavaCompressor(level, checksum, tuning);
  }

  private Decompressor decompressorKernel() {
    // The decoder does not depend on the level
    return nativeDecompress
      ? new ZstdNativeDecompressor(
        NativeCompressionLibrary.zstd(ZstdJniKernel.LEVEL_DEFAULT, false))
      : new ZstdDecompressor();
  }

  @Override
  public org.apache.hadoop.io.compress.Compressor createCompressor() {
    Configuration conf = getConf();
    int level = ZstdCodecSupport.getLevel(conf);
    boolean checksum = ZstdCodecSupport.getChecksum(conf);
    ZstdTuning tuning = ZstdCodecSupport.getTuning(conf);
    return new HadoopZstdNativeCompressor(nativeCompress,
      compressorKernel(nativeCompress, level, checksum, tuning),
      ZstdCodecSupport.getBufferSize(conf), level, checksum, tuning);
  }

  @Override
  public org.apache.hadoop.io.compress.Decompressor createDecompressor() {
    return new HadoopZstdNativeDecompressor(decompressorKernel(),
      ZstdCodecSupport.getBufferSize(getConf()));
  }

  @Override
  public Class<? extends org.apache.hadoop.io.compress.Compressor> getCompressorType() {
    return HadoopZstdNativeCompressor.class;
  }

  @Override
  public Class<? extends org.apache.hadoop.io.compress.Decompressor> getDecompressorType() {
    return HadoopZstdNativeDecompressor.class;
  }

  @Override
  public Class<? extends ByteBuffDecompressor> getByteBuffDecompressorType() {
    return ZstdNativeByteBuffDecompressor.class;
  }

  @Override
  public ByteBuffDecompressor createByteBuffDecompressor() {
    return new ZstdNativeByteBuffDecompressor(decompressorKernel(), nativeDecompress,
      ZstdCodecSupport.isAllowByteBuffDecompression(getConf()));
  }

  /** The Hadoop compressor of this codec, over the native or the Java kernel. */
  @InterfaceAudience.Private
  public static final class HadoopZstdNativeCompressor extends ZstdCodecSupport.KernelCompressor {

    private final boolean nativeKernel;

    HadoopZstdNativeCompressor(boolean nativeKernel, Compressor kernel, int bufferSize, int level,
      boolean checksum, ZstdTuning tuning) {
      super(kernel, bufferSize, level, checksum, tuning);
      this.nativeKernel = nativeKernel;
    }

    @Override
    protected Compressor createKernel(int level, boolean checksum, ZstdTuning tuning) {
      return compressorKernel(nativeKernel, level, checksum, tuning);
    }
  }

  /** The Hadoop decompressor of this codec, over the native or the Java kernel. */
  @InterfaceAudience.Private
  public static final class HadoopZstdNativeDecompressor
    extends ZstdCodecSupport.KernelDecompressor {

    HadoopZstdNativeDecompressor(Decompressor kernel, int bufferSize) {
      super(kernel, bufferSize);
    }
  }
}
