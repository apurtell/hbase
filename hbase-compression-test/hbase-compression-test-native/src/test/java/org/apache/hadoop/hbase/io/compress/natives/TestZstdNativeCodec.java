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

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.CompressionTestBase;
import org.apache.hadoop.hbase.io.compress.pure.ZstdCodec;
import org.apache.hadoop.hbase.io.compress.pure.ZstdFormat;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The codec cases of the Zstandard codec with {@link ZstdNativeCodec} and the native kernels in
 * both directions, in both formats and at several levels. Skipped without the native library, or
 * failed with {@code hbase.test.native.required}.
 */
@Tag(SmallTests.TAG)
public class TestZstdNativeCodec extends CompressionTestBase {

  @BeforeAll
  public static void checkNative() {
    NativeTestSupport.assumeNative();
  }

  private static ZstdNativeCodec newCodec(String format, int level, boolean checksum) {
    Configuration conf = NativeTestSupport.requireNative(new Configuration());
    conf.set(ZstdFormat.ZSTD_FORMAT_KEY, format);
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, level);
    conf.setBoolean(ZstdCodec.ZSTD_CHECKSUM_KEY, checksum);
    ZstdNativeCodec codec = new ZstdNativeCodec();
    codec.setConf(conf);
    assertTrue(codec.isNativeCompress() && codec.isNativeDecompress());
    return codec;
  }

  private static ZstdNativeCodec[] codecs() {
    return new ZstdNativeCodec[] { newCodec(ZstdFormat.BLOCK, 3, false),
      newCodec(ZstdFormat.BLOCK, 1, true), newCodec(ZstdFormat.FRAME, 3, false),
      newCodec(ZstdFormat.FRAME, -5, true), newCodec(ZstdFormat.BLOCK, 19, false) };
  }

  @Test
  public void testZstdNativeCodecSmall() throws Exception {
    for (ZstdNativeCodec codec : codecs()) {
      codecSmallTest(codec);
    }
  }

  @Test
  public void testZstdNativeCodecSmallOutputBuffer() throws Exception {
    for (ZstdNativeCodec codec : codecs()) {
      codecSmallOutputBufferTest(codec);
    }
  }

  @Test
  public void testZstdNativeCodecLarge() throws Exception {
    for (ZstdNativeCodec codec : codecs()) {
      codecLargeTest(codec, 1.1); // poor compressability
      codecLargeTest(codec, 2);
      codecLargeTest(codec, 10); // high compressability
    }
  }

  @Test
  public void testZstdNativeCodecVeryLarge() throws Exception {
    codecVeryLargeTest(newCodec(ZstdFormat.BLOCK, 3, false), 3); // like text
    codecVeryLargeTest(newCodec(ZstdFormat.FRAME, 1, true), 3);
  }
}
