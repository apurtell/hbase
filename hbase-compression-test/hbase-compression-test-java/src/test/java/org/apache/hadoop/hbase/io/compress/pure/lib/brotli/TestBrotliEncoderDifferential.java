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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.util.Random;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliTestData.Kind;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks streams of the Java encoder with Brotli4j, whose native library must load; the tests are
 * skipped where it does not. Every stream decodes with both Brotli4j and the Java decoder to the
 * input, and is byte for byte the stream Brotli4j writes at the same quality and window, over the
 * Brotli project test vectors, generated inputs at every window, and a fixed-seed fuzz.
 */
@Tag(MediumTests.TAG)
public class TestBrotliEncoderDifferential {

  @BeforeEach
  public void requireBrotli4j() {
    String unavailable = BrotliTestData.brotli4jUnavailable();
    assumeTrue(unavailable == null, unavailable);
  }

  private static void assertBothDecode(byte[] in, byte[] stream, String what) {
    byte[] reference = BrotliTestData.brotli4jDecompress(stream);
    assertNotNull(reference, what);
    assertArrayEquals(in, reference, what);
    TestBrotliEncoder.assertDecodes(in, stream, what);
  }

  /** Compresses with the Java encoder and checks the stream decodes and equals Brotli4j's. */
  private static void assertSameAsReference(BrotliEncoder encoder, byte[] in, String what)
    throws IOException {
    byte[] stream = TestBrotliEncoder.compress(encoder, in);
    assertBothDecode(in, stream, what);
    byte[] expected = BrotliTestData.brotli4jCompress(in, encoder.quality(), encoder.windowBits());
    assertArrayEquals(expected, stream, what);
  }

  @Test
  public void testEveryWindow() throws IOException {
    long seed = 11;
    for (int quality = BrotliEncoder.MIN_QUALITY; quality <= BrotliEncoder.MAX_QUALITY; quality++) {
      for (int window = BrotliEncoder.MIN_WINDOW_BITS; window
          <= BrotliEncoder.MAX_WINDOW_BITS; window++) {
        BrotliEncoder encoder = new BrotliEncoder(quality, window);
        for (Kind kind : Kind.values()) {
          // Sizes around the block size, past the ring buffer of the window, and past 1 MiB,
          // where the encoder chooses other match finding and context modeling
          int wrap = window <= 18 ? (2 << window) + 70_000 : 0;
          int[] sizes = { 0, 1, 7, 200, 4000, 65536, 70_000, wrap, 1_200_000 };
          for (int size : sizes) {
            byte[] in = BrotliTestData.generate(kind, size, seed++);
            assertSameAsReference(encoder, in, kind + " " + size + " q" + quality + " w" + window);
          }
        }
      }
    }
  }

  @Test
  public void testUpstreamVectors() throws IOException {
    for (int quality = BrotliEncoder.MIN_QUALITY; quality <= BrotliEncoder.MAX_QUALITY; quality++) {
      for (int window : new int[] { 10, 16, 18, 22, 24 }) {
        BrotliEncoder encoder = new BrotliEncoder(quality, window);
        for (byte[][] pair : BrotliTestData.upstreamPlainAndCompressed()) {
          byte[] in = pair[0];
          assertSameAsReference(encoder, in, in.length + " bytes q" + quality + " w" + window);
        }
      }
    }
  }

  @Test
  public void testFixedSeedFuzz() throws IOException {
    Random r = new Random(0xB207L);
    Kind[] kinds = Kind.values();
    for (int i = 0; i < 600; i++) {
      int quality = BrotliEncoder.MIN_QUALITY + r.nextInt(2);
      int window = BrotliEncoder.MIN_WINDOW_BITS + r.nextInt(15);
      int size = r.nextInt(8) == 0 ? r.nextInt(400_000) : r.nextInt(70_000);
      byte[] in = BrotliTestData.generate(kinds[r.nextInt(kinds.length)], size, r.nextLong());
      if (size > 100 && r.nextBoolean()) {
        byte[] other =
          BrotliTestData.generate(kinds[r.nextInt(kinds.length)], size / 2, r.nextLong());
        System.arraycopy(other, 0, in, r.nextInt(size - size / 2), other.length);
      }
      BrotliEncoder encoder = new BrotliEncoder(quality, window);
      assertSameAsReference(encoder, in,
        "iteration " + i + " q" + quality + " w" + window + " " + size);
    }
  }
}
