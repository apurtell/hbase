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
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The codec cases of the Snappy codec with {@link SnappyNativeCodec} and the native kernels in both
 * directions. Skipped without the native library, or failed with
 * {@code hbase.test.native.required}.
 */
@Tag(SmallTests.TAG)
public class TestSnappyNativeCodec extends CompressionTestBase {

  @BeforeAll
  public static void checkNative() {
    NativeTestSupport.assumeNative();
  }

  private static SnappyNativeCodec newCodec() {
    SnappyNativeCodec codec = new SnappyNativeCodec();
    codec.setConf(NativeTestSupport.requireNative(new Configuration()));
    assertTrue(codec.isNativeCompress() && codec.isNativeDecompress());
    return codec;
  }

  @Test
  public void testSnappyNativeCodecSmall() throws Exception {
    codecSmallTest(newCodec());
  }

  @Test
  public void testSnappyNativeCodecSmallOutputBuffer() throws Exception {
    codecSmallOutputBufferTest(newCodec());
  }

  @Test
  public void testSnappyNativeCodecLarge() throws Exception {
    codecLargeTest(newCodec(), 1.1); // poor compressability, expansion with this codec
    codecLargeTest(newCodec(), 2);
    codecLargeTest(newCodec(), 10); // high compressability
  }

  @Test
  public void testSnappyNativeCodecVeryLarge() throws Exception {
    codecVeryLargeTest(newCodec(), 3); // like text
  }
}
