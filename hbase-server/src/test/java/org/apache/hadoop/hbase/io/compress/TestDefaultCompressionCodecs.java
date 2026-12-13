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
package org.apache.hadoop.hbase.io.compress;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.hbase.HBaseTestingUtil;
import org.apache.hadoop.hbase.testclassification.IOTests;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Algorithms whose default codec is one of HBase's Java codecs, which hbase-server depends on, are
 * available wherever hbase-server is, with no other configuration.
 */
@Tag(IOTests.TAG)
@Tag(SmallTests.TAG)
public class TestDefaultCompressionCodecs extends HFileTestBase {

  private static final String JAVA_CODEC_PACKAGE = "org.apache.hadoop.hbase.io.compress.pure";

  @BeforeAll
  public static void setUpBeforeClass() throws Exception {
    // The Java codecs currently run only on little-endian platforms and are not the defaults
    // elsewhere
    assumeTrue(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN,
      "The Java codecs are the defaults only on little-endian platforms");
    HFileTestBase.setUpBeforeClass();
  }

  @Test
  public void testSnappy() throws Exception {
    defaultCodecTest(Compression.Algorithm.SNAPPY);
  }

  @Test
  public void testLz4() throws Exception {
    defaultCodecTest(Compression.Algorithm.LZ4);
  }

  private void defaultCodecTest(Compression.Algorithm algo) throws Exception {
    // The configured codec, without a reload, is the Java codec
    Compressor compressor = algo.getCompressor();
    Decompressor decompressor = algo.getDecompressor();
    try {
      assertTrue(compressor.getClass().getName().startsWith(JAVA_CODEC_PACKAGE + "."),
        algo + " compressor is " + compressor.getClass().getName());
      assertTrue(decompressor.getClass().getName().startsWith(JAVA_CODEC_PACKAGE + "."),
        algo + " decompressor is " + decompressor.getClass().getName());
    } finally {
      algo.returnCompressor(compressor);
      algo.returnDecompressor(decompressor);
    }

    // Tests that enumerate the supported algorithms pick it up
    List<Compression.Algorithm> supported =
      Arrays.asList(HBaseTestingUtil.getSupportedCompressionAlgorithms());
    LOG.info("Supported compression algorithms: {}", supported);
    assertTrue(supported.contains(algo), algo + " is not in " + supported);

    // An HFile can be written and read with it
    Path path = new Path(TEST_UTIL.getDataTestDir(),
      HBaseTestingUtil.getRandomUUID().toString() + "." + algo.getName() + ".hfile");
    doTest(TEST_UTIL.getConfiguration(), path, algo);
  }
}
