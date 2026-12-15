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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4ArrayDecoderVariant;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks the LZ4 byte array decoder of the selected tier against the LZ4 decoder for any kind of
 * memory, which direct buffers use, at the margins the array decoder relies on, and on random valid
 * and corrupted blocks.
 * <p>
 * The array decoder decodes most sequences in a fast loop that runs only while a sequence starts at
 * least 24 bytes before the end of the input and at least 66 bytes before the end of the output,
 * and every other sequence with every check. Matches of 19 to 40 bytes take the fast loop in one
 * variant of the decoder and not in the other, selected by platform or by the system property
 * {@value Tier#LZ4_LONG_FAST_MATCHES_PROPERTY}; the test checks which variant it runs with, and the
 * lengths below cover both sides of each limit of that range. The general rules of the format put
 * further margins near the end of a block: the last five bytes are literals, and every sequence but
 * the last leaves 12 bytes of output and 8 bytes of input after its literals. Blocks are built
 * sequence by sequence so that a sequence of every kind falls one byte inside, exactly at, and one
 * byte past each of these margins, in the input and, through the output capacity, in the output.
 * <p>
 * For every input both decoders must have the same outcome: the same output and return value, or
 * both rejecting it with the same exception and message. Each decode places the input at a random
 * offset in its array, followed by nothing (so that a read past the input fails where the array
 * decoder checks bounds), by random bytes, by zeros, or, for a truncated block, by the rest of the
 * block. The output sits at a random offset, each decoder's output starts out filled with different
 * random bytes, and the bytes around the output range must be unchanged. Valid blocks must also
 * decode to the bytes they were built from. All inputs come from fixed seeds.
 */
@Tag(SmallTests.TAG)
public class TestLz4DecoderMargins {

  private static final long SEED = 0x4c7a344d61726731L;
  /** Bytes after the output range, which must be unchanged. */
  private static final int GUARD = 32;
  /** Probe offsets that place the match at, and one byte before, the start of the output. */
  private static final int AT_START = -1;
  private static final int BEFORE_START = -2;

  /** The variant of the array decoder these tests run with, and its margins. */
  private static final boolean LONG_FAST_MATCHES = Lz4ArrayDecoderVariant.expectedLongFastMatches();
  private static final boolean WIDE_FAST_COPIES = Lz4ArrayDecoderVariant.expectedWideFastCopies();
  private static final int FAST_INPUT_MARGIN = Lz4ArrayDecoderVariant.FAST_INPUT_MARGIN;
  private static final int FAST_OUTPUT_MARGIN = Lz4ArrayDecoderVariant.expectedFastOutputMargin();
  /** Where the decoder starts decoding two sequences per iteration, with both variants on. */
  private static final int PAIR_INPUT_MARGIN = Lz4ArrayDecoderVariant.PAIR_INPUT_MARGIN;
  private static final int PAIR_OUTPUT_MARGIN = Lz4ArrayDecoderVariant.PAIR_OUTPUT_MARGIN;

  private final Lz4Decompressor decompressor = new Lz4Decompressor();
  private ByteBuffer directIn = ByteBuffer.allocateDirect(1 << 17);
  private ByteBuffer directOut = ByteBuffer.allocateDirect(1 << 17);

  /** What a decode did: the decoded bytes and return value, or its rejection and message. */
  static final class Outcome {
    final byte[] bytes;
    final int returned;
    final Class<?> rejection;
    final String message;

    Outcome(byte[] bytes, int returned) {
      this.bytes = bytes;
      this.returned = returned;
      this.rejection = null;
      this.message = null;
    }

    Outcome(MalformedInputException e) {
      this.bytes = null;
      this.returned = 0;
      this.rejection = e.getClass();
      this.message = e.getMessage();
    }

    boolean accepted() {
      return rejection == null;
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Outcome)) {
        return false;
      }
      Outcome other = (Outcome) o;
      return Arrays.equals(bytes, other.bytes) && returned == other.returned
        && rejection == other.rejection && Objects.equals(message, other.message);
    }

    @Override
    public int hashCode() {
      return Objects.hash(Arrays.hashCode(bytes), returned, rejection, message);
    }

    @Override
    public String toString() {
      return rejection != null
        ? "rejected with " + rejection.getSimpleName() + ": " + message
        : "bytes[" + bytes.length + "] returned " + returned;
    }
  }

  /** Where a decode places the block and its output, and what surrounds them. */
  static final class Layout {
    final int inputOffset;
    final byte[] trail;
    final int outputOffset;
    final long staleSeed;

    /**
     * A random layout: the input at offset 0 to 13 followed by nothing, by up to 40 random bytes or
     * zeros, or by the given continuation if there is one; the output at offset 0 to 17.
     */
    Layout(Random rand, byte[] continuation) {
      inputOffset = rand.nextInt(14);
      outputOffset = rand.nextInt(18);
      staleSeed = rand.nextLong();
      int kind = rand.nextInt(4);
      if (kind == 3 && continuation != null) {
        trail = continuation;
      } else if (kind == 0) {
        trail = new byte[0];
      } else {
        trail = new byte[1 + rand.nextInt(40)];
        if (kind != 2) {
          rand.nextBytes(trail);
        }
      }
    }

    @Override
    public String toString() {
      return "input at " + inputOffset + " with " + trail.length + " bytes after it, output at "
        + outputOffset;
    }
  }

  /** Decodes with the byte array decoder. */
  private Outcome decodeArray(byte[] block, int capacity, Layout layout) {
    Random stale = new Random(layout.staleSeed);
    byte[] in = new byte[layout.inputOffset + block.length + layout.trail.length];
    stale.nextBytes(in);
    System.arraycopy(block, 0, in, layout.inputOffset, block.length);
    System.arraycopy(layout.trail, 0, in, layout.inputOffset + block.length, layout.trail.length);
    byte[] inCopy = in.clone();
    byte[] out = new byte[layout.outputOffset + capacity + GUARD];
    stale.nextBytes(out);
    byte[] outCopy = out.clone();
    Outcome outcome;
    try {
      int n = decompressor.decompress(in, layout.inputOffset, block.length, out,
        layout.outputOffset, capacity);
      assertTrue(n <= capacity, "returned more than the capacity");
      outcome = new Outcome(
        Arrays.copyOfRange(out, layout.outputOffset, layout.outputOffset + Math.max(n, 0)), n);
    } catch (MalformedInputException e) {
      outcome = new Outcome(e);
    }
    assertArrayEquals(inCopy, in, "the array decoder changed its input");
    for (int i = 0; i < out.length; i++) {
      if (
        (i < layout.outputOffset || i >= layout.outputOffset + capacity) && out[i] != outCopy[i]
      ) {
        throw new AssertionError("the array decoder wrote outside its output range");
      }
    }
    return outcome;
  }

  /** Decodes with the decoder for any kind of memory, through direct buffers. */
  private Outcome decodeDirect(byte[] block, int capacity, Layout layout) {
    int inLength = layout.inputOffset + block.length + layout.trail.length;
    int outLength = layout.outputOffset + capacity + GUARD;
    if (directIn.capacity() < inLength) {
      directIn = ByteBuffer.allocateDirect(inLength);
    }
    if (directOut.capacity() < outLength) {
      directOut = ByteBuffer.allocateDirect(outLength);
    }
    // Stale bytes that differ from the array decoder's
    Random stale = new Random(~layout.staleSeed);
    byte[] prefix = new byte[layout.inputOffset];
    stale.nextBytes(prefix);
    directIn.clear();
    directIn.put(prefix).put(block).put(layout.trail);
    directIn.limit(layout.inputOffset + block.length).position(layout.inputOffset);
    byte[] outCopy = new byte[outLength];
    stale.nextBytes(outCopy);
    directOut.clear();
    directOut.put(outCopy);
    directOut.limit(layout.outputOffset + capacity).position(layout.outputOffset);
    Outcome outcome;
    try {
      decompressor.decompress(directIn, directOut);
      int n = directOut.position() - layout.outputOffset;
      byte[] result = new byte[n];
      directOut.position(layout.outputOffset);
      directOut.get(result);
      outcome = new Outcome(result, n);
    } catch (MalformedInputException e) {
      outcome = new Outcome(e);
    }
    directOut.clear();
    for (int i = 0; i < outLength; i++) {
      if (
        (i < layout.outputOffset || i >= layout.outputOffset + capacity)
          && directOut.get(i) != outCopy[i]
      ) {
        throw new AssertionError("the general decoder wrote outside its output range");
      }
    }
    return outcome;
  }

  /** Both decoders must agree; returns the outcome. */
  private Outcome decodeBoth(byte[] block, int capacity, Layout layout, String what) {
    String where = what + " (" + layout + ")";
    Outcome array = decodeArray(block, capacity, layout);
    if (capacity == 0) {
      // Decoding into an empty buffer is only defined through the array API
      return array;
    }
    Outcome direct = decodeDirect(block, capacity, layout);
    assertEquals(direct, array, where + ": the array decoder differs from the general decoder");
    return array;
  }

  /** Builds a block sequence by sequence, and the data it decodes to when valid. */
  static final class BlockBuilder {
    final ByteArrayOutputStream block = new ByteArrayOutputStream();
    final ByteArrayOutputStream data = new ByteArrayOutputStream();
    boolean valid = true;
    /** Index in the block of the last token written, and the output index of its literals. */
    int lastTokenIndex;
    int lastOutputIndex;

    private void length(int extra) {
      while (extra >= 255) {
        block.write(255);
        extra -= 255;
      }
      block.write(extra);
    }

    /** A sequence: literals, then a match of the given offset and length (at least 4). */
    BlockBuilder sequence(byte[] literals, int offset, int matchLength) {
      lastTokenIndex = block.size();
      lastOutputIndex = data.size();
      int l = literals.length;
      int m = matchLength - 4;
      block.write((Math.min(l, 15) << 4) | Math.min(m, 15));
      if (l >= 15) {
        length(l - 15);
      }
      block.write(literals, 0, l);
      block.write(offset & 0xFF);
      block.write(offset >>> 8);
      if (m >= 15) {
        length(m - 15);
      }
      data.write(literals, 0, l);
      byte[] decoded = data.toByteArray();
      int from = decoded.length - offset;
      if (offset == 0 || from < 0) {
        valid = false;
      } else {
        byte[] copy = new byte[matchLength];
        for (int i = 0; i < matchLength; i++) {
          copy[i] = i < offset ? decoded[from + i] : copy[i - offset];
        }
        data.write(copy, 0, matchLength);
      }
      return this;
    }

    /** The last literals, which end the block. */
    byte[] last(byte[] literals) {
      int l = literals.length;
      block.write(Math.min(l, 15) << 4);
      if (l >= 15) {
        length(l - 15);
      }
      block.write(literals, 0, l);
      data.write(literals, 0, l);
      return block.toByteArray();
    }
  }

  private static byte[] bytes(Random rand, int n) {
    byte[] b = new byte[n];
    rand.nextBytes(b);
    return b;
  }

  /**
   * The selected array decoder is the variant the system property and the platform select, with the
   * margins of that variant.
   */
  @Test
  public void testDecoderVariant() {
    String what = Lz4ArrayDecoderVariant.describe();
    assertEquals(LONG_FAST_MATCHES, Lz4ArrayDecoderVariant.longFastMatches(), what);
    assertEquals(WIDE_FAST_COPIES, Lz4ArrayDecoderVariant.wideFastCopies(), what);
    assertEquals(FAST_INPUT_MARGIN, Lz4ArrayDecoderVariant.fastInputMargin(), what);
    assertEquals(FAST_OUTPUT_MARGIN, Lz4ArrayDecoderVariant.fastOutputMargin(), what);
    assertEquals(PAIR_INPUT_MARGIN,
      Lz4ArrayDecoderVariant.fastInputMargin() + Lz4ArrayDecoderVariant.pairInputStep(), what);
    assertEquals(PAIR_OUTPUT_MARGIN,
      Lz4ArrayDecoderVariant.fastOutputMargin() + Lz4ArrayDecoderVariant.pairOutputStep(), what);
  }

  /**
   * With both fast loop variants on, the decoder decodes two sequences per iteration while the
   * first starts at least {@value #PAIR_INPUT_MARGIN} bytes before the end of the input and
   * {@value #PAIR_OUTPUT_MARGIN} bytes before the end of the output, and tests neither margin for
   * the second. A fast sequence of each length the fast loop takes, followed by a sequence of every
   * kind, is placed so that the first starts one byte inside, at, and one byte past each of these
   * margins, with the other buffer's end both at its margin and far away.
   */
  @Test
  public void testPairsAtEveryMargin() {
    Random rand = new Random(SEED + 1);
    int[][] firsts = { { 0, 4 }, { 14, 4 }, { 0, 18 }, { 14, 18 }, { 0, 40 }, { 14, 40 } };
    int[] literalLengths = { 0, 14, 15 };
    int[] matchLengths = { 4, 18, 19, 40, 41 };
    int[] offsets = { 4, 8, 64 };
    Set<Integer> inputDistances = new HashSet<>();
    Set<Integer> outputDistances = new HashSet<>();
    for (int[] first : firsts) {
      for (int l : literalLengths) {
        for (int m : matchLengths) {
          for (int offset : offsets) {
            for (int tail = 0; tail <= 64; tail++) {
              BlockBuilder b = new BlockBuilder();
              b.sequence(bytes(rand, 70), 16, 20);
              b.sequence(bytes(rand, first[0]), 24, first[1]);
              int firstToken = b.lastTokenIndex;
              int firstOutput = b.lastOutputIndex;
              b.sequence(bytes(rand, l), offset, m);
              byte[] block = b.last(bytes(rand, tail));
              byte[] data = b.data.toByteArray();
              int inputDistance = block.length - firstToken;
              boolean inputAtMargin = Math.abs(inputDistance - PAIR_INPUT_MARGIN) <= 1;
              if (!inputAtMargin && tail != 64) {
                continue;
              }
              for (int d = -1; d <= 2; d++) {
                // The output's end one byte inside, at and one byte past its margin, or far away
                int outputDistance = d <= 1 ? PAIR_OUTPUT_MARGIN + d : PAIR_OUTPUT_MARGIN + 200;
                int capacity = firstOutput + outputDistance;
                if (!inputAtMargin && d > 1) {
                  continue;
                }
                String what = "first " + first[0] + "/" + first[1] + ", then literals " + l
                  + " match " + m + " offset " + offset + " tail " + tail + " capacity " + capacity;
                Outcome outcome = decodeBoth(block, capacity, new Layout(rand, null), what);
                if (outcome.accepted()) {
                  assertTrue(b.valid, what + ": accepted a block with an invalid offset");
                  assertArrayEquals(data, outcome.bytes, what);
                }
                if (inputAtMargin) {
                  inputDistances.add(inputDistance);
                }
                if (d <= 1) {
                  outputDistances.add(outputDistance);
                }
              }
            }
          }
        }
      }
    }
    for (int d = -1; d <= 1; d++) {
      assertTrue(inputDistances.contains(PAIR_INPUT_MARGIN + d), "pair input margin " + d);
      assertTrue(outputDistances.contains(PAIR_OUTPUT_MARGIN + d), "pair output margin " + d);
    }
  }

  /**
   * One sequence of every kind (short and long literals, short and long matches, distances below,
   * at and above eight, and matches that start exactly at and one byte before the start of the
   * output) is placed near the end of a block, with the last literals and the output capacity swept
   * so that it starts at every distance around each margin of both buffers.
   */
  @Test
  public void testSequencesAtEveryMargin() {
    Random rand = new Random(SEED);
    int[] literalLengths = { 0, 1, 8, 9, 14, 15, 16 };
    int[] matchLengths = { 4, 8, 9, 16, 17, 18, 19, 24, 25, 32, 33, 40, 41, 273, 274 };
    int[] offsets = { 1, 4, 7, 8, 9, 15, 16, 64, AT_START, BEFORE_START };
    // Distances from the end of each buffer at which the fast loop's two kinds of sequence were
    // placed: short matches, and matches of 19 to 40 bytes when this variant takes those
    Set<Integer> shortInputDistances = new HashSet<>();
    Set<Integer> shortOutputDistances = new HashSet<>();
    Set<Integer> longInputDistances = new HashSet<>();
    Set<Integer> longOutputDistances = new HashSet<>();
    int accepted = 0;
    int rejected = 0;
    for (int l : literalLengths) {
      for (int m : matchLengths) {
        for (int probeOffset : offsets) {
          for (int tail = 0; tail <= 26; tail++) {
            BlockBuilder b = new BlockBuilder();
            // History, then a few sequences of the common kind, then the probe
            b.sequence(bytes(rand, 70), 16, 20);
            for (int i = 0; i < 3; i++) {
              b.sequence(bytes(rand, 2), 24, 6);
            }
            int start = b.data.size() + l;
            int offset = probeOffset == AT_START ? start
              : probeOffset == BEFORE_START ? start + 1
              : probeOffset;
            b.sequence(bytes(rand, l), offset, m);
            int probeToken = b.lastTokenIndex;
            int probeOutput = b.lastOutputIndex;
            byte[] block = b.last(bytes(rand, tail));
            byte[] data = b.data.toByteArray();
            boolean shortKind = l <= 14 && m <= 18 && offset >= 8;
            boolean longKind = LONG_FAST_MATCHES && l <= 14 && m > 18 && m <= 40 && offset >= 8;
            for (int extra = -1; extra <= 50; extra++) {
              int capacity = data.length + extra;
              String what = "literals " + l + " match " + m + " offset " + offset + " tail " + tail
                + " capacity " + capacity;
              Outcome outcome = decodeBoth(block, capacity, new Layout(rand, null), what);
              if (outcome.accepted()) {
                accepted++;
                assertTrue(b.valid, what + ": accepted a block with an invalid offset");
                assertArrayEquals(data, outcome.bytes, what);
              } else {
                rejected++;
              }
              if (shortKind) {
                shortInputDistances.add(block.length - probeToken);
                shortOutputDistances.add(capacity - probeOutput);
              } else if (longKind) {
                longInputDistances.add(block.length - probeToken);
                longOutputDistances.add(capacity - probeOutput);
              }
            }
          }
        }
      }
    }
    // One byte inside, at, and one byte past each margin of the fast loop was reached, by each kind
    // of sequence the fast loop takes in this variant
    for (int d = -1; d <= 1; d++) {
      assertTrue(shortInputDistances.contains(FAST_INPUT_MARGIN + d), "input margin " + d);
      assertTrue(shortOutputDistances.contains(FAST_OUTPUT_MARGIN + d), "output margin " + d);
      if (LONG_FAST_MATCHES) {
        assertTrue(longInputDistances.contains(FAST_INPUT_MARGIN + d), "long, input margin " + d);
        assertTrue(longOutputDistances.contains(FAST_OUTPUT_MARGIN + d),
          "long, output margin " + d);
      }
    }
    assertTrue(accepted > 0 && rejected > 0, accepted + " accepted, " + rejected + " rejected");
  }

  /** Text-like, periodic, random and mixed data of many sizes, from a seed. */
  private static byte[] data(Random rand) {
    int kind = rand.nextInt(5);
    int size = rand.nextInt(10) == 0 ? rand.nextInt(70000) : rand.nextInt(2000);
    byte[] data = new byte[size];
    switch (kind) {
      case 0: {
        String[] words = { "row", "family", "qualifier", "value", "timestamp", "region", "a" };
        int i = 0;
        while (i < size) {
          byte[] w = words[rand.nextInt(words.length)].getBytes(StandardCharsets.US_ASCII);
          for (int j = 0; j < w.length && i < size; j++) {
            data[i++] = w[j];
          }
          if (i < size) {
            data[i++] = (byte) (rand.nextInt(4) == 0 ? rand.nextInt(256) : ' ');
          }
        }
        break;
      }
      case 1: {
        int period = 1 + rand.nextInt(24);
        byte[] pattern = bytes(rand, period);
        for (int i = 0; i < size; i++) {
          data[i] = pattern[i % period];
        }
        break;
      }
      case 2:
        rand.nextBytes(data);
        break;
      default: {
        // Runs of zeros, copies at random distances and random bytes, as in serialized cells
        int i = 0;
        while (i < size) {
          int n = Math.min(size - i, 1 + rand.nextInt(40));
          int what = rand.nextInt(3);
          for (int j = 0; j < n; j++, i++) {
            if (what == 0) {
              data[i] = 0;
            } else if (what == 1 && i > 0) {
              data[i] = data[Math.max(0, i - 1 - rand.nextInt(Math.min(i, 300)))];
            } else {
              data[i] = (byte) rand.nextInt(256);
            }
          }
        }
        break;
      }
    }
    return data;
  }

  /** A block of random sequences, valid or not, with long lengths and short distances. */
  private static BlockBuilder randomBlock(Random rand) {
    BlockBuilder b = new BlockBuilder();
    int sequences = rand.nextInt(30);
    for (int i = 0; i < sequences; i++) {
      int l = rand.nextInt(8) == 0 ? rand.nextInt(300) : rand.nextInt(20);
      int m = 4 + (rand.nextInt(8) == 0 ? rand.nextInt(300) : rand.nextInt(20));
      int decoded = b.data.size() + l;
      int offset = rand.nextInt(50) == 0
        ? rand.nextInt(65536)
        : 1 + rand.nextInt(Math.max(1, Math.min(decoded, rand.nextBoolean() ? 16 : 4000)));
      b.sequence(bytes(rand, l), offset, m);
    }
    return b;
  }

  /**
   * Returns a corrupted copy of the block, and for a truncated copy the bytes cut off, which a
   * decode may place after the input, or null.
   */
  private static byte[][] mutate(Random rand, byte[] block) {
    switch (rand.nextInt(4)) {
      case 0: {
        byte[] m = block.clone();
        int flips = 1 + rand.nextInt(3);
        for (int i = 0; i < flips && m.length > 0; i++) {
          m[rand.nextInt(m.length)] ^= (byte) (1 + rand.nextInt(255));
        }
        return new byte[][] { m, null };
      }
      case 1: {
        int keep = Math.max(1, block.length - 1 - rand.nextInt(8));
        return new byte[][] { Arrays.copyOf(block, keep),
          Arrays.copyOfRange(block, Math.min(keep, block.length), block.length) };
      }
      case 2: {
        byte[] m = Arrays.copyOf(block, block.length + 1 + rand.nextInt(8));
        for (int i = block.length; i < m.length; i++) {
          m[i] = (byte) rand.nextInt(256);
        }
        return new byte[][] { m, null };
      }
      default: {
        byte[] m = block.clone();
        if (m.length > 0) {
          m[rand.nextInt(m.length)] = (byte) (rand.nextBoolean() ? 0xFF : 0x00);
        }
        return new byte[][] { m, null };
      }
    }
  }

  /**
   * Random valid blocks from the compressor and from random sequences, then corrupted copies of
   * them, truncated copies among them followed by the bytes cut off; both decoders must agree on
   * all of them.
   */
  @Test
  public void testDifferentialOnRandomAndCorruptedBlocks() {
    Random rand = new Random(SEED + 1);
    Lz4Compressor compressor = new Lz4Compressor();
    int agreed = 0;
    for (int trial = 0; trial < 3000; trial++) {
      byte[] data;
      byte[] block;
      boolean valid;
      if (trial % 2 == 0) {
        data = data(rand);
        byte[] out = new byte[compressor.maxCompressedLength(data.length)];
        block = Arrays.copyOf(out, compressor.compress(data, 0, data.length, out, 0, out.length));
        valid = true;
      } else {
        BlockBuilder b = randomBlock(rand);
        block = b.last(bytes(rand, rand.nextInt(24)));
        data = b.data.toByteArray();
        valid = b.valid;
      }
      int capacity = data.length + (rand.nextInt(4) == 0 ? rand.nextInt(64) : 0);
      String what = "trial " + trial + " block of " + block.length + " bytes, capacity " + capacity;
      Outcome outcome = decodeBoth(block, capacity, new Layout(rand, null), what);
      if (trial % 2 == 0) {
        assertTrue(outcome.accepted(), what + ": rejected the compressor's output");
      }
      if (outcome.accepted()) {
        assertTrue(valid, what + ": accepted a block with an invalid offset");
        assertArrayEquals(data, outcome.bytes, what);
      }
      for (int k = 0; k < 4; k++) {
        byte[][] mutated = mutate(rand, block);
        decodeBoth(mutated[0], capacity, new Layout(rand, mutated[1]), what + " mutation " + k);
        agreed++;
      }
    }
    assertEquals(12000, agreed);
  }
}
