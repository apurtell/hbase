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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliTestData.Vector;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks that a decoder that keeps its working memory from one stream to the next decodes every
 * stream exactly as a new decoder does, whatever the streams before it were: larger or smaller
 * windows and outputs, more or fewer Huffman tables, malformed streams that failed part way, and
 * streams read in steps and left unfinished. Also checks that, once its buffers have grown, the
 * decoder allocates little per stream, and that it releases a window or Huffman tables larger than
 * typical streams need when the next stream starts.
 */
@Tag(SmallTests.TAG)
public class TestBrotliDecoderReuse {

  private static final int MAX_OUT = 1 << 20;
  /** The decoding of malformed streams: cases, output bound, sentinels and stepwise reads. */
  private static final int CASES = 4000;
  private static final int BOUND = 1 << 18;
  private static final int MARGIN = 32;
  private static final byte SENTINEL = (byte) 0x3C;
  private static final int STEP_MAX = 70_000;
  private static final int STEPS_CAP = 1 << 20;

  private static List<byte[]> streams() throws IOException {
    List<byte[]> streams = new ArrayList<>();
    for (Vector v : BrotliTestData.upstreamVectors()) {
      if (v.plainLength <= MAX_OUT) {
        streams.add(v.compressed);
      }
    }
    if (BrotliTestData.brotli4jUnavailable() == null) {
      long seed = 1;
      for (BrotliTestData.Kind kind : BrotliTestData.Kind.values()) {
        for (int quality : new int[] { 0, 1, 5, 9, 11 }) {
          for (int window : new int[] { 10, 16, 22 }) {
            byte[] in = BrotliTestData.generate(kind, 1000 + (int) (seed * 7919 % 70000), seed);
            streams.add(BrotliTestData.brotli4jCompress(in, quality, window));
            seed++;
          }
        }
      }
    }
    return streams;
  }

  @Test
  public void testReusedDecoderMatchesNewDecoders() throws IOException {
    List<byte[]> streams = streams();
    // The expected result of each stream, and of a corrupted copy of it, from new decoders
    List<byte[]> inputs = new ArrayList<>();
    Random r = new Random(0x52657573L);
    for (byte[] s : streams) {
      inputs.add(s);
      if (s.length > 2) {
        byte[] c = s.clone();
        c[1 + r.nextInt(s.length - 1)] ^= (byte) (1 << r.nextInt(8));
        inputs.add(c);
        inputs.add(Arrays.copyOf(s, s.length - 1));
      }
    }
    List<byte[]> expected = new ArrayList<>();
    for (byte[] in : inputs) {
      expected.add(BrotliTestData.decodeFresh(in, MAX_OUT));
    }
    // One decoder, through the inputs in several orders, with stepwise reads left unfinished in
    // between
    BrotliDecoder decoder = new BrotliDecoder();
    byte[] out = new byte[MAX_OUT];
    for (int round = 0; round < 4; round++) {
      List<Integer> order = new ArrayList<>();
      for (int i = 0; i < inputs.size(); i++) {
        order.add(i);
      }
      if (round == 1) {
        java.util.Collections.reverse(order);
      } else if (round > 1) {
        java.util.Collections.shuffle(order, r);
      }
      for (int i : order) {
        byte[] in = inputs.get(i);
        byte[] want = expected.get(i);
        if (r.nextInt(8) == 0) {
          // Start a stepwise read and abandon it
          decoder.reset(in, 0, in.length);
          try {
            decoder.read(out, 0, 1 + r.nextInt(1000));
          } catch (IOException e) {
            // malformed input may fail on the first read
          }
        }
        try {
          int n = decoder.decompress(in, 0, in.length, out, 0, MAX_OUT);
          assertTrue(want != null, "only the reused decoder decoded input " + i);
          assertEquals(want.length, n, "input " + i);
          assertArrayEquals(want, Arrays.copyOf(out, n), "input " + i);
        } catch (IOException e) {
          assertTrue(want == null, "only the reused decoder failed on input " + i + ": " + e);
        }
      }
    }
  }

