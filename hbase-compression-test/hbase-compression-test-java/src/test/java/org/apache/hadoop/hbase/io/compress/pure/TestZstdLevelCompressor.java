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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.util.ZstdVersion;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.apache.hadoop.hbase.io.compress.pure.ZstdLevelTestInputs.InputClass;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdInputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks the Zstandard compressor for every level against zstd-jni: the output of each level must
 * decode with zstd-jni and with both Java decoders, the whole-frame decompressor and the streaming
 * decoder, and must be byte-identical with the output of zstd-jni at the same level, over
 * deterministic inputs that cover the empty input, tiny inputs, exactly one block, sizes just below
 * and above multiples of the block size, several blocks, regions of different statistics (where the
 * block splitters cut blocks), incompressible and repetitive data, and long-range repeats, plus the
 * inputs of the compression benchmark. A compressor reused for many inputs must produce the same
 * output as a new one.
 */
@Tag(MediumTests.TAG)
public class TestZstdLevelCompressor {

  private static final Logger LOG = LoggerFactory.getLogger(TestZstdLevelCompressor.class);

  private static final int[] LEVELS =
    { -7, -3, -1, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22 };

  /**
   * The version of the reference implementation this compressor follows. When zstd-jni bundles the
   * same version, every output must be byte-identical with the output of zstd-jni.
   */
  private static final String REFERENCE_VERSION = "1.5.7";

  /**
   * When zstd-jni bundles another version of the reference, whose match finders or block splitters
   * may have changed, only the size is compared: this is the largest size increase over zstd-jni
   * accepted, as a fraction, plus a few bytes of slack for small outputs.
   */
  private static final double MAX_SIZE_RATIO = 1.02;
  private static final int SIZE_SLACK = 16;

  /** The largest block size of the format */
  private static final int BLOCK_SIZE = 128 * 1024;

  private static Map<String, byte[]> inputs;

  @BeforeAll
  public static void setUp() {
    inputs = new LinkedHashMap<>();
    inputs.put("empty", new byte[0]);
    inputs.put("one-byte", new byte[] { 'x' });
    inputs.put("tiny", "abcabcab".getBytes(StandardCharsets.US_ASCII));
    inputs.put("small-text", text(700, 1));
    for (InputClass c : InputClass.values()) {
      inputs.put(c.name(), ZstdLevelTestInputs.get(c).getData());
    }
    byte[] block = ZstdLevelTestInputs.get(InputClass.BLOCK_KV).getData();
    inputs.put("one-block", tile(block, BLOCK_SIZE, 0));
    inputs.put("one-block-minus-one", tile(block, BLOCK_SIZE - 1, 3));
    inputs.put("one-block-plus-one", tile(block, BLOCK_SIZE + 1, 3));
    inputs.put("two-blocks", tile(block, 2 * BLOCK_SIZE, 5));
    inputs.put("two-blocks-plus-one", tile(block, 2 * BLOCK_SIZE + 1, 5));
    inputs.put("three-blocks-minus-one", tile(block, 3 * BLOCK_SIZE - 1, 2));
    inputs.put("multi-block", tile(block, 400 * 1024 + 123, 7));
    byte[] random = new byte[300 * 1024];
    fill(new SplittableRandom(11), random);
    inputs.put("incompressible-multi-block", random);
    byte[] chunk = new byte[96 * 1024];
    fill(new SplittableRandom(12), chunk);
    inputs.put("long-range-repeats", tile(chunk, 512 * 1024, 0));
    inputs.put("mixed-regions", mixedRegions(512 * 1024, 5));
  }

  /**
   * Alternating regions, 40 to 70 KiB long, of text and of digits with short repeats: blocks that
   * span regions of different statistics are worth splitting.
   */
  private static byte[] mixedRegions(int size, long seed) {
    byte[] text = text(size, seed);
    byte[] out = new byte[size];
    SplittableRandom rnd = new SplittableRandom(seed);
    int p = 0;
    boolean isText = true;
    while (p < size) {
      int end = Math.min(size, p + 40000 + rnd.nextInt(30000));
      if (isText) {
        System.arraycopy(text, p, out, p, end - p);
        p = end;
      } else {
        while (p < end) {
          int n = 1 + rnd.nextInt(9);
          for (int i = 0; i < n && p < end; i++) {
            out[p++] = (byte) ('0' + rnd.nextInt(10));
          }
          if (p > 20 && rnd.nextInt(4) == 0) {
            int len = 4 + rnd.nextInt(8);
            int from = p - 1 - rnd.nextInt(Math.min(p - 1, 2000));
            for (int i = 0; i < len && p < end; i++) {
              out[p++] = out[from + i];
            }
          }
        }
      }
      isText = !isText;
    }
    return out;
  }

