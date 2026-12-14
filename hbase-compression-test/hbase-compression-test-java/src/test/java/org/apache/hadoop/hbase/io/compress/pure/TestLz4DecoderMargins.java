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
 * least 23 bytes before the end of the input and at least 66 bytes before the end of the output,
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
 * both rejecting it with the same exception type. The input ends its array, so a read past it fails
 * where the array decoder checks bounds; the output sits between guard bytes, which must be
 * unchanged. Valid blocks must also decode to the bytes they were built from. All inputs come from
 * fixed seeds.
 */
@Tag(SmallTests.TAG)
public class TestLz4DecoderMargins {

  private static final long SEED = 0x4c7a344d61726731L;
  private static final int GUARD = 24;
  private static final byte GUARD_BYTE = (byte) 0x5A;

  /** The variant of the array decoder these tests run with, and its margins. */
  private static final boolean LONG_FAST_MATCHES = Lz4ArrayDecoderVariant.expectedLongFastMatches();
  private static final int FAST_INPUT_MARGIN = Lz4ArrayDecoderVariant.FAST_INPUT_MARGIN;
  private static final int FAST_OUTPUT_MARGIN = Lz4ArrayDecoderVariant.expectedFastOutputMargin();

  private final Lz4Decompressor decompressor = new Lz4Decompressor();
  private ByteBuffer directIn = ByteBuffer.allocateDirect(1 << 17);
  private ByteBuffer directOut = ByteBuffer.allocateDirect(1 << 17);

  /** What a decode did: the decoded bytes and return value, or the type of its rejection. */
  static final class Outcome {
    final byte[] bytes;
    final int returned;
    final Class<?> rejection;

    Outcome(byte[] bytes, int returned, Class<?> rejection) {
      this.bytes = bytes;
      this.returned = returned;
      this.rejection = rejection;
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
        && rejection == other.rejection;
    }

    @Override
    public int hashCode() {
      return Objects.hash(Arrays.hashCode(bytes), returned, rejection);
    }

    @Override
    public String toString() {
      return rejection != null
        ? "rejected with " + rejection.getSimpleName()
        : "bytes[" + bytes.length + "] returned " + returned;
    }
  }

  /** Decodes with the byte array decoder: input at the end of its array, output guarded. */
  private Outcome decodeArray(byte[] block, int capacity) {
    byte[] in = new byte[3 + block.length];
    System.arraycopy(block, 0, in, 3, block.length);
    byte[] out = new byte[GUARD + capacity + GUARD];
    Arrays.fill(out, GUARD_BYTE);
    Outcome outcome;
    try {
      int n = decompressor.decompress(in, 3, block.length, out, GUARD, capacity);
      assertTrue(n <= capacity, "returned more than the capacity");
      outcome = new Outcome(Arrays.copyOfRange(out, GUARD, GUARD + Math.max(n, 0)), n, null);
    } catch (MalformedInputException e) {
      outcome = new Outcome(null, 0, e.getClass());
    }
    for (int i = 0; i < GUARD; i++) {
      if (out[i] != GUARD_BYTE || out[GUARD + capacity + i] != GUARD_BYTE) {
        throw new AssertionError("the array decoder wrote outside its output range");
      }
    }
    return outcome;
  }

  /** Decodes with the decoder for any kind of memory, through direct buffers. */
  private Outcome decodeDirect(byte[] block, int capacity) {
    if (directIn.capacity() < block.length) {
      directIn = ByteBuffer.allocateDirect(block.length);
    }
    if (directOut.capacity() < capacity) {
      directOut = ByteBuffer.allocateDirect(capacity);
    }
    directIn.clear();
    directIn.put(block);
    directIn.flip();
    directOut.clear();
    directOut.limit(capacity);
    try {
      decompressor.decompress(directIn, directOut);
    } catch (MalformedInputException e) {
      return new Outcome(null, 0, e.getClass());
    }
    int n = directOut.position();
    byte[] result = new byte[n];
    directOut.flip();
    directOut.get(result);
    return new Outcome(result, n, null);
  }

  /** Both decoders must agree; returns the outcome. */
  private Outcome decodeBoth(byte[] block, int capacity, String what) {
    Outcome array = decodeArray(block, capacity);
    if (capacity == 0) {
      // Decoding into an empty buffer is only defined through the array API
      return array;
    }
    Outcome direct = decodeDirect(block, capacity);
    assertEquals(direct, array, what + ": the array decoder differs from the general decoder");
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
    assertEquals(FAST_INPUT_MARGIN, Lz4ArrayDecoderVariant.fastInputMargin(), what);
    assertEquals(FAST_OUTPUT_MARGIN, Lz4ArrayDecoderVariant.fastOutputMargin(), what);
  }

  /**
   * One sequence of every kind (short and long literals, short and long matches, distances below,
   * at and above eight) is placed near the end of a block, with the last literals and the output
   * capacity swept so that it starts at every distance around each margin of both buffers.
   */
  @Test
  public void testSequencesAtEveryMargin() {
    Random rand = new Random(SEED);
    int[] literalLengths = { 0, 1, 8, 9, 14, 15, 16 };
    int[] matchLengths = { 4, 8, 9, 16, 17, 18, 19, 24, 25, 32, 33, 40, 41, 273, 274 };
    int[] offsets = { 1, 4, 7, 8, 9, 15, 16, 64 };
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
        for (int offset : offsets) {
          for (int tail = 0; tail <= 26; tail++) {
            BlockBuilder b = new BlockBuilder();
            // History, then a few sequences of the common kind, then the probe
            b.sequence(bytes(rand, 70), 16, 20);
            for (int i = 0; i < 3; i++) {
              b.sequence(bytes(rand, 2), 24, 6);
            }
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
              Outcome outcome = decodeBoth(block, capacity, what);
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

  private static byte[] mutate(Random rand, byte[] block) {
    switch (rand.nextInt(4)) {
      case 0: {
        byte[] m = block.clone();
        int flips = 1 + rand.nextInt(3);
        for (int i = 0; i < flips && m.length > 0; i++) {
          m[rand.nextInt(m.length)] ^= (byte) (1 + rand.nextInt(255));
        }
        return m;
      }
      case 1:
        return Arrays.copyOf(block, Math.max(1, block.length - 1 - rand.nextInt(8)));
      case 2: {
        byte[] m = Arrays.copyOf(block, block.length + 1 + rand.nextInt(8));
        for (int i = block.length; i < m.length; i++) {
          m[i] = (byte) rand.nextInt(256);
        }
        return m;
      }
      default: {
        byte[] m = block.clone();
        if (m.length > 0) {
          m[rand.nextInt(m.length)] = (byte) (rand.nextBoolean() ? 0xFF : 0x00);
        }
        return m;
      }
    }
  }

  /**
   * Random valid blocks from the compressor and from random sequences, then corrupted copies of
   * them; both decoders must agree on all of them.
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
      Outcome outcome = decodeBoth(block, capacity, what);
      if (trial % 2 == 0) {
        assertTrue(outcome.accepted(), what + ": rejected the compressor's output");
      }
      if (outcome.accepted()) {
        assertTrue(valid, what + ": accepted a block with an invalid offset");
        assertArrayEquals(data, outcome.bytes, what);
      }
      for (int k = 0; k < 4; k++) {
        byte[] mutated = mutate(rand, block);
        decodeBoth(mutated, capacity, what + " mutation " + k);
        agreed++;
      }
    }
    assertEquals(12000, agreed);
  }
}
