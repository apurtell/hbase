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
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.SplittableRandom;
import java.util.stream.IntStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests of the Huffman literals decoder of the selected tier at the margins of its loops: the table
 * logs it decodes with a constant shift and the others, streams of a few bytes around the eight it
 * needs to reload without a test, and outputs of every size around the four symbols of each round.
 * <p>
 * Each case is a random Huffman code, with its description in the direct form of the format, and
 * random symbols coded with it in one stream or four; some cases are then corrupted. The decoder
 * reads the description with {@link Huffman#readTable} and decodes with the table that builds. The
 * result must be the same as that of {@link HuffmanArrayDecoderReference} decoding with the table
 * of the code's own log: the same output, or the same exception and message. For a valid case, the
 * output must also be the symbols. Bytes around the output must be unchanged, and the input and
 * output are also placed at the very end of their arrays, so that any access past them fails.
 */
@Tag(SmallTests.TAG)
public class TestHuffmanDecoderMargins {

  private static final int GUARD = 64;
  private static final byte GUARD_BYTE = (byte) 0xA7;

  /** A Huffman code: the weight of each symbol, zero for symbols that do not occur. */
  static final class Code {
    final int tableLog;
    final int[] weights;

    Code(int tableLog, int[] weights) {
      this.tableLog = tableLog;
      this.weights = weights;
    }

    /** The description of the code: the weights of all symbols but the last, four bits each. */
    byte[] description() {
      int described = weights.length - 1;
      byte[] description = new byte[1 + (described + 1) / 2];
      description[0] = (byte) (127 + described);
      for (int i = 0; i < described; i++) {
        description[1 + i / 2] |= (byte) (weights[i] << ((i & 1) == 0 ? 4 : 0));
      }
      return description;
    }

    /**
     * The decoding table of the code at its own log, as the decoders define it: the symbols of
     * weight one first, then those of weight two, and so on, each in symbol order, each covering
     * 2^(weight - 1) entries. Each entry holds the symbol in its low byte and the code length above
     * it, the layout {@link HuffmanArrayDecoderReference} decodes.
     */
    short[] table() {
      int[] rankStart = rankStarts();
      short[] table = new short[1 << tableLog];
      for (int symbol = 0; symbol < weights.length; symbol++) {
        int weight = weights[symbol];
        if (weight == 0) {
          continue;
        }
        int length = 1 << (weight - 1);
        Arrays.fill(table, rankStart[weight], rankStart[weight] + length,
          (short) (((tableLog + 1 - weight) << 8) | symbol));
        rankStart[weight] += length;
      }
      return table;
    }

    /** The code of each symbol: the top bits of the first entry of its range in the table. */
    int[] codes() {
      int[] rankStart = rankStarts();
      int[] codes = new int[weights.length];
      for (int symbol = 0; symbol < weights.length; symbol++) {
        int weight = weights[symbol];
        if (weight == 0) {
          continue;
        }
        codes[symbol] = rankStart[weight] >>> (weight - 1);
        rankStart[weight] += 1 << (weight - 1);
      }
      return codes;
    }

    private int[] rankStarts() {
      int[] count = new int[tableLog + 2];
      for (int weight : weights) {
        count[weight]++;
      }
      int[] rankStart = new int[tableLog + 2];
      int next = 0;
      for (int weight = 1; weight <= tableLog; weight++) {
        rankStart[weight] = next;
        next += count[weight] << (weight - 1);
      }
      return rankStart;
    }

    /** The symbols that occur. */
    int[] symbols() {
      return IntStream.range(0, weights.length).filter(s -> weights[s] != 0).toArray();
    }
  }

  /**
   * A random complete code of the given log: a binary tree grown by splitting leaves, starting with
   * a path to the full depth, so that there are codes of the longest length (the decoders require a
   * pair of them), with its leaves given to random symbols, the last of which always occurs (its
   * weight is implied by the others).
   */
  static Code randomCode(SplittableRandom random, int tableLog) {
    List<Integer> leaves = new ArrayList<>();
    // the share of the table of each leaf
    int value = 1 << tableLog;
    while (value > 1) {
      value >>= 1;
      leaves.add(value);
    }
    leaves.add(1);
    int maxLeaves = Math.min(129, 1 << tableLog);
    int leafCount = random.nextInt(leaves.size(), maxLeaves + 1);
    while (leaves.size() < leafCount) {
      int i = random.nextInt(leaves.size());
      int v = leaves.get(i);
      if (v == 1) {
        continue;
      }
      leaves.set(i, v >> 1);
      leaves.add(v >> 1);
    }
    int symbolCount = random.nextInt(leafCount, 130);
    int[] weights = new int[symbolCount];
    // the last symbol takes one leaf, the others go to random symbols before it
    List<Integer> positions = new ArrayList<>();
    for (int i = 0; i < symbolCount - 1; i++) {
      positions.add(i);
    }
    Collections.shuffle(positions, new Random(random.nextLong()));
    Collections.shuffle(leaves, new Random(random.nextLong()));
    weights[symbolCount - 1] = Integer.numberOfTrailingZeros(leaves.get(0)) + 1;
    for (int i = 1; i < leafCount; i++) {
      weights[positions.get(i - 1)] = Integer.numberOfTrailingZeros(leaves.get(i)) + 1;
    }
    return new Code(tableLog, weights);
  }

  /** One stream coding the symbols, the first decoded first, as the decoders read them. */
  static byte[] stream(Code code, int[] codes, byte[] symbols, int from, int to) {
    BigInteger bits = BigInteger.ONE; // the end mark
    for (int i = from; i < to; i++) {
      int symbol = symbols[i] & 0xFF;
      int length = code.tableLog + 1 - code.weights[symbol];
      bits = bits.shiftLeft(length).or(BigInteger.valueOf(codes[symbol]));
    }
    byte[] bigEndian = bits.toByteArray();
    int length = (bits.bitLength() + 7) / 8;
    byte[] stream = new byte[length];
    for (int i = 0; i < length; i++) {
      stream[i] = bigEndian[bigEndian.length - 1 - i];
    }
    return stream;
  }

  /**
   * The four streams of the symbols, after their jump table, or null if they do not fit it or there
   * are fewer symbols than four streams may hold.
   */
  static byte[] fourStreams(Code code, byte[] symbols) {
    int[] codes = code.codes();
    int segment = (symbols.length + 3) / 4;
    if (symbols.length < Constants.MIN_LITERALS_FOR_4_STREAMS || symbols.length < 3 * segment) {
      return null;
    }
    byte[][] streams = new byte[4][];
    for (int s = 0; s < 4; s++) {
      streams[s] =
        stream(code, codes, symbols, s * segment, s == 3 ? symbols.length : (s + 1) * segment);
    }
    if (streams[0].length > 0xFFFF || streams[1].length > 0xFFFF || streams[2].length > 0xFFFF) {
      return null;
    }
    int total = 6;
    for (byte[] stream : streams) {
      total += stream.length;
    }
    byte[] input = new byte[total];
    for (int s = 0; s < 3; s++) {
      input[2 * s] = (byte) streams[s].length;
      input[2 * s + 1] = (byte) (streams[s].length >>> 8);
    }
    int p = 6;
    for (byte[] stream : streams) {
      System.arraycopy(stream, 0, input, p, stream.length);
      p += stream.length;
    }
    return input;
  }

  /** What a decode did: the decoded bytes, or the exception and its message. */
  static final class Outcome {
    final byte[] bytes;
    final String error;

    Outcome(byte[] bytes, String error) {
      this.bytes = bytes;
      this.error = error;
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Outcome)) {
        return false;
      }
      Outcome other = (Outcome) o;
      return Arrays.equals(bytes, other.bytes) && Objects.equals(error, other.error);
    }

    @Override
    public int hashCode() {
      return Objects.hash(Arrays.hashCode(bytes), error);
    }

    @Override
    public String toString() {
      return error != null ? error : "decoded " + Arrays.toString(bytes);
    }
  }

  /**
   * Decodes the input, placed after a guard or at the very end of its array, into an output of the
   * given size, likewise placed, and checks that nothing around the output changed.
   */
  static Outcome run(HuffmanArrayDecoder decoder, short[] table, int tableLog, byte[] stream,
    boolean four, int outputSize, boolean atEnd) {
    byte[] input = new byte[GUARD + stream.length + (atEnd ? 0 : GUARD)];
    Arrays.fill(input, GUARD_BYTE);
    System.arraycopy(stream, 0, input, GUARD, stream.length);
    byte[] output = new byte[GUARD + outputSize + (atEnd ? 0 : GUARD)];
    Arrays.fill(output, GUARD_BYTE);
    Outcome outcome;
    try {
      if (four) {
        decoder.decode4Streams(table, tableLog, input, GUARD, GUARD + stream.length, output, GUARD,
          GUARD + outputSize);
      } else {
        decoder.decodeSingleStream(table, tableLog, input, GUARD, GUARD + stream.length, output,
          GUARD, GUARD + outputSize);
      }
      outcome = new Outcome(Arrays.copyOfRange(output, GUARD, GUARD + outputSize), null);
    } catch (RuntimeException e) {
      outcome = new Outcome(null, e.getClass().getName() + ": " + e.getMessage());
    }
    for (int i = 0; i < GUARD; i++) {
      assertEquals(GUARD_BYTE, output[i],
        decoder.getClass().getSimpleName() + ": output byte before the output");
    }
    for (int i = GUARD + outputSize; i < output.length; i++) {
      assertEquals(GUARD_BYTE, output[i],
        decoder.getClass().getSimpleName() + ": output byte " + (i - GUARD - outputSize)
          + " past the end of " + outputSize + ", four streams " + four + ", outcome " + outcome);
    }
    return outcome;
  }

  /**
   * Decodes the input with the reference decoder and the code's own table, and with the decoder of
   * the selected tier and the table read from the code's description; the outcomes must be the
   * same, and, if expected is given, its symbols.
   */
  static void check(Code code, byte[] stream, boolean four, int outputSize, boolean atEnd,
    byte[] expected, String what) {
    Huffman huffman = new Huffman();
    byte[] description = code.description();
    int read = huffman.readTable(description, 0, description.length);
    assertEquals(description.length, read, what + " description");
    Outcome reference = run(new HuffmanArrayDecoderReference(), code.table(), code.tableLog, stream,
      four, outputSize, atEnd);
    Outcome actual = run(HuffmanArrayDecoder.INSTANCE, huffman.getTable(), huffman.getTableLog(),
      stream, four, outputSize, atEnd);
    assertEquals(reference, actual, what);
    if (expected != null) {
      assertEquals(new Outcome(expected, null), actual, what);
    }
  }

  /** Random symbols of the code, each about as often as its share of the table. */
  static byte[] randomSymbols(SplittableRandom random, Code code, int count) {
    short[] table = code.table();
    byte[] symbols = new byte[count];
    for (int i = 0; i < count; i++) {
      symbols[i] = (byte) table[random.nextInt(table.length)];
    }
    return symbols;
  }

  /**
   * Random symbols of the code whose codes fill whole bytes, so that a stream of them ends with a
   * byte holding only the end mark, or null if none is found in a few tries.
   */
  private static byte[] symbolsFillingBytes(SplittableRandom random, Code code, int count) {
    for (int tries = 0; tries < 200; tries++) {
      byte[] symbols = randomSymbols(random, code, count);
      int bits = 0;
      for (byte symbol : symbols) {
        bits += code.tableLog + 1 - code.weights[symbol & 0xFF];
      }
      if (bits % 8 == 0) {
        return symbols;
      }
    }
    return null;
  }

  /**
   * Four streams whose codes fill whole bytes, so that the last byte of each holds only the end
   * mark and each stream starts with 8 bits consumed, the most a stream can start the first round
   * of the fast loop with, for codes of every log, with streams from the eight bytes the fast loop
   * needs to many rounds' worth.
   */
  @Test
  public void testFourStreamsEndingWithEndMarkAlone() {
    SplittableRandom random = new SplittableRandom(0x456e644d61726bL);
    int cases = 0;
    for (int tableLog = 1; tableLog <= Huffman.MAX_TABLE_LOG; tableLog++) {
      for (int k = 0; k < 20; k++) {
        Code code = randomCode(random, tableLog);
        // at least 64 symbols in each stream, so that each has at least eight bytes
        int size = 256 + random.nextInt(k < 10 ? 64 : 2000);
        int segment = (size + 3) / 4;
        byte[] symbols = new byte[size];
        boolean found = true;
        for (int s = 0; s < 4 && found; s++) {
          int count = s == 3 ? size - 3 * segment : segment;
          byte[] part = symbolsFillingBytes(random, code, count);
          if (part == null) {
            found = false;
          } else {
            System.arraycopy(part, 0, symbols, s * segment, count);
          }
        }
        byte[] input = found ? fourStreams(code, symbols) : null;
        if (input == null) {
          continue;
        }
        int start1 = 6;
        int start2 = start1 + ((input[0] & 0xFF) | (input[1] & 0xFF) << 8);
        int start3 = start2 + ((input[2] & 0xFF) | (input[3] & 0xFF) << 8);
        int start4 = start3 + ((input[4] & 0xFF) | (input[5] & 0xFF) << 8);
        for (int end : new int[] { start2, start3, start4, input.length }) {
          assertEquals(1, input[end - 1], "last byte of a stream");
        }
        check(code, input, true, size, random.nextBoolean(), symbols,
          "log " + tableLog + ", size " + size + ", weights " + Arrays.toString(code.weights));
        cases++;
      }
    }
    assertTrue(cases > 100, cases + " cases");
  }

  /**
   * Valid literals of every size up to 300 bytes, and some larger, in one stream and in four, for
   * codes of every log, so that the streams end at every alignment around the eight bytes the
   * decoders need to reload without a test, and the outputs end at every alignment around the four
   * symbols of each round.
   */
  @Test
  public void testValidLiterals() {
    SplittableRandom random = new SplittableRandom(0x48756666L);
    for (int tableLog = 1; tableLog <= Huffman.MAX_TABLE_LOG; tableLog++) {
      for (int k = 0; k < 6; k++) {
        Code code = randomCode(random, tableLog);
        for (int size = 1; size <= 300 + 40 * k; size += size < 300 ? 1 : 97) {
          byte[] symbols = randomSymbols(random, code, size);
          boolean atEnd = random.nextBoolean();
          String what =
            "log " + tableLog + ", size " + size + ", weights " + Arrays.toString(code.weights);
          check(code, stream(code, code.codes(), symbols, 0, size), false, size, atEnd, symbols,
            what + ", one stream");
          byte[] four = fourStreams(code, symbols);
          if (four != null && four.length >= 10) {
            check(code, four, true, size, atEnd, symbols, what + ", four streams");
          }
        }
      }
    }
  }

  /**
   * Codes of one symbol mostly, whose code is one bit long, and of symbols whose codes are all of
   * the longest length, so that the streams consume the fewest and the most bits per symbol.
   */
  @Test
  public void testShortestAndLongestCodes() {
    SplittableRandom random = new SplittableRandom(0x436f646573L);
    for (int tableLog = 1; tableLog <= Huffman.MAX_TABLE_LOG; tableLog++) {
      for (int k = 0; k < 20; k++) {
        Code code = randomCode(random, tableLog);
        int[] symbolsOfCode = code.symbols();
        int shortest = symbolsOfCode[0];
        int longest = symbolsOfCode[0];
        for (int s : symbolsOfCode) {
          if (code.weights[s] > code.weights[shortest]) {
            shortest = s;
          }
          if (code.weights[s] < code.weights[longest]) {
            longest = s;
          }
        }
        int size = random.nextInt(1, 400);
        byte[] symbols = new byte[size];
        Arrays.fill(symbols, (byte) (k % 2 == 0 ? shortest : longest));
        String what = "log " + tableLog + ", size " + size + ", " + (k % 2 == 0 ? "short" : "long");
        check(code, stream(code, code.codes(), symbols, 0, size), false, size, random.nextBoolean(),
          symbols, what);
        byte[] four = fourStreams(code, symbols);
        if (four != null && four.length >= 10) {
          check(code, four, true, size, random.nextBoolean(), symbols, what + ", four streams");
        }
      }
    }
  }

  /**
   * Four streams of one symbol whose code has the longest length of a table of
   * {@link Huffman#FAST_TABLE_LOG}, 11 bits, so that every round of the fast loop consumes 44 bits
   * of each stream and moves its loaded bytes back by the most a round can, for every output size
   * from 24 to 1000 bytes: the streams then end at every distance from the loaded bytes at which
   * the fast loop stops, and the rounds of each batch are bounded by the bytes left before them.
   */
  @Test
  public void testFourStreamsOfLongestCodes() {
    SplittableRandom random = new SplittableRandom(0x4c6f6e67L);
    int cases = 0;
    while (cases < 4) {
      Code code = randomCode(random, Huffman.FAST_TABLE_LOG);
      int longest = -1;
      for (int s : code.symbols()) {
        if (code.weights[s] == 1) {
          longest = s;
        }
      }
      if (longest < 0) {
        continue;
      }
      for (int size = 24; size <= 1000; size++) {
        byte[] symbols = new byte[size];
        Arrays.fill(symbols, (byte) longest);
        byte[] four = fourStreams(code, symbols);
        if (four == null) {
          continue;
        }
        check(code, four, true, size, (size & 1) == 0, symbols,
          "size " + size + ", weights " + Arrays.toString(code.weights));
      }
      cases++;
    }
  }

  /**
   * Valid literals corrupted: a random byte changed, the input cut short or extended, or an output
   * size off by a few bytes or much smaller, so that streams run out early or late, at every
   * alignment, and outputs end before the streams do. The result must be the same as that of the
   * reference decoder, whatever it is.
   */
  @Test
  public void testCorruptedLiterals() {
    SplittableRandom random = new SplittableRandom(0x436f7272L);
    for (int c = 0; c < 40000; c++) {
      int tableLog = random.nextInt(1, Huffman.MAX_TABLE_LOG + 1);
      Code code = randomCode(random, tableLog);
      int size = random.nextInt(1, 600);
      byte[] symbols = randomSymbols(random, code, size);
      boolean four = random.nextBoolean();
      byte[] input =
        four ? fourStreams(code, symbols) : stream(code, code.codes(), symbols, 0, size);
      if (input == null || input.length < 10) {
        continue;
      }
      int outputSize = size;
      switch (random.nextInt(5)) {
        case 0:
          input[random.nextInt(input.length)] ^= (byte) (1 << random.nextInt(8));
          break;
        case 1:
          input = Arrays.copyOf(input, Math.max(1, input.length - random.nextInt(1, 10)));
          break;
        case 2:
          input = Arrays.copyOf(input, input.length + random.nextInt(1, 10));
          input[input.length - 1] = (byte) random.nextInt(1, 256);
          break;
        case 3:
          outputSize = Math.max(1, size + random.nextInt(-8, 9));
          break;
        default:
          // much less output than the streams hold, so that the output, not the input, ends the
          // decoders' loops
          outputSize = random.nextInt(1, size + 1);
          break;
      }
      check(code, input, four, outputSize, random.nextBoolean(), null,
        "case " + c + ", log " + tableLog + ", size " + size + (four ? ", four streams" : ""));
    }
  }

  /**
   * Four streams decoded into an output of 0 to 5 bytes, fewer literals than four streams hold:
   * every decoder, including the one for any kind of memory, rejects them as malformed input,
   * whatever the streams hold.
   */
  @Test
  public void testFourStreamsOfTooFewLiterals() {
    SplittableRandom random = new SplittableRandom(0x4c61796f7574L);
    for (int c = 0; c < 200; c++) {
      int tableLog = random.nextInt(1, Huffman.MAX_TABLE_LOG + 1);
      Code code = randomCode(random, tableLog);
      byte[] input = fourStreams(code, randomSymbols(random, code, random.nextInt(6, 200)));
      if (input == null || input.length < 10) {
        continue;
      }
      for (int outputSize = 0; outputSize < Constants.MIN_LITERALS_FOR_4_STREAMS; outputSize++) {
        String what = "case " + c + ", output size " + outputSize;
        Huffman huffman = new Huffman();
        byte[] description = code.description();
        huffman.readTable(description, 0, description.length);
        for (Outcome outcome : new Outcome[] {
          run(new HuffmanArrayDecoderReference(), code.table(), code.tableLog, input, true,
            outputSize, false),
          run(HuffmanArrayDecoder.INSTANCE, huffman.getTable(), huffman.getTableLog(), input, true,
            outputSize, random.nextBoolean()) }) {
          assertNull(outcome.bytes, what + ": " + outcome);
          assertTrue(outcome.error.startsWith(MalformedInputException.class.getName()),
            what + ": " + outcome);
          assertTrue(outcome.error.contains("Not enough literals for four streams"),
            what + ": " + outcome);
        }
        byte[] output = new byte[outputSize + 16];
        final int size = outputSize;
        MalformedInputException e = assertThrows(MalformedInputException.class,
          () -> huffman.decode4Streams(input, 0, input.length, output, 0, size), what);
        assertTrue(e.getMessage().contains("Not enough literals for four streams"), what);
      }
    }
  }

  /**
   * The table read from a description decodes as the table of the code's own log: for codes of a
   * log below {@link Huffman#FAST_TABLE_LOG}, read at that log, each entry of the code's table is
   * repeated, with the same code length and symbol.
   */
  @Test
  public void testTableOfSmallerLog() {
    SplittableRandom random = new SplittableRandom(0x5461626c65L);
    for (int tableLog = 1; tableLog <= Huffman.MAX_TABLE_LOG; tableLog++) {
      for (int k = 0; k < 20; k++) {
        Code code = randomCode(random, tableLog);
        Huffman huffman = new Huffman();
        byte[] description = code.description();
        huffman.readTable(description, 0, description.length);
        int log = huffman.getTableLog();
        assertEquals(Math.max(tableLog, Huffman.FAST_TABLE_LOG), log, "table log");
        short[] expected = code.table();
        short[] actual = Arrays.copyOf(huffman.getTable(), 1 << log);
        int scale = log - tableLog;
        for (int i = 0; i < actual.length; i++) {
          // the code's own table has the symbol in the low byte, the decoders' the code length
          short e = expected[i >>> scale];
          short swapped = (short) (((e & 0xFF) << 8) | ((e >>> 8) & 0xFF));
          assertEquals(swapped, actual[i], "entry " + i + " of log " + tableLog);
        }
      }
    }
  }
}
