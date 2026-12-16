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
import java.nio.ByteBuffer;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Building blocks for codecs in other packages that write and read exactly what {@link SnappyCodec}
 * does with other Snappy block kernels, such as the native kernels of hbase-compression-native: the
 * settings of {@link SnappyCodec} such a codec reads, and the Hadoop compressor and decompressor
 * over any Snappy block kernel.
 */
@InterfaceAudience.Private
public final class SnappyCodecSupport {

  private SnappyCodecSupport() {
  }

  /** Returns the buffer size {@link SnappyCodec} uses with this configuration. */
  public static int getBufferSize(Configuration conf) {
    return SnappyCodec.getBufferSize(conf);
  }

  /**
   * Returns whether this configuration allows ByteBuff decompression when no HFile context says
   * otherwise, as for {@link SnappyCodec}.
   */
  public static boolean isAllowByteBuffDecompression(Configuration conf) {
    return PureHFileDecompressionContext.isAllowByteBuffDecompression(conf,
      SnappyCodec.SNAPPY_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY);
  }

  /**
   * The Hadoop compressor of {@link SnappyCodec}, over any Snappy block kernel. Abstract, so that
   * each codec has its own class and the codec pool never mixes its instances with those of another
   * codec.
   */
  @InterfaceAudience.Private
  public abstract static class KernelCompressor extends HadoopCompressor<Compressor> {

    protected KernelCompressor(Compressor kernel, int bufferSize) {
      super(kernel, bufferSize);
    }

    @Override
    final int getLevel(Configuration conf) {
      return 0;
    }

    @Override
    final int getBufferSize(Configuration conf) {
      return SnappyCodec.getBufferSize(conf);
    }
  }

  /**
   * The Hadoop decompressor of {@link SnappyCodec}, over any Snappy block kernel, with the same
   * limits on a chunk (see {@link ChunkLimits}). Abstract for the same reason as
   * {@link KernelCompressor}.
   */
  @InterfaceAudience.Private
  public abstract static class KernelDecompressor extends HadoopDecompressor<Decompressor> {

    protected KernelDecompressor(Decompressor kernel, int bufferSize) {
      super(kernel, bufferSize, SnappyCodec.SNAPPY_BUFFER_SIZE_KEY);
    }

    @Override
    final int getDecompressedLength(ByteBuffer input) throws IOException {
      return DecompressedLength.snappy(input);
    }

    @Override
    final boolean isDecompressedLengthRecorded(ByteBuffer input) {
      return true;
    }
  }
}
