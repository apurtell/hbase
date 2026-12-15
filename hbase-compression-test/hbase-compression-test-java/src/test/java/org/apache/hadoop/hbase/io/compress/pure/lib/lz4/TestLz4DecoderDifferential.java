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
package org.apache.hadoop.hbase.io.compress.pure.lib.lz4;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
 * Differential test of the LZ4 byte array decoder of the selected tier on generated blocks, valid,
 * malformed and placed at the margins of the decoder's fast loop.
 * <p>
 * Every block is decoded by five decoders, each into its own output array:
 * <ul>
 * <li>{@link Lz4LoopArrayDecompressor}, which decodes every sequence in one loop with every
 * check;</li>
 * <li>the selected tier's array decoder, {@link Lz4RawArrayDecompressor#INSTANCE};</li>
 * <li>a copy of the selected decoder class, loaded by a separate class loader with
 * {@value Tier#LZ4_LONG_FAST_MATCHES_PROPERTY} set to true, and one with it set to false, so that
 * both variants of the fast loop run on every platform in every test run;</li>
 * <li>the decoder for any kind of memory, {@link Lz4RawDecompressor}, on the same arrays.</li>
 * </ul>
 * All five must have the same outcome: the same return value and output bytes, or the same
 * {@link MalformedInputException} with the same message. None may change the input, or the output
 * array outside its range, and a valid block decoded into exactly its size must give its data.
 * <p>
 * The input sits at a random offset in its array, followed by random bytes, zeros, or, for a
 * truncated block, the rest of the block, none of which may change the outcome. The output sits at
 * a random offset with 80 bytes after its end, and each decoder's output array starts out filled
 * with different random bytes, so that a decoder that read output it had not written would differ
 * from the others.
 * <p>
 * The blocks come from fixed seeds. The system property {@value #BLOCKS_PROPERTY} sets the number
 * of blocks (default {@value #DEFAULT_BLOCKS}) for longer runs, {@value #SEED_PROPERTY} the base
 * seed, and {@value #BLOCK_SEED_PROPERTY} replays the single block of a seed a failure reports.
 */
@Tag(SmallTests.TAG)
public class TestLz4DecoderDifferential {

  /** System property: the number of blocks to decode. */
  public static final String BLOCKS_PROPERTY = "hbase.test.lz4.differential.blocks";
  /** System property: the base seed. */
  public static final String SEED_PROPERTY = "hbase.test.lz4.differential.seed";
  /** System property: the seed of the one block to decode, as a failure reports it. */
  public static final String BLOCK_SEED_PROPERTY = "hbase.test.lz4.differential.blockSeed";

  private static final int DEFAULT_BLOCKS = 40000;
  private static final long DEFAULT_SEED = 20261214L;
  private static final String PACKAGE = Lz4RawArrayDecompressor.class.getPackage().getName();
  private static final int POST = 80;
  private static final String[] NAMES =
    { "loop", "selected", "long wide", "long narrow", "short wide", "short narrow", "generic" };

  /** Kinds of generated block. */
  private static final int COMPRESSOR = 0;
  private static final int STRUCTURED = 1;
  private static final int MUTATED_COMPRESSOR = 2;
  private static final int MUTATED_STRUCTURED = 3;
  private static final int RAW = 4;
  private static final int MARGIN_PROBE = 5;
  private static final String[] KIND_NAMES = { "compressor", "structured", "mutated compressor",
    "mutated structured", "raw", "margin probe" };

  /** A decoder of byte arrays with the arguments of {@link Lz4RawArrayDecompressor}. */
  interface Decoder {
    int decompress(byte[] input, int inputOffset, int inputLimit, byte[] output, int outputOffset,
      int outputLimit);
  }

  /**
   * Defines the classes of the LZ4 package itself, from the class files of the test's class path,
   * and leaves every other class to its parent, so that the decoder classes it loads are separate
   * copies, with their own static state, that use the same memory access and exceptions.
   */
  static final class PackageCopyLoader extends ClassLoader {
    PackageCopyLoader(ClassLoader parent) {
      super(parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (!name.startsWith(PACKAGE + ".") || name.indexOf('.', PACKAGE.length() + 1) >= 0) {
        return super.loadClass(name, resolve);
      }
      synchronized (getClassLoadingLock(name)) {
        Class<?> c = findLoadedClass(name);
        if (c == null) {
          String resource = name.replace('.', '/') + ".class";
          try (InputStream in = getParent().getResourceAsStream(resource)) {
            if (in == null) {
              throw new ClassNotFoundException(name);
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n = in.read(buffer);
            while (n > 0) {
              bytes.write(buffer, 0, n);
              n = in.read(buffer);
            }
            byte[] b = bytes.toByteArray();
            c = defineClass(name, b, 0, b.length);
          } catch (IOException e) {
            throw new ClassNotFoundException(name, e);
          }
        }
        if (resolve) {
          resolveClass(c);
        }
        return c;
      }
    }
  }

  /**
   * Loads a copy of the selected decoder class with the long match and fixed copy variants set as
   * given, and checks that the copy has them.
   */
  static Decoder variantCopy(boolean longFastMatches, boolean wideFastCopies)
    throws ReflectiveOperationException {
    Class<?> selected = Lz4RawArrayDecompressor.INSTANCE.getClass();
    String[] properties =
      { Tier.LZ4_LONG_FAST_MATCHES_PROPERTY, Tier.LZ4_WIDE_FAST_COPIES_PROPERTY };
    boolean[] values = { longFastMatches, wideFastCopies };
    String[] previous = new String[properties.length];
    Class<?> copy;
    for (int i = 0; i < properties.length; i++) {
      previous[i] = System.getProperty(properties[i]);
      System.setProperty(properties[i], Boolean.toString(values[i]));
    }
    try {
      copy = Class.forName(selected.getName(), true,
        new PackageCopyLoader(TestLz4DecoderDifferential.class.getClassLoader()));
    } finally {
      for (int i = 0; i < properties.length; i++) {
        if (previous[i] == null) {
          System.clearProperty(properties[i]);
        } else {
          System.setProperty(properties[i], previous[i]);
        }
      }
    }
    assertTrue(copy != selected, "the copy of " + selected.getName() + " is a separate class");
    assertEquals(longFastMatches, Lz4ArrayDecoderVariant.staticField(copy, "LONG_FAST_MATCHES"),
      "long match variant of the copy of " + selected.getName());
    assertEquals(wideFastCopies, Lz4ArrayDecoderVariant.staticField(copy, "WIDE_FAST_COPIES"),
      "fixed copy variant of the copy of " + selected.getName());
    Constructor<?> constructor = copy.getDeclaredConstructor();
    constructor.setAccessible(true);
    Object instance = constructor.newInstance();
    Method method = copy.getMethod("decompress", byte[].class, int.class, int.class, byte[].class,
      int.class, int.class);
    method.setAccessible(true);
    return (input, inputOffset, inputLimit, output, outputOffset, outputLimit) -> {
      try {
        return (Integer) method.invoke(instance, input, inputOffset, inputLimit, output,
          outputOffset, outputLimit);
      } catch (InvocationTargetException e) {
        Throwable cause = e.getCause();
        if (cause instanceof RuntimeException) {
          throw (RuntimeException) cause;
        }
        if (cause instanceof Error) {
          throw (Error) cause;
        }
        throw new AssertionError(cause);
      } catch (IllegalAccessException e) {
        throw new AssertionError(e);
      }
    };
  }

  /** A generated block and where it is placed. */
  static final class Case {
    int kind;
    byte[] block;
    /** Bytes after the input limit. */
    byte[] trail = new byte[0];
    boolean continuation;
    int inputOffset;
    int outputOffset;
    int capacity;
    /** The data a valid block decodes to, when the capacity is exactly its size; or null. */
    byte[] data;
  }

  /** What one decoder did with a case. */
  static final class Outcome {
    int returned;
    byte[] bytes;
    String exception;
    boolean malformed;
    String damage;

    String brief() {
      return exception != null ? exception : "returned " + returned;
    }

    boolean sameAs(Outcome o) {
      if (exception != null || o.exception != null) {
        return malformed && o.malformed && exception.equals(o.exception);
      }
      return returned == o.returned && Arrays.equals(bytes, o.bytes);
    }
  }

  // Coverage of the fast loop's edges, counted by an independent parse of each block: [0] short
  // matches, [1] matches of 19 to 40 bytes
  private final long[][] inputDistance = new long[2][100];
  private final long[][] outputDistance = new long[2][100];
  private final long[] matchAtStart = new long[2];
  private final long[] matchBeforeStart = new long[2];
  private long truncatedWithContinuation;
  private final long[] kinds = new long[6];
  private final long[] accepted = new long[6];

  private Decoder[] decoders;

  @Test
  public void testGeneratedBlocks() throws ReflectiveOperationException {
    Lz4RawArrayDecompressor selected = Lz4RawArrayDecompressor.INSTANCE;
    Lz4RawArrayDecompressor loop = new Lz4LoopArrayDecompressor();
    decoders = new Decoder[] { loop::decompress, selected::decompress, variantCopy(true, true),
      variantCopy(true, false), variantCopy(false, true), variantCopy(false, false),
      (in, io, il, out, oo, ol) -> Lz4RawDecompressor.decompress(in, io, il, out, oo, ol) };
    String blockSeed = System.getProperty(BLOCK_SEED_PROPERTY);
    if (blockSeed != null && !blockSeed.trim().isEmpty()) {
      List<String> problems = new ArrayList<>();
      decode(Long.parseLong(blockSeed.trim()), problems);
      assertTrue(problems.isEmpty(), String.join("\n", problems));
      return;
    }
    int blocks = Integer.getInteger(BLOCKS_PROPERTY, DEFAULT_BLOCKS);
    long seed = Long.getLong(SEED_PROPERTY, DEFAULT_SEED);
    List<String> problems = new ArrayList<>();
    for (int i = 0; i < blocks && problems.size() < 10; i++) {
      decode(mix(seed * 0x9E3779B97F4A7C15L + i), problems);
    }
    assertTrue(problems.isEmpty(),
      Lz4ArrayDecoderVariant.describe() + "\n" + String.join("\n", problems));
    for (int k = 0; k < kinds.length; k++) {
      assertTrue(kinds[k] > 0, "no " + KIND_NAMES[k] + " blocks");
    }
    assertTrue(accepted[COMPRESSOR] > 0 && accepted[MARGIN_PROBE] > 0, "accepted blocks");
    if (blocks >= DEFAULT_BLOCKS) {
      checkCoverage();
    }
  }

  /** The blocks reached each edge of the fast loop of both variants, with both kinds of match. */
  private void checkCoverage() {
    int[] outputMargins = { Lz4ArrayDecoderVariant.FAST_OUTPUT_MARGIN_SHORT,
      Lz4ArrayDecoderVariant.FAST_OUTPUT_MARGIN_LONG };
    for (int kind = 0; kind < 2; kind++) {
      String what = kind == 0 ? "short matches" : "matches of 19 to 40 bytes";
      for (int d = -1; d <= 1; d++) {
        int in = Lz4ArrayDecoderVariant.FAST_INPUT_MARGIN + d;
        assertTrue(inputDistance[kind][in] > 0, what + " at input distance " + in);
        for (int margin : outputMargins) {
          if (kind == 1 && margin != Lz4ArrayDecoderVariant.FAST_OUTPUT_MARGIN_LONG) {
            continue;
          }
          assertTrue(outputDistance[kind][margin + d] > 0,
            what + " at output distance " + (margin + d));
        }
      }
      assertTrue(matchAtStart[kind] > 0, what + " starting at the output offset");
      assertTrue(matchBeforeStart[kind] > 0, what + " starting one byte before the output offset");
    }
    assertTrue(truncatedWithContinuation > 0, "truncated blocks followed by their continuation");
  }

  private void decode(long seed, List<String> problems) {
    Case c = make(seed);
    kinds[c.kind]++;
    if (c.continuation) {
      truncatedWithContinuation++;
    }
    coverage(c);
    Outcome[] outcomes = new Outcome[decoders.length];
    for (int d = 0; d < decoders.length; d++) {
      outcomes[d] = run(d, c, seed);
    }
    if (outcomes[0].exception == null) {
      accepted[c.kind]++;
    }
    StringBuilder p = new StringBuilder();
    for (int d = 0; d < outcomes.length; d++) {
      if (outcomes[d].damage != null) {
        p.append(NAMES[d]).append(": ").append(outcomes[d].damage).append("; ");
      }
      if (d > 0 && !outcomes[d].sameAs(outcomes[0])) {
        p.append(NAMES[d]).append(" differs: ").append(outcomes[d].brief()).append(" against ")
          .append(outcomes[0].brief()).append("; ");
      }
    }
    if (
      c.data != null && outcomes[0].exception == null && !Arrays.equals(c.data, outcomes[0].bytes)
    ) {
      p.append("a valid block decoded to other bytes; ");
    }
    if (p.length() > 0) {
      problems.add("block seed " + seed + " (" + KIND_NAMES[c.kind] + ", input at " + c.inputOffset
        + " with " + c.trail.length + " bytes after it, output at " + c.outputOffset + " capacity "
        + c.capacity + "): " + p + "block " + hex(c.block) + " trail " + hex(c.trail));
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
      o.returned = decoders[d].decompress(in, c.inputOffset, c.inputOffset + c.block.length, out,
        c.outputOffset, c.outputOffset + c.capacity);
      if (o.returned > c.capacity) {
        o.damage = "returned more than the capacity";
      } else if (o.returned >= 0) {
        o.bytes = Arrays.copyOfRange(out, c.outputOffset, c.outputOffset + o.returned);
      }
    } catch (MalformedInputException e) {
      o.exception = e.getMessage();
      o.malformed = true;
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

  // ---- generated blocks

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
          int n = Math.min(size - i, 1 + r.nextInt(48));
          int what = r.nextInt(3);
          int distance = 1 + r.nextInt(r.nextBoolean() ? 20 : 300);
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

  /** Builds a block sequence by sequence, and the data it decodes to while it is valid. */
  static final class Builder {
    final ByteArrayOutputStream block = new ByteArrayOutputStream();
    final ByteArrayOutputStream data = new ByteArrayOutputStream();
    boolean valid = true;
    /** The decoded size, counting invalid matches as if they were valid. */
    int decoded;

    private void length(int extra) {
      while (extra >= 255) {
        block.write(255);
        extra -= 255;
      }
      block.write(extra);
    }

    void sequence(byte[] literals, int offset, int matchLength) {
      int l = literals.length;
      int m = matchLength - 4;
      block.write((Math.min(l, 15) << 4) | Math.min(m, 15));
      if (l >= 15) {
        length(l - 15);
      }
      block.write(literals, 0, l);
      block.write(offset & 0xFF);
      block.write((offset >>> 8) & 0xFF);
      if (m >= 15) {
        length(m - 15);
      }
      if (valid) {
        data.write(literals, 0, l);
        byte[] d = data.toByteArray();
        int from = d.length - offset;
        if (offset == 0 || from < 0) {
          valid = false;
        } else {
          byte[] copy = new byte[matchLength];
          for (int i = 0; i < matchLength; i++) {
            copy[i] = i < offset ? d[from + i] : copy[i - offset];
          }
          data.write(copy, 0, matchLength);
        }
      }
      decoded += l + matchLength;
    }

    byte[] last(byte[] literals) {
      int l = literals.length;
      block.write(Math.min(l, 15) << 4);
      if (l >= 15) {
        length(l - 15);
      }
      block.write(literals, 0, l);
      if (valid) {
        data.write(literals, 0, l);
      }
      decoded += l;
      return block.toByteArray();
    }
  }

  /** A literal length: mostly short, some just past the token, some at the 255 steps. */
  static int literalLength(SplittableRandom r) {
    int x = r.nextInt(100);
    if (x < 60) {
      return r.nextInt(15);
    } else if (x < 75) {
      return 15 + r.nextInt(16);
    } else if (x < 85) {
      return r.nextInt(4);
    } else if (x < 90) {
      return 15 + 255 * (1 + r.nextInt(2)) + r.nextInt(3) - 1;
    }
    return r.nextInt(300);
  }

  /** A match length: short, 19 to 45 across the fast loop's limit of 40, and the 255 steps. */
  static int matchLength(SplittableRandom r) {
    int x = r.nextInt(100);
    if (x < 45) {
      return 4 + r.nextInt(15);
    } else if (x < 75) {
      return 19 + r.nextInt(27);
    } else if (x < 85) {
      return 4 + r.nextInt(5);
    } else if (x < 90) {
      return 19 + 255 * (1 + r.nextInt(2)) + r.nextInt(3) - 1;
    }
    return 4 + r.nextInt(600);
  }

  /** An offset: 8 to 20, below 8, around the start of the output, 0, or anywhere. */
  static int offset(SplittableRandom r, int distance) {
    int x = r.nextInt(100);
    if (x < 35) {
      return 8 + r.nextInt(13);
    } else if (x < 55) {
      return 1 + r.nextInt(7);
    } else if (x < 75) {
      return Math.max(0, Math.min(65535, distance + r.nextInt(6) - 3));
    } else if (x < 78) {
      return 0;
    } else if (x < 83) {
      return 1 + r.nextInt(65535);
    }
    return 1 + r.nextInt(Math.max(1, Math.min(distance, 4000)));
  }

  /** Random sequences biased to the edges, ending with literals, after a match, or mid-sequence. */
  static Builder structured(SplittableRandom r, Case c) {
    Builder b = new Builder();
    if (r.nextInt(3) == 0) {
      b.sequence(bytes(r, 8 + r.nextInt(80)), 8 + r.nextInt(8), 4 + r.nextInt(30));
    }
    int sequences = r.nextInt(4) == 0 ? r.nextInt(60) : r.nextInt(12);
    for (int i = 0; i < sequences; i++) {
      int l = literalLength(r);
      b.sequence(bytes(r, l), offset(r, b.decoded + l), matchLength(r));
    }
    int end = r.nextInt(100);
    if (end < 85) {
      c.block = b.last(bytes(r, r.nextInt(r.nextBoolean() ? 13 : 31)));
    } else if (end < 93) {
      c.block = b.block.toByteArray();
      b.valid = false;
    } else {
      // A token that announces a match, then a few bytes
      b.block.write((r.nextInt(16) << 4) | (1 + r.nextInt(15)));
      byte[] rest = bytes(r, r.nextInt(6));
      b.block.write(rest, 0, rest.length);
      c.block = b.block.toByteArray();
      b.valid = false;
    }
    return b;
  }

  /**
   * History, a run of sequences of the kinds the fast loop takes, then a probe sequence whose match
   * starts at a distance of 8 to 16, at, one byte before or one byte after the start of the output,
   * or closer than 8, then perhaps one more sequence, then the last literals.
   */
  static Builder marginProbe(SplittableRandom r, Case c) {
    Builder b = new Builder();
    b.sequence(bytes(r, 40 + r.nextInt(40)), 16 + r.nextInt(8), 4 + r.nextInt(30));
    int n = r.nextInt(6);
    for (int i = 0; i < n; i++) {
      b.sequence(bytes(r, r.nextInt(15)), 8 + r.nextInt(40),
        4 + r.nextInt(r.nextBoolean() ? 15 : 37));
    }
    int l = r.nextInt(17);
    int m = 4 + r.nextInt(r.nextInt(4) == 0 ? 300 : 40);
    int distance = b.decoded + l;
    int x = r.nextInt(10);
    int offset;
    if (x < 5) {
      offset = 8 + r.nextInt(9);
    } else if (x < 7) {
      offset = distance + r.nextInt(3) - 1;
    } else {
      offset = 1 + r.nextInt(8);
    }
    b.sequence(bytes(r, l), offset, m);
    if (r.nextInt(3) == 0) {
      b.sequence(bytes(r, r.nextInt(15)), 8 + r.nextInt(12), 4 + r.nextInt(37));
    }
    c.block = b.last(bytes(r, r.nextInt(30)));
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
      switch (r.nextInt(8)) {
        case 0: {
          int flips = 1 + r.nextInt(3);
          for (int i = 0; i < flips; i++) {
            m[r.nextInt(m.length)] ^= (byte) (1 + r.nextInt(255));
          }
          break;
        }
        case 1: {
          int[] values = { 0x00, 0xFF, 0x0F, 0xF0, 0xFE, 0x8F, 0xEF, 0x08 };
          m[r.nextInt(m.length)] = (byte) values[r.nextInt(values.length)];
          break;
        }
        case 2: {
          int keep = m.length - 1 - r.nextInt(Math.min(m.length, 40));
          if (r.nextBoolean()) {
            c.trail = Arrays.copyOfRange(m, keep, m.length);
            c.continuation = true;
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
          int p = r.nextInt(m.length + 1);
          byte[] n = new byte[m.length + 1];
          System.arraycopy(m, 0, n, 0, p);
          n[p] = (byte) r.nextInt(256);
          System.arraycopy(m, p, n, p + 1, m.length - p);
          m = n;
          break;
        }
        case 6: {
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
          m[p] = (byte) ((m[p] & 0x0F) | (r.nextInt(16) << 4));
          break;
        }
      }
    }
    return m;
  }

  static int capacity(SplittableRandom r, int size) {
    int x = r.nextInt(100);
    int capacity;
    if (x < 25) {
      capacity = size;
    } else if (x < 80) {
      capacity = size + r.nextInt(74) - 3;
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
    c.kind = x < 10 ? RAW : x < 23 ? MARGIN_PROBE : r.nextInt(4);
    byte[] data = null;
    int size;
    if (c.kind == COMPRESSOR || c.kind == MUTATED_COMPRESSOR) {
      data = data(r);
      Lz4Compressor compressor = new Lz4Compressor();
      byte[] out = new byte[compressor.maxCompressedLength(data.length)];
      c.block = Arrays.copyOf(out, compressor.compress(data, 0, data.length, out, 0, out.length));
      size = data.length;
    } else if (c.kind == RAW) {
      c.block = bytes(r, r.nextInt(r.nextBoolean() ? 30 : 200));
      size = r.nextInt(400);
    } else {
      Builder b = c.kind == MARGIN_PROBE ? marginProbe(r, c) : structured(r, c);
      data = b.valid ? b.data.toByteArray() : null;
      size = b.decoded;
    }
    if (
      c.kind == MUTATED_COMPRESSOR || c.kind == MUTATED_STRUCTURED
        || (c.kind == MARGIN_PROBE && r.nextInt(4) == 0)
    ) {
      c.block = mutate(r, c.block, c);
      data = null;
    }
    c.capacity = capacity(r, size);
    if (data != null && c.capacity == data.length) {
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

  /**
   * Counts, by an independent parse of the block, the sequences of the kinds the fast loop takes at
   * each distance from the end of the input and of the output, and those whose match starts at or
   * one byte before the start of the output.
   */
  private void coverage(Case c) {
    byte[] b = c.block;
    int ip = 0;
    int op = 0;
    while (ip < b.length) {
      int token = b[ip] & 0xFF;
      int tokenIndex = ip++;
      int l = token >>> 4;
      if (l == 15) {
        int value;
        do {
          if (ip >= b.length) {
            return;
          }
          value = b[ip++] & 0xFF;
          l += value;
        } while (value == 255);
      }
      if (ip + l + 2 > b.length) {
        return;
      }
      int matchOutput = op + l;
      int offset = (b[ip + l] & 0xFF) | (b[ip + l + 1] & 0xFF) << 8;
      ip += l + 2;
      int m = (token & 0xF) + 4;
      // 0 for a short match, 1 for a match of 19 to 40 bytes, -1 for a sequence of neither kind
      int kind = (token >>> 4) < 15 ? 0 : -1;
      if (m == 19) {
        if (ip >= b.length) {
          return;
        }
        if (kind == 0) {
          kind = (b[ip] & 0xFF) <= 21 ? 1 : -1;
        }
        int value;
        do {
          if (ip >= b.length) {
            return;
          }
          value = b[ip++] & 0xFF;
          m += value;
        } while (value == 255);
      }
      if (kind >= 0) {
        int in = b.length - tokenIndex;
        int out = c.capacity - op;
        if (in < 100) {
          inputDistance[kind][in]++;
        }
        if (out >= 0 && out < 100) {
          outputDistance[kind][out]++;
        }
        if (offset == matchOutput) {
          matchAtStart[kind]++;
        } else if (offset == matchOutput + 1) {
          matchBeforeStart[kind]++;
        }
      }
      if (offset == 0 || offset > matchOutput) {
        return;
      }
      op = matchOutput + m;
    }
  }
}
