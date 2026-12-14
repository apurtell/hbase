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
package org.apache.hadoop.hbase.io.compress.conformance;

import org.apache.hadoop.hbase.io.compress.Compression;

/**
 * The algorithms the conformance suite covers, with the configuration keys HBase and Hadoop use for
 * each.
 */
public enum Algo {
  SNAPPY(Compression.Algorithm.SNAPPY, Compression.SNAPPY_CODEC_CLASS_KEY,
    "hbase.io.compress.snappy.buffersize", "io.compression.codec.snappy.buffersize",
    "hbase.io.compress.snappy.allowByteBuffDecompression"),
  LZ4(Compression.Algorithm.LZ4, Compression.LZ4_CODEC_CLASS_KEY,
    "hbase.io.compress.lz4.buffersize", "io.compression.codec.lz4.buffersize",
    "hbase.io.compress.lz4.allowByteBuffDecompression"),
  LZO(Compression.Algorithm.LZO, Compression.LZO_CODEC_CLASS_KEY,
    "hbase.io.compress.lzo.buffersize", "io.compression.codec.lzo.buffersize",
    "hbase.io.compress.lzo.allowByteBuffDecompression"),
  ZSTD(Compression.Algorithm.ZSTD, Compression.ZSTD_CODEC_CLASS_KEY,
    "hbase.io.compress.zstd.buffersize", "io.compression.codec.zstd.buffersize",
    "hbase.io.compress.zstd.allowByteBuffDecompression"),
  /** bzip2 is a stream format with no codec buffer size and no ByteBuff decompression. */
  BZIP2(Compression.Algorithm.BZIP2, Compression.BZIP2_CODEC_CLASS_KEY, null, null, null),
  /** Hadoop has no Brotli codec, so there is no Hadoop buffer size key. */
  BROTLI(Compression.Algorithm.BROTLI, Compression.BROTLI_CODEC_CLASS_KEY,
    "hbase.io.compress.brotli.buffersize", null,
    "hbase.io.compress.brotli.allowByteBuffDecompression");

  private final Compression.Algorithm algorithm;
  private final String codecClassKey;
  private final String hbaseBufferSizeKey;
  private final String hadoopBufferSizeKey;
  private final String allowByteBuffKey;

  Algo(Compression.Algorithm algorithm, String codecClassKey, String hbaseBufferSizeKey,
    String hadoopBufferSizeKey, String allowByteBuffKey) {
    this.algorithm = algorithm;
    this.codecClassKey = codecClassKey;
    this.hbaseBufferSizeKey = hbaseBufferSizeKey;
    this.hadoopBufferSizeKey = hadoopBufferSizeKey;
    this.allowByteBuffKey = allowByteBuffKey;
  }

  public Compression.Algorithm getAlgorithm() {
    return algorithm;
  }

  /** The key that selects the codec class for the algorithm in {@link Compression.Algorithm}. */
  public String getCodecClassKey() {
    return codecClassKey;
  }

  /** The HBase codec buffer size key, or null if the algorithm's codecs have no buffer size. */
  public String getHBaseBufferSizeKey() {
    return hbaseBufferSizeKey;
  }

  /**
   * The Hadoop codec buffer size key, or null if the algorithm's codecs have no buffer size or
   * Hadoop has no codec for the algorithm.
   */
  public String getHadoopBufferSizeKey() {
    return hadoopBufferSizeKey;
  }

  /** The key that allows ByteBuff decompression with the Java codec, or null if there is none. */
  public String getAllowByteBuffKey() {
    return allowByteBuffKey;
  }

  /** Whether the algorithm's codecs frame their output with Hadoop's block streams. */
  public boolean isBlockFramed() {
    return hbaseBufferSizeKey != null;
  }
}
