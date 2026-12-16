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
package org.apache.hadoop.hbase.io.compress.pure.lib.snappy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Differential test of the Snappy byte array decoders of every tier, on generated blocks, valid and
 * malformed, and on blocks that place every kind of element at the edges of the decoders' fast
 * loop.
 * <p>
 * Every block is decoded by {@link SnappyLoopArrayDecompressor}, which decodes every element in one
 * loop with every check, by the array decoder of each tier the runtime can load (8, 17 and 21), and
 * by the selected tier's {@link SnappyRawArrayDecompressor#INSTANCE}, each into its own output
 * array. All must have the same outcome: the same return value and output bytes, or the same
 * {@link MalformedInputException} or {@link IllegalArgumentException} with the same message. None
 * may change the input, or the output array outside its range, and a valid block must decode to its
 * data.
 * <p>
 * The input sits at a random offset in its array, followed by random bytes, zeros, or, for a
 * truncated block, the rest of the block, none of which may change the outcome. The output sits at
 * a random offset with 80 bytes after its end, and each decoder's output array starts out filled
 * with different random bytes, so that a decoder that read output it had not written would differ
 * from the others.
 * <p>
 * The blocks come from fixed seeds. The system property {@value #BLOCKS_PROPERTY} sets the number
 * of generated blocks (default {@value #DEFAULT_BLOCKS}) for longer runs, {@value #SEED_PROPERTY}
 * the base seed, and {@value #BLOCK_SEED_PROPERTY} replays the single block of a seed a failure
 * reports.
 */
@Tag(SmallTests.TAG)
public class TestSnappyDecoderDifferential {

  /** System property: the number of generated blocks to decode. */
  public static final String BLOCKS_PROPERTY = "hbase.test.snappy.differential.blocks";
  /** System property: the base seed. */
  public static final String SEED_PROPERTY = "hbase.test.snappy.differential.seed";
  /** System property: the seed of the one block to decode, as a failure reports it. */
  public static final String BLOCK_SEED_PROPERTY = "hbase.test.snappy.differential.blockSeed";

  private static final int DEFAULT_BLOCKS = 40000;
  private static final long DEFAULT_SEED = 20261215L;
  private static final int POST = 80;

  /** Kinds of generated block. */
  private static final int COMPRESSOR = 0;
  private static final int STRUCTURED = 1;
  private static final int MUTATED_COMPRESSOR = 2;
  private static final int MUTATED_STRUCTURED = 3;
  private static final int RAW = 4;
  private static final String[] KIND_NAMES =
    { "compressor", "structured", "mutated compressor", "mutated structured", "raw" };

  /** A decoder of byte arrays with the arguments of {@link SnappyRawArrayDecompressor}. */
  interface Decoder {
    int decompress(byte[] input, int inputOffset, int inputLimit, byte[] output, int outputOffset,
      int outputLimit);
  }

  private final List<String> names = new ArrayList<>();
  private final List<Decoder> decoders = new ArrayList<>();
  private final long[] kinds = new long[KIND_NAMES.length];
  private final long[] accepted = new long[KIND_NAMES.length];

  private int fastInputMargin;
  private int fastOutputMargin;
  private int minFastOffset;

  /** The decoders, and the fast loop's margins, which every tier must declare alike. */
  private void setUp() throws ReflectiveOperationException {
    names.add("loop");
    decoders.add(new SnappyLoopArrayDecompressor()::decompress);
    names.add("selected");
    decoders.add(SnappyRawArrayDecompressor.INSTANCE::decompress);
    boolean first = true;
    for (int tier : new int[] { 8, 17, 21 }) {
      SnappyRawArrayDecompressor d =
        Tier.instantiate(MethodHandles.lookup(), SnappyRawArrayDecompressor.class, tier);
      if (d == null) {
        assertTrue(tier > Tier.runtimeVersion(), "tier " + tier + " loads on this runtime");
        continue;
      }
      names.add("tier " + tier);
      decoders.add(d::decompress);
      int in = staticInt(d.getClass(), "FAST_INPUT_MARGIN");
      int out = staticInt(d.getClass(), "FAST_OUTPUT_MARGIN");
      int offset = staticInt(d.getClass(), "MIN_FAST_OFFSET");
      if (first) {
        fastInputMargin = in;
        fastOutputMargin = out;
        minFastOffset = offset;
        first = false;
      }
      assertEquals(fastInputMargin, in, "input margin of tier " + tier);
      assertEquals(fastOutputMargin, out, "output margin of tier " + tier);
      assertEquals(minFastOffset, offset, "smallest fast copy offset of tier " + tier);
    }
    assertTrue(decoders.size() >= 3, "at least one tier loads");
  }

  /** Reads a static int field declared by a class or one of its superclasses. */
  static int staticInt(Class<?> c, String name) throws ReflectiveOperationException {
    for (Class<?> k = c; k != null; k = k.getSuperclass()) {
      try {
        Field f = k.getDeclaredField(name);
        f.setAccessible(true);
        return f.getInt(null);
      } catch (NoSuchFieldException e) {
        // try the superclass
      }
    }
    throw new NoSuchFieldException(c.getName() + "." + name);
  }

  // ---- outcomes

  /** A block and where it is placed. */
  static final class Case {
    int kind;
    byte[] block;
    /** Bytes after the input limit. */
    byte[] trail = new byte[0];
    int inputOffset;
    int outputOffset;
    int capacity;
    /** The data a valid block decodes to, or null. */
    byte[] data;
  }

  /** What one decoder did with a case. */
  static final class Outcome {
    int returned;
    byte[] bytes;
    String exception;
    String damage;

    String brief() {
      return exception != null ? exception : "returned " + returned;
    }

    boolean sameAs(Outcome o) {
      if (exception != null || o.exception != null) {
        return exception != null && exception.equals(o.exception);
      }
      return returned == o.returned && Arrays.equals(bytes, o.bytes);
    }
  }

  private Outcome run(int d, Case c, long seed) {
    SplittableRandom fill = new SplittableRandom(seed ^ 0x5bd1e995L);
    byte[] in = new byte[c.inputOffset + c.block.length + c.trail.length];
    for (int i = 0; i < c.inputOffset; i++) {
      in[i] = (byte) fill.nextInt(256);
    }
    System.arraycopy(c.block, 0, in, c.inputOffset, c.block.length);
    System.arraycopy(c.trail, 0, in, c.inputOffset + c.block.length, c.trail.length);
    byte[] inCopy = in.clone();
    // Different stale bytes in each decoder's output
    SplittableRandom stale = new SplittableRandom(seed * 31 + d);
    byte[] out = new byte[c.outputOffset + c.capacity + POST];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) stale.nextInt(256);
    }
    byte[] outCopy = out.clone();
    Outcome o = new Outcome();
    try {
      o.returned = decoders.get(d).decompress(in, c.inputOffset, c.inputOffset + c.block.length,
        out, c.outputOffset, c.outputOffset + c.capacity);
      if (o.returned < 0 || o.returned > c.capacity) {
        o.damage = "returned " + o.returned + " for a capacity of " + c.capacity;
      } else {
        o.bytes = Arrays.copyOfRange(out, c.outputOffset, c.outputOffset + o.returned);
      }
    } catch (MalformedInputException | IllegalArgumentException e) {
      o.exception = e.getClass().getSimpleName() + ": " + e.getMessage();
    } catch (RuntimeException e) {
      o.exception = e.toString();
      o.damage = "threw " + e;
    }
    if (!Arrays.equals(in, inCopy)) {
      o.damage = "changed the input";
    }
    for (int i = 0; i < out.length; i++) {
      if ((i < c.outputOffset || i >= c.outputOffset + c.capacity) && out[i] != outCopy[i]) {
        o.damage = "wrote at " + (i - c.outputOffset) + " outside the output";
        break;
      }
    }
    return o;
  }

  /** Decodes a case with every decoder and adds a description of any disagreement to problems. */
  private boolean decode(Case c, long seed, List<String> problems) {
    Outcome[] outcomes = new Outcome[decoders.size()];
    for (int d = 0; d < outcomes.length; d++) {
      outcomes[d] = run(d, c, seed);
    }
    StringBuilder p = new StringBuilder();
    for (int d = 0; d < outcomes.length; d++) {
      if (outcomes[d].damage != null) {
        p.append(names.get(d)).append(": ").append(outcomes[d].damage).append("; ");
      }
      if (d > 0 && !outcomes[d].sameAs(outcomes[0])) {
        p.append(names.get(d)).append(" differs: ").append(outcomes[d].brief()).append(" against ")
          .append(outcomes[0].brief()).append("; ");
      }
    }
    if (c.data != null && !Arrays.equals(c.data, outcomes[0].bytes)) {
      p.append("a valid block decoded to ").append(outcomes[0].brief()).append("; ");
    }
    if (p.length() > 0) {
      problems.add("seed " + seed + " (" + (c.kind < 0 ? "margin probe" : KIND_NAMES[c.kind])
        + ", input at " + c.inputOffset + " with " + c.trail.length + " bytes after it, output at "
        + c.outputOffset + " capacity " + c.capacity + "): " + p + "block " + hex(c.block)
        + " trail " + hex(c.trail));
    }
    return outcomes[0].exception == null;
  }

  // ---- generated blocks

  @Test
  public void testGeneratedBlocks() throws ReflectiveOperationException {
    setUp();
    List<String> problems = new ArrayList<>();
    String blockSeed = System.getProperty(BLOCK_SEED_PROPERTY);
    if (blockSeed != null && !blockSeed.trim().isEmpty()) {
      long seed = Long.parseLong(blockSeed.trim());
      decode(make(seed), seed, problems);
      assertTrue(problems.isEmpty(), String.join("\n", problems));
      return;
    }
    int blocks = Integer.getInteger(BLOCKS_PROPERTY, DEFAULT_BLOCKS);
    long base = Long.getLong(SEED_PROPERTY, DEFAULT_SEED);
    for (int i = 0; i < blocks && problems.size() < 10; i++) {
      long seed = mix(base * 0x9E3779B97F4A7C15L + i);
      Case c = make(seed);
      kinds[c.kind]++;
      if (decode(c, seed, problems)) {
        accepted[c.kind]++;
      }
    }
    assertTrue(problems.isEmpty(), names + "\n" + String.join("\n", problems));
    for (int k = 0; k < kinds.length; k++) {
      assertTrue(kinds[k] > 0, "no " + KIND_NAMES[k] + " blocks");
    }
    assertTrue(accepted[COMPRESSOR] > 0 && accepted[STRUCTURED] > 0, "accepted blocks");
  }

  static long mix(long z) {
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
    return z ^ (z >>> 31);
  }

  static byte[] bytes(SplittableRandom r, int n) {
    byte[] b = new byte[n];
    for (int i = 0; i < n; i++) {
      b[i] = (byte) r.nextInt(256);
    }
    return b;
  }

  static String hex(byte[] b) {
    StringBuilder sb = new StringBuilder();
    for (byte x : b) {
      sb.append(String.format("%02x", x & 0xFF));
    }
    return sb.toString();
  }

  /** Data of several kinds, mostly small, sometimes up to 70000 bytes. */
  static byte[] data(SplittableRandom r) {
    int size = r.nextInt(20) == 0 ? r.nextInt(70000) : r.nextInt(r.nextBoolean() ? 300 : 3000);
    byte[] d = new byte[size];
    switch (r.nextInt(7)) {
      case 0: {
        String[] words = { "row", "family", "qualifier", "value", "timestamp", "region", "a" };
        int i = 0;
        while (i < size) {
          byte[] w = words[r.nextInt(words.length)].getBytes(StandardCharsets.US_ASCII);
          for (int j = 0; j < w.length && i < size; j++) {
            d[i++] = w[j];
          }
          if (i < size) {
            d[i++] = (byte) (r.nextInt(4) == 0 ? r.nextInt(256) : ' ');
          }
        }
        break;
      }
      case 1: {
        byte[] pattern = bytes(r, 1 + r.nextInt(24));
        for (int i = 0; i < size; i++) {
          d[i] = pattern[i % pattern.length];
        }
        break;
      }
      case 2:
        return bytes(r, size);
      case 3: {
        int alphabet = 2 + r.nextInt(3);
        for (int i = 0; i < size; i++) {
          d[i] = (byte) ('a' + r.nextInt(alphabet));
        }
        break;
      }
      case 4:
        break;
      default: {
        // Runs of zeros, copies at short and long distances, and random bytes
        int i = 0;
        while (i < size) {
          int n = Math.min(size - i, 1 + r.nextInt(80));
          int what = r.nextInt(3);
          int distance = 1 + r.nextInt(r.nextBoolean() ? 20 : 3000);
          for (int j = 0; j < n; j++, i++) {
            if (what == 0) {
              d[i] = 0;
            } else if (what == 1 && i >= distance) {
              d[i] = d[i - distance];
            } else {
              d[i] = (byte) r.nextInt(256);
            }
          }
        }
        break;
      }
    }
    return d;
  }

  /**
   * Builds a block element by element, and the data it decodes to while it is valid. The block
   * starts with the varint of the decoded length, written by {@link #finish}.
   */
  static final class Builder {
    final ByteArrayOutputStream elements = new ByteArrayOutputStream();
    final ByteArrayOutputStream data = new ByteArrayOutputStream();
    boolean valid = true;
    /** The decoded size, counting invalid copies as if they were valid. */
    int decoded;

    /** A literal, in the one byte form up to 60 bytes, else with 1 to 4 length bytes. */
    void literal(byte[] literal) {
      literal(literal, 0);
    }

    /**
     * A literal with its length in at least {@code minLengthBytes} bytes after the tag (0 for the
     * one byte form where it fits).
     */
    void literal(byte[] literal, int minLengthBytes) {
      int n = literal.length;
      int lengthBytes = n <= 60 && minLengthBytes == 0
        ? 0
        : Math.max(minLengthBytes,
          n - 1 < 0x100 ? 1 : n - 1 < 0x10000 ? 2 : n - 1 < 0x1000000 ? 3 : 4);
      if (lengthBytes == 0) {
        elements.write((n - 1) << 2);
      } else {
        elements.write((59 + lengthBytes) << 2);
        for (int i = 0; i < lengthBytes; i++) {
          elements.write((n - 1) >>> (8 * i));
        }
      }
      elements.write(literal, 0, n);
      if (valid) {
        data.write(literal, 0, n);
      }
      decoded += n;
    }

    /** The input bytes of a literal of this length in the one byte form (length at most 60). */
    static int literalSize(int length) {
      return 1 + length;
    }

    /**
     * A copy of the given kind: 1 (one byte offset: length 4 to 11, offset below 2048), 2 (two byte
     * offset: length 1 to 64, offset below 65536) or 4 (four byte offset: length 1 to 64).
     */
    void copy(int kind, int length, int offset) {
      if (kind == 1) {
        elements.write(1 | (length - 4) << 2 | (offset >>> 8) << 5);
        elements.write(offset);
      } else if (kind == 2) {
        elements.write(2 | (length - 1) << 2);
        elements.write(offset);
        elements.write(offset >>> 8);
      } else {
        elements.write(3 | (length - 1) << 2);
        for (int i = 0; i < 4; i++) {
          elements.write(offset >>> (8 * i));
        }
      }
      if (valid) {
        byte[] d = data.toByteArray();
        int from = d.length - offset;
        if (offset <= 0 || from < 0) {
          valid = false;
        } else {
          byte[] copy = new byte[length];
          for (int i = 0; i < length; i++) {
            copy[i] = i < offset ? d[from + i] : copy[i - offset];
          }
          data.write(copy, 0, length);
        }
      }
      decoded += length;
    }

    static int copySize(int kind) {
      return kind == 1 ? 2 : kind == 2 ? 3 : 5;
    }

    /** The block: the varint of {@code length}, then the elements. */
    byte[] finish(int length) {
      ByteArrayOutputStream b = new ByteArrayOutputStream();
      int v = length;
      while ((v & ~0x7F) != 0) {
        b.write((v & 0x7F) | 0x80);
        v >>>= 7;
      }
      b.write(v);
      byte[] e = elements.toByteArray();
      b.write(e, 0, e.length);
      return b.toByteArray();
    }
  }

  /** An element length biased to the edges of the fast loop's moves (8, 16, 32, 60, 64). */
  static int length(SplittableRandom r, int max) {
    int[] edges = { 1, 4, 7, 8, 9, 15, 16, 17, 31, 32, 33, 59, 60, 63, 64 };
    int x = r.nextInt(10);
    int n = x < 4 ? edges[r.nextInt(edges.length)] : x < 8 ? 1 + r.nextInt(16) : 1 + r.nextInt(64);
    return Math.min(n, max);
  }

  /** An offset: 8 to 20, below 8, around the decoded size, 0, far, or anywhere before. */
  static int offset(SplittableRandom r, int decoded, int max) {
    int x = r.nextInt(100);
    int o;
    if (x < 30) {
      o = 8 + r.nextInt(13);
    } else if (x < 45) {
      o = 1 + r.nextInt(7);
    } else if (x < 65) {
      o = decoded + r.nextInt(5) - 2;
    } else if (x < 68) {
      o = 0;
    } else if (x < 72) {
      o = 1 + r.nextInt(max);
    } else {
      o = 1 + r.nextInt(Math.max(1, Math.min(decoded, max)));
    }
    return Math.max(0, Math.min(max, o));
  }

  /** Random elements of every kind biased to the edges, with a right or wrong recorded length. */
  static Builder structured(SplittableRandom r, Case c) {
    Builder b = new Builder();
    if (r.nextInt(3) == 0) {
      b.literal(bytes(r, 8 + r.nextInt(60)));
    }
    int elements = r.nextInt(4) == 0 ? r.nextInt(200) : r.nextInt(16);
    for (int i = 0; i < elements; i++) {
      int x = r.nextInt(100);
      if (x < 30) {
        int n = r.nextInt(10) == 0 ? 61 + r.nextInt(400) : length(r, 60);
        b.literal(bytes(r, n), r.nextInt(20) == 0 ? 1 + r.nextInt(4) : 0);
      } else if (x < 55) {
        b.copy(1, 4 + r.nextInt(8), offset(r, b.decoded, 2047));
      } else if (x < 90) {
        b.copy(2, length(r, 64), offset(r, b.decoded, 65535));
      } else {
        int o = r.nextInt(10) == 0 ? -1 - r.nextInt(1000) : offset(r, b.decoded, 1 << 20);
        b.copy(4, length(r, 64), o);
      }
    }
    int recorded = b.decoded;
    int y = r.nextInt(100);
    if (y >= 85) {
      recorded = Math.max(0, recorded + r.nextInt(9) - 4);
      if (recorded != b.decoded) {
        b.valid = false;
      }
    }
    c.block = b.finish(recorded);
    if (y >= 95 && c.block.length > 1) {
      // Cut inside the last element
      c.block =
        Arrays.copyOf(c.block, c.block.length - 1 - r.nextInt(Math.min(4, c.block.length - 1)));
      b.valid = false;
    }
    return b;
  }

  /** Changes one or two things in a block; a truncated block may get its rest after the limit. */
  static byte[] mutate(SplittableRandom r, byte[] block, Case c) {
    byte[] m = block.clone();
    int count = 1 + r.nextInt(2);
    for (int k = 0; k < count; k++) {
      if (m.length == 0) {
        m = bytes(r, 1 + r.nextInt(4));
        continue;
      }
      switch (r.nextInt(7)) {
        case 0: {
          int flips = 1 + r.nextInt(3);
          for (int i = 0; i < flips; i++) {
            m[r.nextInt(m.length)] ^= (byte) (1 + r.nextInt(255));
          }
          break;
        }
        case 1: {
          // A tag of another kind, or with an extreme length field
          int[] values = { 0x00, 0xFF, 0xF0, 0xEC, 0xF4, 0xF8, 0xFC, 0x01, 0x02, 0x03, 0xFE, 0xFD };
          m[r.nextInt(m.length)] = (byte) values[r.nextInt(values.length)];
          break;
        }
        case 2: {
          int keep = m.length - 1 - r.nextInt(Math.min(m.length, 40));
          if (r.nextBoolean()) {
            c.trail = Arrays.copyOfRange(m, keep, m.length);
          }
          m = Arrays.copyOf(m, keep);
          break;
        }
        case 3: {
          byte[] n = Arrays.copyOf(m, m.length + 1 + r.nextInt(10));
          for (int i = m.length; i < n.length; i++) {
            n[i] = (byte) r.nextInt(256);
          }
          m = n;
          break;
        }
        case 4: {
          int p = r.nextInt(m.length);
          byte[] n = new byte[m.length - 1];
          System.arraycopy(m, 0, n, 0, p);
          System.arraycopy(m, p + 1, n, p, m.length - p - 1);
          m = n;
          break;
        }
        case 5: {
          if (m.length >= 2) {
            // An offset-sized pair of bytes with a small or extreme value
            int[] lows = { 8, 0, 1, 7, 9, 15, 16, 0xFF };
            int p = r.nextInt(m.length - 1);
            int low = lows[r.nextInt(lows.length)];
            m[p] = (byte) low;
            m[p + 1] = (byte) (low == 0xFF ? 0xFF : 0);
          }
          break;
        }
        default: {
          int p = r.nextInt(m.length);
          m[p] = (byte) ((m[p] & 0x03) | (r.nextInt(64) << 2));
          break;
        }
      }
    }
    return m;
  }

  static int capacity(SplittableRandom r, int size) {
    int x = r.nextInt(100);
    int capacity;
    if (x < 40) {
      capacity = size;
    } else if (x < 80) {
      capacity = size + r.nextInt(74);
    } else if (x < 90) {
      capacity = size + r.nextInt(300);
    } else {
      capacity = r.nextInt(Math.max(1, size + 10));
    }
    return Math.max(0, capacity);
  }

  static Case make(long seed) {
    SplittableRandom r = new SplittableRandom(seed);
    Case c = new Case();
    int x = r.nextInt(100);
    c.kind = x < 8 ? RAW : r.nextInt(4);
    byte[] data = null;
    int size;
    if (c.kind == COMPRESSOR || c.kind == MUTATED_COMPRESSOR) {
      data = data(r);
      SnappyCompressor compressor = new SnappyCompressor();
      byte[] out = new byte[compressor.maxCompressedLength(data.length)];
      c.block = Arrays.copyOf(out, compressor.compress(data, 0, data.length, out, 0, out.length));
      size = data.length;
    } else if (c.kind == RAW) {
      Builder b = new Builder();
      c.block = r.nextBoolean()
        ? bytes(r, r.nextInt(r.nextBoolean() ? 30 : 300))
        : concat(b.finish(r.nextInt(400)), bytes(r, r.nextInt(300)));
      size = r.nextInt(400);
    } else {
      Builder b = structured(r, c);
      data = b.valid ? b.data.toByteArray() : null;
      size = b.decoded;
    }
    if (c.kind == MUTATED_COMPRESSOR || c.kind == MUTATED_STRUCTURED) {
      c.block = mutate(r, c.block, c);
      data = null;
    }
    c.capacity = capacity(r, size);
    if (data != null && c.capacity >= data.length) {
      c.data = data;
    }
    c.inputOffset = r.nextInt(14);
    c.outputOffset = r.nextInt(18);
    if (c.trail.length == 0) {
      int t = r.nextInt(4);
      if (t == 1) {
        c.trail = bytes(r, 1 + r.nextInt(80));
      } else if (t == 2) {
        c.trail = new byte[1 + r.nextInt(80)];
      }
    }
    return c;
  }

  static byte[] concat(byte[] a, byte[] b) {
    byte[] c = Arrays.copyOf(a, a.length + b.length);
    System.arraycopy(b, 0, c, a.length, b.length);
    return c;
  }

  // ---- length header

  /**
   * Every value of a fifth length byte, after four continuation bytes with no payload and with full
   * payload: 0x00 to 0x07 give a length of 2^28 times it (plus 2^28 - 1), 0x08 to 0x0F a negative
   * int, and anything above 0x0F, the continuation bit included, a length that does not fit in 32
   * bits. Every array decoder and the kernel for any kind of memory agree.
   */
  @Test
  public void testFifthLengthByte() throws ReflectiveOperationException {
    setUp();
    List<String> problems = new ArrayList<>();
    for (int prefix : new int[] { 0x80, 0xFF }) {
      for (int fifth = 0; fifth < 256; fifth++) {
        Case c = new Case();
        c.kind = -1;
        c.block =
          new byte[] { (byte) prefix, (byte) prefix, (byte) prefix, (byte) prefix, (byte) fifth };
        c.capacity = 16;
        c.data = prefix == 0x80 && fifth == 0 ? new byte[0] : null;
        decode(c, fifth, problems);
        String want =
          fifth > 0x0F ? "MalformedInputException: compressed length does not fit in 32 bits"
            : fifth >= 0x08 ? "MalformedInputException: negative compressed length"
            : prefix == 0x80 && fifth == 0 ? null
            : "IllegalArgumentException";
        String selected = run(1, c, fifth).brief();
        String kernel = kernelOutcome(c.block, c.capacity);
        for (String got : new String[] { selected, kernel }) {
          boolean ok = want == null ? got.equals("returned 0") : got.startsWith(want);
          if (!ok) {
            problems.add(String.format("prefix 0x%02x fifth 0x%02x: %s, want %s", prefix, fifth,
              got, want == null ? "returned 0" : want));
          }
        }
      }
    }
    assertTrue(problems.isEmpty(), String.join("\n", problems));
  }

  /** The outcome of the kernel for any kind of memory, given direct buffers it may not stage. */
  private static String kernelOutcome(byte[] block, int capacity) {
    ByteBuffer in = ByteBuffer.allocateDirect(block.length);
    in.put(block).flip();
    ByteBuffer out = ByteBuffer.allocateDirect(capacity);
    try {
      new SnappyDecompressor(false).decompress(in, out);
      return "returned " + out.position();
    } catch (MalformedInputException | IllegalArgumentException e) {
      return e.getClass().getSimpleName() + ": " + e.getMessage();
    }
  }

  // ---- margins

  /**
   * Places an element of every kind the fast loop takes or declines at input distances (from its
   * tag to the end of the block) and output distances (from its start to the end of the decoded
   * data) one byte inside, at, and one byte past the fast loop's margins, and after one byte fewer,
   * exactly, and one byte more than {@code MIN_FAST_OFFSET} bytes of output; copies at offsets
   * below, at and above {@code MIN_FAST_OFFSET}, at exactly the decoded length and one byte beyond
   * it. Every block must decode alike in every decoder, valid blocks to their data.
   */
  @Test
  public void testMargins() throws ReflectiveOperationException {
    setUp();
    List<String> problems = new ArrayList<>();
    SplittableRandom r = new SplittableRandom(DEFAULT_SEED);
    int[] distances = new int[6];
    long blocks = 0;
    // Probe elements: {kind, length}; kind 0 literal (one byte form), 5 literal with a length byte,
    // 1, 2 and 4 copies
    List<int[]> probes = new ArrayList<>();
    for (int n : new int[] { 1, 7, 8, 9, 15, 16, 17, 31, 32, 33, 48, 59, 60 }) {
      probes.add(new int[] { 0, n });
    }
    for (int n : new int[] { 1, 16, 60, 61, 100 }) {
      probes.add(new int[] { 5, n });
    }
    for (int n = 4; n <= 11; n++) {
      probes.add(new int[] { 1, n });
    }
    for (int n : new int[] { 1, 4, 8, 15, 16, 17, 24, 31, 32, 33, 40, 48, 63, 64 }) {
      probes.add(new int[] { 2, n });
    }
    for (int n : new int[] { 1, 16, 33, 64 }) {
      probes.add(new int[] { 4, n });
    }
    int in0 = fastInputMargin + 1;
    int out0 = fastOutputMargin + 1;
    for (int[] probe : probes) {
      int kind = probe[0];
      int length = probe[1];
      int[] offsets = kind == 0 || kind == 5
        ? new int[] { 0 }
        : new int[] { minFastOffset - 1, minFastOffset, minFastOffset + 1, 17, -1, -2 };
      for (int offsetChoice : offsets) {
        // The element at the edges of the end margins, after a long history
        for (int din = in0 - 2; din <= in0 + 2; din++) {
          for (int dout = out0 - 2; dout <= out0 + 2; dout++) {
            Case c = probeAtEnd(r, kind, length, offsetChoice, 200, din, dout);
            if (c != null) {
              blocks++;
              distances[din - in0 + 2]++;
              decodeAll(c, r, problems);
            }
          }
        }
        // The element after the first bytes of output, far from the end
        for (int start = minFastOffset - 1; start <= minFastOffset + 1; start++) {
          Case c = probeAtEnd(r, kind, length, offsetChoice, start, 300, 300);
          if (c != null) {
            blocks++;
            distances[5]++;
            decodeAll(c, r, problems);
          }
        }
      }
      if (problems.size() >= 10) {
        break;
      }
    }
    assertTrue(problems.isEmpty(), names + "\n" + String.join("\n", problems));
    for (int i = 0; i < 5; i++) {
      assertTrue(distances[i] > 0, "probes at input distance " + (in0 - 2 + i));
    }
    assertTrue(distances[5] > 0, "probes after the first output");
    assertTrue(blocks > 1000, "margin probes: " + blocks);
  }

  /** Decodes a case at a few placements in its arrays. */
  private void decodeAll(Case c, SplittableRandom r, List<String> problems) {
    for (int k = 0; k < 3; k++) {
      c.inputOffset = k == 0 ? 0 : r.nextInt(14);
      c.outputOffset = k == 0 ? 0 : r.nextInt(18);
      c.trail = k == 2 ? bytes(r, 1 + r.nextInt(80)) : new byte[0];
      decode(c, r.nextLong(), problems);
    }
  }

  /**
   * A block whose probe element starts after {@code start} bytes of output, with exactly
   * {@code inputDistance} bytes from its tag to the end of the block and {@code outputDistance}
   * bytes from its start to the end of the decoded data; or null if the tail that follows the probe
   * cannot make both distances. {@code offsetChoice} is the probe copy's offset, or -1 for exactly
   * the decoded length and -2 for one more.
   */
  static Case probeAtEnd(SplittableRandom r, int kind, int length, int offsetChoice, int start,
    int inputDistance, int outputDistance) {
    int probeSize =
      kind == 0 ? Builder.literalSize(length) : kind == 5 ? 2 + length : Builder.copySize(kind);
    // The tail: j literals of 60 bytes, one literal of a bytes (none if a = 0) and k two byte
    // offset copies, so inputDistance - probeSize = 61j + (a > 0 ? 1 + a : 0) + 3k and
    // outputDistance - length = 60j + a + (the copies' lengths, each 1 to 64)
    int inRest = inputDistance - probeSize;
    int outRest = outputDistance - length;
    for (int j = 0; j <= 8; j++) {
      for (int k = 0; k <= 40; k++) {
        int lit = inRest - 61 * j - 3 * k;
        int a = lit == 0 ? 0 : lit - 1;
        int copyBytes = outRest - 60 * j - a;
        if (lit >= 0 && lit != 1 && a <= 60 && copyBytes >= k && copyBytes <= 64 * k) {
          return probe(r, kind, length, offsetChoice, start, j, a, k, copyBytes);
        }
      }
    }
    return null;
  }

  /** The block of {@link #probeAtEnd} with the tail it found. */
  static Case probe(SplittableRandom r, int kind, int length, int offsetChoice, int start,
    int fullLiterals, int a, int k, int copyBytes) {
    {
      Builder b = new Builder();
      // History: start bytes of output, in literals of at most 60 bytes
      int h = start;
      while (h > 0) {
        int n = Math.min(h, 60);
        b.literal(bytes(r, n));
        h -= n;
      }
      int offset =
        offsetChoice >= 0 ? offsetChoice : offsetChoice == -1 ? b.decoded : b.decoded + 1;
      if (kind == 0 || kind == 5) {
        b.literal(bytes(r, length), kind == 5 ? 1 : 0);
      } else if (kind == 1 && (length < 4 || length > 11 || offset > 2047)) {
        return null;
      } else {
        b.copy(kind, length, offset);
      }
      for (int i = 0; i < fullLiterals; i++) {
        b.literal(bytes(r, 60));
      }
      if (a > 0) {
        b.literal(bytes(r, a));
      }
      for (int i = 0; i < k; i++) {
        int n = copyBytes / k + (i < copyBytes % k ? 1 : 0);
        b.copy(2, n, Math.max(1, Math.min(b.decoded, 8 + r.nextInt(64))));
      }
      Case c = new Case();
      c.kind = -1;
      c.block = b.finish(b.decoded);
      c.capacity = b.decoded + (r.nextBoolean() ? 0 : r.nextInt(70));
      c.data = b.valid ? b.data.toByteArray() : null;
      return c;
    }
  }
}