  private static byte[] text(int n, long seed) {
    String[] words = { "region", "server", "table", "column", "family", "qualifier", "row",
      "timestamp", "value", "cell", "store", "the", "of", "and", "a", "to", "in" };
    SplittableRandom rnd = new SplittableRandom(seed);
    StringBuilder sb = new StringBuilder();
    while (sb.length() < n) {
      sb.append(words[rnd.nextInt(words.length)]).append(' ');
    }
    return sb.substring(0, n).getBytes(StandardCharsets.US_ASCII);
  }

  /** Repeats b up to size bytes; every copy after the first has some bytes changed. */
  private static byte[] tile(byte[] b, int size, int perturb) {
    byte[] out = new byte[size];
    SplittableRandom rnd = new SplittableRandom(13);
    for (int p = 0; p < size; p += b.length) {
      System.arraycopy(b, 0, out, p, Math.min(b.length, size - p));
      if (p > 0) {
        for (int i = 0; i < perturb * 64; i++) {
          int q = p + rnd.nextInt(Math.min(b.length, size - p));
          out[q] = (byte) rnd.nextInt(256);
        }
      }
    }
    return out;
  }

  private static void fill(SplittableRandom rnd, byte[] b) {
    for (int i = 0; i < b.length; i++) {
      b[i] = (byte) rnd.nextInt(256);
    }
  }

  private static byte[] compress(int level, byte[] input) {
    ZstdLevelCompressor compressor = new ZstdLevelCompressor(level);
    byte[] out = new byte[compressor.maxCompressedLength(input.length)];
    int n = compressor.compress(input, 0, input.length, out, 0, out.length);
    return Arrays.copyOf(out, n);
  }

