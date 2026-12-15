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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliTestData.Vector;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decodes a fixed, seeded run of generated malformed inputs with the Java decoder: mutations of
 * valid streams (bit flips, byte changes, insertions, deletions, truncations, appended bytes,
 * splices of two streams, repeated regions) and random bytes, some behind a valid stream header.
 * <p>
 * Each input must end in an IOException or decode to exactly the expected output. The expected
 * output is that of a new decoder for the same input, decoded once more with the long lived decoder
 * that decodes every input of the run; where Brotli4j's native library loads, it must also be the
 * output of Brotli4j's decoder, and an input the Java decoder rejects must be one Brotli4j rejects,
 * or one that holds a complete stream followed by bytes after its end, which the Java decoder
 * rejects and Brotli4j does not report. Every rejection must be an error the decoder found in the
 * input: an unchecked exception of any other kind, such as an index out of bounds, fails the test,
 * whether it is thrown or reported as the cause of an IOException.
 */
@Tag(MediumTests.TAG)
public class TestBrotliDecoderFuzz {

  private static final Logger LOG = LoggerFactory.getLogger(TestBrotliDecoderFuzz.class);

  private static final long SEED = 0x4272466675787A31L;
  private static final int CASES = 250_000;
  private static final int MAX_OUT = 1 << 18;

  @Test
  public void testGeneratedMalformedInput() throws IOException {
    boolean native4j = BrotliTestData.brotli4jUnavailable() == null;
    List<byte[]> seeds = seeds(native4j);
    Random r = new Random(SEED);
    BrotliDecoder reused = new BrotliDecoder();
    byte[] out = new byte[MAX_OUT];
    int decoded = 0;
    int rejected = 0;
    int compared = 0;
    int trailing = 0;
    byte[] freshOut = new byte[MAX_OUT];
    for (int i = 0; i < CASES; i++) {
      byte[] in = BrotliTestData.mutate(r, seeds);
      // Drawn for every case, so that the inputs are the same with and without Brotli4j
      boolean sample = r.nextInt(8) == 0;
      byte[] fresh = decodeFresh(in, freshOut);
      byte[] got;
      try {
        int n = reused.decompress(in, 0, in.length, out, 0, MAX_OUT);
        got = Arrays.copyOf(out, n);
      } catch (IOException e) {
        BrotliTestData.assertDecoderError(e, "case " + i + ": ");
        got = null;
      } catch (RuntimeException | Error e) {
        throw new AssertionError("case " + i + ": " + e, e);
      }
      if (fresh == null) {
        assertTrue(got == null, "case " + i + ": decoded only with the reused decoder");
        rejected++;
      } else {
        assertTrue(got != null, "case " + i + ": rejected only by the reused decoder");
        assertArrayEquals(fresh, got, "case " + i);
        decoded++;
      }
      if (native4j && (got != null || sample)) {
        byte[] reference = BrotliTestData.brotli4jDecompress(in);
        compared++;
        if (got != null) {
          if (reference == null) {
            fail("case " + i + ": decoded by the Java decoder only");
          }
          assertArrayEquals(reference, got, "case " + i + ": output differs from Brotli4j");
        } else if (reference != null) {
          if (reference.length > MAX_OUT) {
            continue;
          }
          // Brotli4j does not report bytes after the end of a stream: the input must start with a
          // complete stream that decodes to Brotli4j's output
          byte[] prefix = completePrefix(in);
          if (prefix == null) {
            fail("case " + i + ": decoded by Brotli4j only");
          }
          assertArrayEquals(reference, prefix, "case " + i + ": output differs from Brotli4j");
          trailing++;
        }
      }
    }
    LOG.info("{} inputs: {} decoded, {} rejected; {} compared with Brotli4j, of which {} hold"
      + " bytes after a complete stream", CASES, decoded, rejected, compared, trailing);
    assertTrue(rejected > CASES / 2, "rejected: " + rejected);
    assertTrue(decoded > 100, "decoded: " + decoded);
  }

  /** Decodes with a new decoder into the given output; returns null if the input is rejected. */
  private static byte[] decodeFresh(byte[] in, byte[] out) {
    try {
      int n = new BrotliDecoder().decompress(in, 0, in.length, out, 0, out.length);
      return Arrays.copyOf(out, n);
    } catch (IOException e) {
      BrotliTestData.assertDecoderError(e);
      return null;
    }
  }

  /** The output of the longest proper prefix of the input that is a complete stream, or null. */
  private static byte[] completePrefix(byte[] in) {
    for (int len = in.length - 1; len > 0; len--) {
      byte[] p = BrotliTestData.decodeFresh(Arrays.copyOf(in, len), MAX_OUT);
      if (p != null) {
        return p;
      }
    }
    return null;
  }

  private static List<byte[]> seeds(boolean native4j) throws IOException {
    List<byte[]> seeds = new ArrayList<>();
    for (Vector v : BrotliTestData.upstreamVectors()) {
      if (v.compressed.length <= 2048 && v.plainLength <= MAX_OUT) {
        seeds.add(v.compressed);
      }
    }
    if (native4j) {
      long s = 100;
      for (BrotliTestData.Kind kind : BrotliTestData.Kind.values()) {
        for (int quality : new int[] { 0, 2, 6, 11 }) {
          byte[] in = BrotliTestData.generate(kind, 200 + (int) (s * 104729 % 3000), s);
          seeds.add(BrotliTestData.brotli4jCompress(in, quality, 10 + (int) (s % 15)));
          s++;
        }
      }
    }
    return seeds;
  }
}
