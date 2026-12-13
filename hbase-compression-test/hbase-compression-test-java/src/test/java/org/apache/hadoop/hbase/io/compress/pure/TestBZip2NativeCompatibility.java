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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.HadoopCodecCompatibilityTestBase;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.bzip2.Bzip2Compressor;
import org.apache.hadoop.io.compress.bzip2.Bzip2Factory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verify that data written by Hadoop's BZip2Codec with its native implementation, which uses
 * libbz2, can be read by HBase's Java bzip2 codec, and the reverse, at several sizes, including
 * inputs of several bzip2 blocks, and at several block sizes.
 * <p>
 * Skipped unless Hadoop's native bzip2 support is loaded, which requires the Hadoop native library
 * on the library path and the system bzip2 library.
 */
@Tag(MediumTests.TAG)
public class TestBZip2NativeCompatibility extends HadoopCodecCompatibilityTestBase {

  private static final String HADOOP_CODEC = "org.apache.hadoop.io.compress.BZip2Codec";

  @BeforeAll
  public static void requireNative() {
    assumeTrue(Bzip2Factory.isNativeBzip2Loaded(conf()),
      "Hadoop native bzip2 support is not loaded");
  }

  private static List<byte[]> inputs() {
    List<byte[]> inputs = new ArrayList<>();
    inputs.add(new byte[0]);
    inputs.add(new byte[] { 42 });
    inputs.add(smallInput());
    inputs.add(zipf(64 * 1024, 2, 1L));
    inputs.add(randomInput(100 * 1024, 2L));
    inputs.add(zipf(1024 * 1024, 2, 3L));
    // More than two 900 KB bzip2 blocks
    inputs.add(zipf(2 * 1024 * 1024 + 500 * 1024, 3, 4L));
    // Long runs, and a block of a single byte value, which bzip2 encodes before block sorting
    byte[] runs = new byte[1024 * 1024];
    for (int i = 0; i < runs.length; i++) {
      runs[i] = (byte) ((i / 1000) % 3);
    }
    inputs.add(runs);
    inputs.add(new byte[300 * 1024]);
    // Highly repetitive, which the main block sort hands to the fallback sort
    byte[] repetitive = new byte[1024 * 1024];
    byte[] pattern = "abcdefghij".getBytes(StandardCharsets.US_ASCII);
    for (int i = 0; i < repetitive.length; i++) {
      repetitive[i] = pattern[i % pattern.length];
    }
    inputs.add(repetitive);
    return inputs;
  }

  private static Configuration conf(int blockSize) {
    Configuration conf = conf();
    conf.setInt(BZip2Codec.BZIP2_BLOCK_SIZE_KEY, blockSize);
    conf.setInt(BZip2Codec.HADOOP_BZIP2_BLOCK_SIZE_KEY, blockSize);
    return conf;
  }

  @Test
  public void testNativeCompressorIsUsed() throws Exception {
    CompressionCodec hadoop = newCodec(HADOOP_CODEC, conf());
    Compressor compressor = hadoop.createCompressor();
    assertEquals(Bzip2Compressor.class, compressor.getClass());
  }

  @Test
  public void testInterchangeable() throws Exception {
    for (int blockSize : new int[] { 1, 5, 9 }) {
      CompressionCodec hadoop = newCodec(HADOOP_CODEC, conf(blockSize));
      CompressionCodec hbase = newCodec(BZip2Codec.class.getName(), conf(blockSize));
      for (byte[] input : inputs()) {
        String what = "block size " + blockSize + ", input of " + input.length;
        byte[] fromHBase = compress(hbase, input, input.length);
        assertEquals("BZh" + blockSize, new String(fromHBase, 0, 4, StandardCharsets.US_ASCII),
          what);
        assertArrayEquals(input, decompress(hadoop, fromHBase, input.length),
          what + ", HBase -> native");
        byte[] fromHadoop = compress(hadoop, input, input.length);
        assertArrayEquals(input, decompress(hbase, fromHadoop, input.length),
          what + ", native -> HBase");
      }
    }
  }

  @Test
  public void testManySmallWrites() throws Exception {
    CompressionCodec hadoop = newCodec(HADOOP_CODEC, conf());
    CompressionCodec hbase = newCodec(BZip2Codec.class.getName(), conf());
    byte[] input = zipf(2 * 1024 * 1024, 2, 5L);
    assertArrayEquals(input, decompress(hadoop, compress(hbase, input, WRITE_SIZE), input.length),
      "HBase -> native");
    assertArrayEquals(input, decompress(hbase, compress(hadoop, input, WRITE_SIZE), input.length),
      "native -> HBase");
  }

  /**
   * Streams written one after another, each completed with finish, as the WAL value compression
   * writes them. Each codec reads them all from one input.
   */
  @Test
  public void testConcatenatedStreams() throws Exception {
    CompressionCodec hadoop = newCodec(HADOOP_CODEC, conf());
    CompressionCodec hbase = newCodec(BZip2Codec.class.getName(), conf());
    List<byte[]> parts = new ArrayList<>();
    parts.add(smallInput());
    parts.add(zipf(100 * 1024, 2, 6L));
    parts.add(zipf(1024 * 1024 + 7, 2, 7L));
    parts.add(randomInput(1000, 8L));
    ByteArrayOutputStream all = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      all.write(part);
    }
    byte[] expected = all.toByteArray();
    for (CompressionCodec writer : new CompressionCodec[] { hadoop, hbase }) {
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      CompressionOutputStream out = writer.createOutputStream(baos, writer.createCompressor());
      for (byte[] part : parts) {
        out.write(part);
        out.finish();
        out.resetState();
      }
      byte[] compressed = baos.toByteArray();
      String what = writer.getClass().getName();
      for (CompressionCodec reader : new CompressionCodec[] { hadoop, hbase }) {
        assertArrayEquals(expected, decompress(reader, compressed, expected.length),
          what + " -> " + reader.getClass().getName());
      }
    }
  }
}