  /**
   * One decoder, through a fixed, seeded run of valid, malformed and crafted streams, decoded at
   * once into sentinel-filled output ranges of chosen bounds, or in steps of chosen sizes, gives
   * for each stream what a new decoder gives: the same outcome, the same message on failure, and
   * the same bytes in the whole output buffer, inside and around the output range, whether the
   * decoder wrote them or not.
   */
  @Test
  public void testReusedDecoderMatchesNewDecodersAfterMalformedStreams() throws IOException {
    List<byte[]> valid = new ArrayList<>();
    for (Vector v : BrotliTestData.upstreamVectors()) {
      if (v.plainLength <= BOUND) {
        valid.add(v.compressed);
      }
    }
    valid.add(BrotliTestData.largeContextMapStream());
    if (BrotliTestData.brotli4jUnavailable() == null) {
      long seed = 101;
      for (BrotliTestData.Kind kind : BrotliTestData.Kind.values()) {
        for (int quality : new int[] { 1, 6, 11 }) {
          byte[] in = BrotliTestData.generate(kind, 100 + (int) (seed * 7919 % 20000), seed);
          valid.add(BrotliTestData.brotli4jCompress(in, quality, 10 + (int) (seed % 15)));
          seed++;
        }
      }
    }
    Random r = new Random(0x52657573654D616CL);
    BrotliDecoder reused = new BrotliDecoder();
    byte[] got = new byte[BOUND + 2 * MARGIN];
    byte[] want = new byte[BOUND + 2 * MARGIN];
    for (int i = 0; i < CASES; i++) {
      byte[] in;
      int kind = r.nextInt(8);
      if (kind == 0) {
        in = valid.get(r.nextInt(valid.size()));
      } else if (kind == 1) {
        in = BrotliTestData.crafted(r);
      } else if (kind < 6) {
        in = BrotliTestData.mutate(r, valid);
      } else {
        in = BrotliTestData.mutate(r, Collections.singletonList(BrotliTestData.crafted(r)));
      }
      String what = "case " + i + ": ";
      if (r.nextInt(4) != 0) {
        int bound = r.nextBoolean() ? BOUND : r.nextInt(1 << (1 + r.nextInt(18)));
        int length = bound + 2 * MARGIN;
        Arrays.fill(got, 0, length, SENTINEL);
        Arrays.fill(want, 0, length, SENTINEL);
        String expected = atOnce(new BrotliDecoder(), in, want, bound, what);
        assertEquals(expected, atOnce(reused, in, got, bound, what), what + "outcome");
        for (int k = 0; k < length; k++) {
          if (got[k] != want[k]) {
            fail(what + "output buffers differ at " + k + " of " + length + "; " + expected);
          }
        }
      } else {
        long seed = r.nextLong();
        assertEquals(steps(new BrotliDecoder(), in, new Random(seed), what),
          steps(reused, in, new Random(seed), what), what + "in steps");
      }
    }
  }

  /** Decodes at once into {@code out[MARGIN, MARGIN + bound)}; returns the outcome. */
  private static String atOnce(BrotliDecoder decoder, byte[] in, byte[] out, int bound,
    String what) {
    try {
      return "decoded " + decoder.decompress(in, 0, in.length, out, MARGIN, bound) + " bytes";
    } catch (IOException e) {
      BrotliTestData.assertDecoderError(e, what);
      return "failed: " + e.getMessage();
    }
  }

