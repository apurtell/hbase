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

import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.HadoopCodecCompatibilityTestBase;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verify that data written by Hadoop's Snappy codec can be read by HBase's Java Snappy codec, and
 * the reverse, at the codec level and through the compression algorithm streams used for HFile
 * blocks and WAL values.
 * <p>
 * The two codecs use different compressor implementations, so their compressed bytes differ even
 * where the input fits in one chunk. The block format is the same.
 */
@Tag(MediumTests.TAG)
public class TestSnappyHadoopCompatibility extends HadoopCodecCompatibilityTestBase {

  private static final String HADOOP_CODEC = "org.apache.hadoop.io.compress.SnappyCodec";
  private static final String HBASE_CODEC = SnappyCodec.class.getName();

  @Test
  public void testCodecsInterchangeable() throws Exception {
    codecsInterchangeableTest(newCodec(HADOOP_CODEC, conf()), newCodec(HBASE_CODEC, conf()));
  }

  @Test
  public void testSameFramingForSmallInput() throws Exception {
    sameFramingTest(newCodec(HADOOP_CODEC, conf()), newCodec(HBASE_CODEC, conf()));
  }

  @Test
  public void testAlgorithmStreamsInterchangeable() throws Exception {
    algorithmStreamsInterchangeableTest(Compression.Algorithm.SNAPPY,
      Compression.SNAPPY_CODEC_CLASS_KEY, HADOOP_CODEC, HBASE_CODEC);
  }
}
