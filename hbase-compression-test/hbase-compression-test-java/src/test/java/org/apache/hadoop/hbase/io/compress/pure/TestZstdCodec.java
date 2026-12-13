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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.CompressionTestBase;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag(SmallTests.TAG)
public class TestZstdCodec extends CompressionTestBase {

  @Test
  public void testZstdCodecSmall() throws Exception {
    codecSmallTest(new ZstdCodec());
  }

  @Test
  public void testZstdCodecLarge() throws Exception {
    codecLargeTest(new ZstdCodec(), 1.1); // poor compressability
    codecLargeTest(new ZstdCodec(), 2);
    codecLargeTest(new ZstdCodec(), 10); // very high compressability
  }

  @Test
  public void testZstdCodecVeryLarge() throws Exception {
    codecVeryLargeTest(new ZstdCodec(), 3); // like text
  }

  private static ZstdCodec codecWithLevel(int level) {
    Configuration conf = new Configuration();
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, level);
    ZstdCodec codec = new ZstdCodec();
    codec.setConf(conf);
    return codec;
  }

  @Test
  public void testZstdCodecLevels() throws Exception {
    for (int level : new int[] { -5, 1, 2, 5, 9, 13, 16, 19, 22 }) {
      codecSmallTest(codecWithLevel(level));
      codecTest(codecWithLevel(level), new byte[][] { SMALL_INPUT, SMALL_INPUT, SMALL_INPUT });
    }
  }

  @Test
  public void testZstdCodecLevelSelection() {
    ZstdCodec.HadoopZstdCompressor c =
      (ZstdCodec.HadoopZstdCompressor) new ZstdCodec().createCompressor();
    // the default level, 3, keeps the original compressor
    assertTrue(c.compressor instanceof ZstdCompressor);
    c = (ZstdCodec.HadoopZstdCompressor) codecWithLevel(0).createCompressor();
    assertTrue(c.compressor instanceof ZstdCompressor);
    c = (ZstdCodec.HadoopZstdCompressor) codecWithLevel(19).createCompressor();
    assertTrue(c.compressor instanceof ZstdLevelCompressor);
    assertEquals(19, ((ZstdLevelCompressor) c.compressor).getLevel());
    // the Hadoop key is used when the HBase key is not set
    Configuration conf = new Configuration();
    conf.setInt("io.compression.codec.zstd.level", 7);
    ZstdCodec codec = new ZstdCodec();
    codec.setConf(conf);
    c = (ZstdCodec.HadoopZstdCompressor) codec.createCompressor();
    assertEquals(7, ((ZstdLevelCompressor) c.compressor).getLevel());
  }

  @Test
  public void testZstdCodecReinitLevel() throws Exception {
    ZstdCodec.HadoopZstdCompressor c =
      (ZstdCodec.HadoopZstdCompressor) new ZstdCodec().createCompressor();
    Configuration conf = new Configuration();
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, -3);
    c.reinit(conf);
    assertEquals(-3, ((ZstdLevelCompressor) c.compressor).getLevel());
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 3);
    c.reinit(conf);
    assertTrue(c.compressor instanceof ZstdCompressor);
  }
}
