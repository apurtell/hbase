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
package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliTestData.Kind;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliTestData.Vector;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Compares the Java decoder with Brotli4j, whose native library must load; the tests are skipped
 * where it does not. Streams written by Brotli4j at every quality from 0 to 11 and every window
 * from 10 to 24 bits decode with the Java decoder to the input; and the Brotli project test vectors
 * decode to the same output with both decoders.
 */
@Tag(MediumTests.TAG)
public class TestBrotliDecoderDifferential {

  @BeforeEach
  public void requireBrotli4j() {
    String unavailable = BrotliTestData.brotli4jUnavailable();
    assumeTrue(unavailable == null, unavailable);
  }

  @Test
  public void testEveryQualityAndWindow() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    long seed = 1;
    int streams = 0;
    for (int quality = 0; quality <= 11; quality++) {
      for (int window = 10; window <= 24; window++) {
        for (Kind kind : Kind.values()) {
          // Sizes past the window, where it is small, and across the 64 KiB block size used by
          // HBase; qualities 10 and 11 are slow, so they compress less
          int[] sizes = quality >= 10 ? new int[] { 0, 1, 1000, (1 << 10) + 17, 20_000 }
            : window <= 18 ? new int[] { 0, 1, 1000, (1 << window) + 17, 70_000, 300_000 }
            : new int[] { 0, 1, 1000, 70_000, 300_000 };
          for (int size : sizes) {
            byte[] in = BrotliTestData.generate(kind, size, seed++);
            byte[] c = BrotliTestData.brotli4jCompress(in, quality, window);
            byte[] out = new byte[size];
            int n = decoder.decompress(c, 0, c.length, out, 0, size);
            assertEquals(size, n);
            assertArrayEquals(in, out, kind + " " + size + " q" + quality + " w" + window);
            streams++;
          }
        }
      }
    }
    assertTrue(streams > 3000, "streams: " + streams);
  }

  @Test
  public void testUpstreamVectorsAgree() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    for (Vector v : BrotliTestData.upstreamVectors()) {
      byte[] reference = BrotliTestData.brotli4jDecompress(v.compressed);
      assertNotNull(reference, v.name);
      byte[] out = new byte[v.plainLength];
      int n = decoder.decompress(v.compressed, 0, v.compressed.length, out, 0, out.length);
      assertArrayEquals(reference, Arrays.copyOf(out, n), v.name);
    }
  }
}
