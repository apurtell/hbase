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

import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.checkDecompress;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.util.ArrayList;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressionCodec;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.HadoopCodecCompatibilityTestBase;
import org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.Kind;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verify that data written by Hadoop's Snappy and LZ4 codecs can be read by the ByteBuff
 * decompressors of HBase's Java Snappy and LZ4 codecs, from and into single and multi-buffer
 * ByteBuffs on the heap and in direct memory, with the same result as Hadoop's own decompressor
 * stream.
 */
@Tag(MediumTests.TAG)
public class TestByteBuffDecompressionHadoopCompatibility extends HadoopCodecCompatibilityTestBase {

  private static List<byte[]> inputs() {
    List<byte[]> inputs = new ArrayList<>();
    inputs.add(smallInput());
    inputs.add(zipf(64 * 1024, 2, 4L));
    inputs.add(randomInput(64 * 1024, 5L));
    inputs.add(zipf(1024 * 1024, 3, 6L));
    return inputs;
  }

  private static void hadoopWrittenTest(String hadoopCodec, String hbaseCodec) throws Exception {
    Configuration conf = conf();
    CompressionCodec hadoop = newCodec(hadoopCodec, conf);
    ByteBuffDecompressor decompressor =
      ((ByteBuffDecompressionCodec) newCodec(hbaseCodec, conf)).createByteBuffDecompressor();
    int split = 0;
    for (byte[] data : inputs()) {
      for (int writeSize : new int[] { data.length, WRITE_SIZE }) {
        byte[] compressed = compress(hadoop, data, writeSize);
        byte[] expected = decompress(hadoop, compressed, data.length);
        assertArrayEquals(data, expected);
        for (Kind in : Kind.values()) {
          for (Kind out : Kind.values()) {
            checkDecompress(decompressor, compressed, expected, in, out, 0, split++,
              hadoopCodec + " length " + data.length + " write size " + writeSize + " from " + in
                + " to " + out);
          }
        }
      }
    }
    decompressor.close();
  }

  @Test
  public void testHadoopSnappyWritten() throws Exception {
    hadoopWrittenTest("org.apache.hadoop.io.compress.SnappyCodec", SnappyCodec.class.getName());
  }

  @Test
  public void testHadoopLz4Written() throws Exception {
    hadoopWrittenTest("org.apache.hadoop.io.compress.Lz4Codec", Lz4Codec.class.getName());
  }
}
