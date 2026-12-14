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
package org.apache.hadoop.hbase.io.compress.zstd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The zstd-jni codec writes no block of 2^29 bytes or more, the length from which a block length
 * could be taken for the start of the frame format: a write of 2^29 - 1 bytes is one block of that
 * length, and a write of 2^29 bytes is refused, as is a buffer size larger than 2^29.
 */
@Tag(SmallTests.TAG)
public class TestZstdBlockLength {

  @Test
  public void testLargestBlock() throws IOException {
    assertEquals(1 << 29, ZstdFormat.MAX_BLOCK_LENGTH);
    ZstdCodec codec = new ZstdCodec();
    codec.setConf(new Configuration(false));
    byte[] zeros = new byte[ZstdFormat.MAX_BLOCK_LENGTH];
    // A write of 2^29 bytes is refused before anything is written
    ByteArrayOutputStream refused = new ByteArrayOutputStream();
    CompressionOutputStream out = codec.createOutputStream(refused, codec.createCompressor());
    IOException e =
      assertThrows(IOException.class, () -> out.write(zeros, 0, ZstdFormat.MAX_BLOCK_LENGTH));
    assertTrue(e.getMessage().contains("block"), e.getMessage());
    assertEquals(0, refused.size());
    // A write of 2^29 - 1 bytes is one block of that length, which reads back
    ByteArrayOutputStream written = new ByteArrayOutputStream();
    try (CompressionOutputStream ok = codec.createOutputStream(written, codec.createCompressor())) {
      ok.write(zeros, 0, ZstdFormat.MAX_BLOCK_LENGTH - 1);
    }
    byte[] c = written.toByteArray();
    assertEquals(ZstdFormat.MAX_BLOCK_LENGTH - 1, ZstdFormat.readIntBE(c, 0));
    long total = 0;
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(c), codec.createDecompressor())) {
      byte[] buf = new byte[1 << 20];
      int n;
      while ((n = in.read(buf, 0, buf.length)) >= 0) {
        for (int i = 0; i < n; i += 4093) {
          assertEquals(0, buf[i]);
        }
        total += n;
      }
    }
    assertEquals(ZstdFormat.MAX_BLOCK_LENGTH - 1, total);
  }

  @Test
  public void testLargestBufferSize() {
    // Refused before the stream allocates its buffer
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
      () -> new ZstdBlockCompressorStream(new ByteArrayOutputStream(), new ZstdCompressor(3, 4096),
        ZstdFormat.MAX_BLOCK_LENGTH + 1, 0));
    assertTrue(e.getMessage().contains("buffer size"), e.getMessage());
  }
}