  private static byte[] jniCompress(int level, byte[] input) {
    try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
      ctx.setLevel(level);
      ctx.setChecksum(true);
      ctx.setContentSize(true);
      return ctx.compress(input);
    }
  }

  private static void assertDecodes(String what, byte[] input, byte[] compressed) {
    byte[] viaJni = Zstd.decompress(compressed, input.length);
    assertArrayEquals(input, viaJni, what + ": zstd-jni decoding differs");
    byte[] viaJava = new byte[input.length];
    int n = new ZstdDecompressor().decompress(compressed, 0, compressed.length, viaJava, 0,
      viaJava.length);
    assertEquals(input.length, n, what + ": Java decoded length");
    assertArrayEquals(input, viaJava, what + ": Java decoding differs");
    assertArrayEquals(input, streamDecode(compressed), what + ": Java stream decoding differs");
  }

  /** Decodes with the streaming decoder, reading in pieces of varying size. */
  private static byte[] streamDecode(byte[] compressed) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[50000];
    int piece = 1;
    try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(compressed))) {
      int n;
      while ((n = in.read(buf, 0, piece)) >= 0) {
        out.write(buf, 0, n);
        piece = piece * 7 % buf.length + 1;
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  @Test
  public void testRoundTripAndSizeAllLevels() {
    StringBuilder table = new StringBuilder();
    table.append(String.format("%n%-28s %9s", "input", "size"));
    for (int level : LEVELS) {
      table.append(String.format(" %15s", "L" + level + " java/jni"));
    }
    boolean sameReference = ZstdVersion.VERSION.startsWith(REFERENCE_VERSION + "-");
    List<String> larger = new ArrayList<>();
    List<String> differing = new ArrayList<>();
    int identical = 0;
    int total = 0;
    for (Map.Entry<String, byte[]> e : inputs.entrySet()) {
      byte[] input = e.getValue();
      table.append(String.format("%n%-28s %9d", e.getKey(), input.length));
      for (int level : LEVELS) {
        String what = e.getKey() + " at level " + level;
        byte[] compressed = compress(level, input);
        assertDecodes(what, input, compressed);
        byte[] reference = jniCompress(level, input);
        total++;
        if (Arrays.equals(compressed, reference)) {
          identical++;
        } else {
          differing.add(what + " " + compressed.length + "/" + reference.length);
        }
        table.append(String.format(" %15s", compressed.length + "/" + reference.length));
        if (compressed.length > reference.length * MAX_SIZE_RATIO + SIZE_SLACK) {
          larger.add(what + ": " + compressed.length + " > " + reference.length);
        }
      }
    }
    LOG.info("Compressed sizes, this compressor / zstd-jni, frames with checksum:{}", table);
    LOG.info("{} of {} outputs are byte-identical with zstd-jni {}; the others: {}", identical,
      total, ZstdVersion.VERSION, differing);
    if (sameReference) {
      assertTrue(differing.isEmpty(), "Not byte-identical with zstd-jni: " + differing);
    }
    assertTrue(larger.isEmpty(), "Larger than zstd-jni by more than 2%: " + larger);
  }

  /**
   * One compressor per level, given inputs of growing, shrinking and repeated sizes, must produce
   * for each the same bytes as a new compressor.
   */
  @Test
  public void testReusedCompressorMatchesNewCompressor() {
    List<byte[]> sequence = new ArrayList<>();
    for (String name : new String[] { "small-text", "BLOCK_KV", "one-byte", "two-blocks-plus-one",
      "tiny", "RPC_CELL_BLOCK", "one-block-plus-one", "empty", "INCOMPRESSIBLE", "one-block",
      "BLOCK_FAST_DIFF", "small-text", "REPETITIVE", "three-blocks-minus-one", "WAL_VALUES",
      "BLOCK_KV" }) {
      sequence.add(inputs.get(name));
    }
    // pieces of one input at many sizes, so tables sized for one input are used for another
    byte[] source = inputs.get("multi-block");
    SplittableRandom rnd = new SplittableRandom(17);
    for (int i = 0; i < 12; i++) {
      int length = rnd.nextInt(source.length);
      int offset = rnd.nextInt(source.length - length + 1);
      sequence.add(Arrays.copyOfRange(source, offset, offset + length));
    }
    for (int level : LEVELS) {
      ZstdLevelCompressor compressor = new ZstdLevelCompressor(level);
      for (int i = 0; i < sequence.size(); i++) {
        byte[] input = sequence.get(i);
        byte[] out = new byte[compressor.maxCompressedLength(input.length)];
        int n = compressor.compress(input, 0, input.length, out, 0, out.length);
        assertArrayEquals(compress(level, input), Arrays.copyOf(out, n),
          "input " + i + " of " + input.length + " bytes at level " + level);
      }
    }
  }

  /**
   * Many small inputs through one compressor move its table indexes through their whole range, so
   * that they start again from the beginning; outputs before and after must not change.
   */
  @Test
  public void testReusedCompressorOverManyInputs() {
    byte[] small = inputs.get("RPC_CELL_BLOCK");
    byte[] large = inputs.get("two-blocks-plus-one");
    for (int level : new int[] { -3, 1, 3, 5, 7, 13, 16, 19 }) {
      byte[] expectedSmall = compress(level, small);
      byte[] expectedLarge = compress(level, large);
      ZstdLevelCompressor compressor = new ZstdLevelCompressor(level);
      byte[] out = new byte[compressor.maxCompressedLength(large.length)];
      for (int i = 0; i < 9000; i++) {
        if (i % 1000 == 0) {
          int n = compressor.compress(large, 0, large.length, out, 0, out.length);
          assertArrayEquals(expectedLarge, Arrays.copyOf(out, n),
            "large input after " + i + " inputs at level " + level);
        }
        int n = compressor.compress(small, 0, small.length, out, 0, out.length);
        if (i % 100 == 0) {
          assertArrayEquals(expectedSmall, Arrays.copyOf(out, n),
            "small input after " + i + " inputs at level " + level);
        }
      }
    }
  }

  @Test
  public void testByteBufferApi() {
    byte[] input = inputs.get("multi-block");
    for (int level : new int[] { -1, 1, 9, 19 }) {
      byte[] expected = compress(level, input);
      ZstdLevelCompressor compressor = new ZstdLevelCompressor(level);
      int max = compressor.maxCompressedLength(input.length);
      // heap to heap
      ByteBuffer heapIn = ByteBuffer.wrap(input);
      ByteBuffer heapOut = ByteBuffer.allocate(max);
      compressor.compress(heapIn, heapOut);
      heapOut.flip();
      byte[] got = new byte[heapOut.remaining()];
      heapOut.get(got);
      assertArrayEquals(expected, got, "heap buffers at level " + level);
      // direct to direct
      ByteBuffer directIn = ByteBuffer.allocateDirect(input.length);
      directIn.put(input).flip();
      ByteBuffer directOut = ByteBuffer.allocateDirect(max);
      compressor.compress(directIn, directOut);
      directOut.flip();
      got = new byte[directOut.remaining()];
      directOut.get(got);
      assertArrayEquals(expected, got, "direct buffers at level " + level);
    }
  }

  @Test
  public void testLevelClamping() {
    byte[] input = inputs.get("BLOCK_KV");
    // level 0 is the default level, levels above the maximum use the maximum
    assertArrayEquals(compress(3, input), compress(0, input));
    assertArrayEquals(compress(22, input), compress(100, input));
    // negative levels saturate at the largest acceleration
    byte[] fastest = compress(-(1 << 17), input);
    assertArrayEquals(fastest, compress(Integer.MIN_VALUE, input));
    assertDecodes("fastest level", input, fastest);
  }
}