  /**
   * Decodes in steps of seeded sizes, up to a cap; returns the outcome, with the length and hash of
   * the bytes returned and of the whole sentinel-filled range of a read that failed.
   */
  private static String steps(BrotliDecoder decoder, byte[] in, Random r, String what) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    byte[] buf = new byte[STEP_MAX];
    String outcome = "stopped at the cap";
    try {
      decoder.reset(in, 0, in.length);
      while (bytes.size() < STEPS_CAP) {
        int len = 1 + r.nextInt(r.nextBoolean() ? 7 : STEP_MAX);
        Arrays.fill(buf, 0, len, SENTINEL);
        int n;
        try {
          n = decoder.read(buf, 0, len);
        } catch (IOException e) {
          bytes.write(buf, 0, len);
          throw e;
        }
        if (n < 0) {
          outcome = "ended";
          break;
        }
        bytes.write(buf, 0, n);
      }
    } catch (IOException e) {
      BrotliTestData.assertDecoderError(e, what);
      outcome = "failed: " + e.getMessage();
    }
    byte[] b = bytes.toByteArray();
    return outcome + " after " + b.length + " bytes " + BrotliTestData.sha256(b, 0, b.length);
  }

  /**
   * A window larger than 1 MiB, and a Huffman tree group larger than 64Ki ints, are released when
   * the next stream starts.
   */
  @Test
  public void testLargeBuffersReleasedAtTheNextStream() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    // 1.5 MiB in an uncompressed meta-block, with a window of 2 MiB
    byte[] plain = BrotliTestData.generate(BrotliTestData.Kind.RANDOM, 3 << 19, 3);
    byte[] large = new BrotliBitWriter().windowBits(21).uncompressedMetaBlock(plain)
      .lastEmptyMetaBlock().toByteArray();
    byte[] out = new byte[plain.length];
    assertEquals(plain.length, decoder.decompress(large, 0, large.length, out, 0, out.length));
    assertArrayEquals(plain, out);
    assertTrue(decoder.state.ringBuffer.length > 1 << 21,
      "window: " + decoder.state.ringBuffer.length);
    // 256 literal trees: a literal tree group of more than 64Ki ints, and a small window
    byte[] trees = BrotliTestData.largeContextMapStream();
    int n = decoder.decompress(trees, 0, trees.length, out, 0, out.length);
    assertArrayEquals(BrotliTestData.LARGE_CONTEXT_MAP_OUTPUT, Arrays.copyOf(out, n));
    assertTrue(decoder.state.ringBuffer.length <= (1 << 20) + Decode.MAX_TRANSFORMED_WORD_LENGTH,
      "window kept: " + decoder.state.ringBuffer.length);
    assertTrue(decoder.state.literalTreeGroup.length > 1 << 16,
      "literal tree group: " + decoder.state.literalTreeGroup.length);
    Vector v = BrotliTestData.upstream("monkey.compressed");
    n = decoder.decompress(v.compressed, 0, v.compressed.length, out, 0, out.length);
    assertEquals(v.plainSha256, BrotliTestData.sha256(out, 0, n));
    int[] group = decoder.state.literalTreeGroup;
    assertTrue(group == null || group.length <= 1 << 16,
      "literal tree group kept: " + group.length);
  }

  @Test
  public void testAllocationPerStream() throws IOException {
    java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
    assumeTrue(bean instanceof com.sun.management.ThreadMXBean,
      "thread allocation counters not available");
    com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) bean;
    assumeTrue(mx.isThreadAllocatedMemorySupported(), "thread allocation counters not supported");
    mx.setThreadAllocatedMemoryEnabled(true);
    List<Vector> vectors = new ArrayList<>();
    for (Vector v : BrotliTestData.upstreamVectors()) {
      if (v.plainLength > 0 && v.plainLength <= 300_000) {
        vectors.add(v);
      }
    }
    BrotliDecoder decoder = new BrotliDecoder();
    byte[] out = new byte[300_000];
    for (int i = 0; i < 3; i++) {
      for (Vector v : vectors) {
        decoder.decompress(v.compressed, 0, v.compressed.length, out, 0, out.length);
      }
    }
    long tid = Thread.currentThread().getId();
    long before = mx.getThreadAllocatedBytes(tid);
    int rounds = 20;
    for (int i = 0; i < rounds; i++) {
      for (Vector v : vectors) {
        decoder.decompress(v.compressed, 0, v.compressed.length, out, 0, out.length);
      }
    }
    long perStream = (mx.getThreadAllocatedBytes(tid) - before) / (rounds * vectors.size());
    assertTrue(perStream < 256, "bytes allocated per stream: " + perStream);
  }
}
