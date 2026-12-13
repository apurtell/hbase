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

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.util.ClassSize;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Holds the HFile-level setting used by the ByteBuff decompressors of the Java codecs: whether
 * HFile blocks may be decompressed directly between ByteBuffs. The setting is read once when an
 * HFile is opened, from the configuration key the codec names, and passed to the decompressor for
 * every block. The codecs share the two possible instances, which hold no other state.
 */
@InterfaceAudience.Private
public final class AircompressorHFileDecompressionContext
  extends Compression.HFileDecompressionContext {

  public static final long FIXED_OVERHEAD =
    ClassSize.estimateBase(AircompressorHFileDecompressionContext.class, false);

  /** ByteBuff decompression is on unless configured off, as for the other codecs that offer it. */
  public static final boolean ALLOW_BYTE_BUFF_DECOMPRESSION_DEFAULT = true;

  private static final AircompressorHFileDecompressionContext ALLOWED =
    new AircompressorHFileDecompressionContext(true);
  private static final AircompressorHFileDecompressionContext NOT_ALLOWED =
    new AircompressorHFileDecompressionContext(false);

  private final boolean allowByteBuffDecompression;

  private AircompressorHFileDecompressionContext(boolean allowByteBuffDecompression) {
    this.allowByteBuffDecompression = allowByteBuffDecompression;
  }

  public boolean isAllowByteBuffDecompression() {
    return allowByteBuffDecompression;
  }

  /** Whether the given configuration allows ByteBuff decompression, under the given key. */
  static boolean isAllowByteBuffDecompression(Configuration conf, String key) {
    return conf.getBoolean(key, ALLOW_BYTE_BUFF_DECOMPRESSION_DEFAULT);
  }

  /** Returns the context for the given configuration, reading the setting under the given key. */
  static AircompressorHFileDecompressionContext fromConfiguration(Configuration conf, String key) {
    return isAllowByteBuffDecompression(conf, key) ? ALLOWED : NOT_ALLOWED;
  }

  @Override
  public void close() {
  }

  @Override
  public long heapSize() {
    return FIXED_OVERHEAD;
  }

  @Override
  public String toString() {
    return "AircompressorHFileDecompressionContext{allowByteBuffDecompression="
      + allowByteBuffDecompression + '}';
  }
}
