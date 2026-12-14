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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.TreeSet;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Drives the sequence decoder of the selected tier directly with sequences of chosen literal
 * length, match length and offset, around every limit the decoder tests before copying: the space
 * left in the output, the literals left, the start of the data a match may refer to, and the
 * lengths and offsets of the short sequences it copies without further checks. Each limit is
 * crossed one byte inside, at, and one byte past, for every combination of lengths and offsets
 * around the others.
 * <p>
 * The decoding tables have one state each, whose code has a base value and enough extra bits to
 * give any length and offset, so a bit stream carries the three values of each sequence directly.
 * The result must be the same as that of a plain model of the decoder, and of
 * {@link ZstdArraySequenceDecoderReference}: the same output, or the same exception and message.
 * Bytes past the end of the output must be unchanged, as must the literals, and the output and
 * literals are also placed at the very end of their arrays, so that any access past them fails.
 */
@Tag(SmallTests.TAG)
public class TestZstdSequenceDecoderMargins {

  private static final int LITERALS_LENGTH_BITS = 16;
  private static final int MATCH_LENGTH_BITS = 16;
  private static final int OFFSET_BITS = 24;
  private static final int MIN_MATCH = 3;

  private static final int GUARD = 64;
  private static final byte GUARD_BYTE = (byte) 0xA7;

  /** One sequence: its literal length, match length and offset. */
  static final class Sequence {
    final int literalsLength;
    final int matchLength;
    final int offset;

    Sequence(int literalsLength, int matchLength, int offset) {
      this.literalsLength = literalsLength;
      this.matchLength = matchLength;
      this.offset = offset;
    }

    @Override
    public String toString() {
      return "(" + literalsLength + ", " + matchLength + ", " + offset + ")";
    }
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

  /** A decoding table entry with one state, as the decoders pack it. */
  private static long[] table(int base, int extraBits) {
    return new long[] { (base & 0xFFFF_FFFFL) | ((long) extraBits << 32) };
  }

  /**
   * The bit stream of the sequences: for each, its offset, match length and literal length, in the
   * order the decoder reads them, starting from the end of the stream. The tables have no state
   * bits.
   */
  private static byte[] bitStream(Sequence[] sequences) {
    BigInteger bits = BigInteger.ONE; // the end mark
    for (Sequence s : sequences) {
      bits = bits.shiftLeft(OFFSET_BITS).or(BigInteger.valueOf(s.offset - 1));
      bits = bits.shiftLeft(MATCH_LENGTH_BITS).or(BigInteger.valueOf(s.matchLength - MIN_MATCH));
      bits = bits.shiftLeft(LITERALS_LENGTH_BITS).or(BigInteger.valueOf(s.literalsLength));
    }
    byte[] bigEndian = bits.toByteArray();
    int length = (bits.bitLength() + 7) / 8;
    byte[] stream = new byte[length];
    for (int i = 0; i < length; i++) {
      stream[i] = bigEndian[bigEndian.length - 1 - i];
    }
    return stream;
  }

  /** The layout of one decode: where the history, the output and the literals are. */
  static final class Layout {
    final int history;
    final int outputSpace;
    final int literalsCount;
    final boolean atEnd;

    Layout(int history, int outputSpace, int literalsCount, boolean atEnd) {
      this.history = history;
      this.outputSpace = outputSpace;
      this.literalsCount = literalsCount;
      this.atEnd = atEnd;
    }

    @Override
    public String toString() {
      return "history " + history + ", output space " + outputSpace + ", literals " + literalsCount
        + ", at end " + atEnd;
    }
  }

  /**
   * Plain model of the decoder: the same checks in the same order, with the same messages, and byte
   * by byte copies.
   */
  private static int model(Sequence[] sequences, byte[] output, int outputOffset, int outputLimit,
    int outputStart, byte[] literals, int literalsOffset, int literalsLimit) {
    int op = outputOffset;
    int literalsInput = literalsOffset;
    for (Sequence s : sequences) {
      if (s.literalsLength + s.matchLength > outputLimit - op) {
        throw new MalformedInputException(0, "Output buffer too small");
      }
      if (s.literalsLength > literalsLimit - literalsInput) {
        throw new MalformedInputException(0, "Input is corrupted");
      }
      int match = op + s.literalsLength - s.offset;
      if (match < outputStart) {
        throw new MalformedInputException(0, "Input is corrupted");
      }
      for (int i = 0; i < s.literalsLength; i++) {
        output[op++] = literals[literalsInput++];
      }
      for (int i = 0; i < s.matchLength; i++) {
        output[op++] = output[match++];
      }
    }
    int last = literalsLimit - literalsInput;
    if (last > outputLimit - op) {
      throw new MalformedInputException(0, "Output buffer too small");
    }
    System.arraycopy(literals, literalsInput, output, op, last);
    return op + last - outputOffset;
  }

  private interface Kernel {
    int decode(byte[] output, int outputOffset, int outputLimit, int outputStart, byte[] literals,
      int literalsOffset, int literalsLimit);
  }

  private static Outcome run(Kernel kernel, Layout layout, long seed) {
    SplittableRandom random = new SplittableRandom(seed);
    int pad = layout.atEnd ? 0 : GUARD;
    // history, then the output space
    byte[] output = new byte[GUARD + layout.history + layout.outputSpace + pad];
    Arrays.fill(output, GUARD_BYTE);
    for (int i = GUARD; i < GUARD + layout.history; i++) {
      output[i] = (byte) random.nextInt();
    }
    int outputStart = GUARD;
    int outputOffset = GUARD + layout.history;
    int outputLimit = outputOffset + layout.outputSpace;
    // the literals, followed by the eight bytes the decoders may read past them, which the frame
    // decoder always provides
    byte[] literals = new byte[GUARD + layout.literalsCount + (layout.atEnd ? 8 : GUARD)];
    Arrays.fill(literals, GUARD_BYTE);
    for (int i = GUARD; i < GUARD + layout.literalsCount; i++) {
      literals[i] = (byte) random.nextInt();
    }
    byte[] literalsBefore = literals.clone();
    Outcome outcome;
    try {
      int n = kernel.decode(output, outputOffset, outputLimit, outputStart, literals, GUARD,
        GUARD + layout.literalsCount);
      outcome = new Outcome(Arrays.copyOfRange(output, outputOffset, outputOffset + n), null);
    } catch (RuntimeException e) {
      outcome = new Outcome(null, e.getClass().getName() + ": " + e.getMessage());
    }
    for (int i = outputLimit; i < output.length; i++) {
      assertEquals(GUARD_BYTE, output[i], "output byte " + (i - outputLimit) + " past the end");
    }
    for (int i = 0; i < GUARD; i++) {
      assertEquals(GUARD_BYTE, output[i], "output byte before the history");
    }
    assertArrayEquals(literalsBefore, literals, "literals changed");
    return outcome;
  }

  private static void check(Sequence[] sequences, Layout layout, long seed) {
    byte[] stream = bitStream(sequences);
    long[] literalsLengthTable = table(0, LITERALS_LENGTH_BITS);
    long[] matchLengthTable = table(MIN_MATCH, MATCH_LENGTH_BITS);
    long[] offsetTable = table(1, OFFSET_BITS);
    Kernel model = (output, outputOffset, outputLimit, outputStart, literals, literalsOffset,
      literalsLimit) -> model(sequences, output, outputOffset, outputLimit, outputStart, literals,
        literalsOffset, literalsLimit);
    Outcome expected = run(model, layout, seed);
    for (ZstdArraySequenceDecoder decoder : new ZstdArraySequenceDecoder[] {
      ZstdArraySequenceDecoder.INSTANCE, new ZstdArraySequenceDecoderReference() }) {
      Kernel kernel = (output, outputOffset, outputLimit, outputStart, literals, literalsOffset,
        literalsLimit) -> decoder.decode(stream, 0, stream.length, sequences.length,
          literalsLengthTable, 0, offsetTable, 0, matchLengthTable, 0, new int[] { 1, 4, 8 },
          output, outputOffset, outputLimit, outputStart, literals, literalsOffset, literalsLimit);
      Outcome actual = run(kernel, layout, seed);
      assertEquals(expected, actual,
        decoder.getClass().getSimpleName() + " " + Arrays.toString(sequences) + ", " + layout);
    }
  }

  private static final int[] LITERAL_LENGTHS = { 0, 1, 7, 8, 9, 15, 16, 17, 31, 32, 33, 40 };
  private static final int[] MATCH_LENGTHS = { 3, 4, 8, 9, 15, 16, 17, 24, 31, 32, 33, 34, 48 };
  private static final int[] OFFSETS = { 1, 2, 3, 4, 7, 8, 9, 15, 16, 17, 33, 100 };

  private static final int[] LITERALS_LEFT = { -1, 0, 1, 8, 15, 16, 17 };

  /**
   * One sequence after a lead sequence, with the output space after its start, the literals left
   * after its own, and the history before the output each one byte inside, at, and past what the
   * sequence needs, and the output space also around the fast path's margin of 48 bytes and the
   * eight byte copies of the general path.
   */
  @Test
  public void testSequenceAtEveryMargin() {
    long seed = 1;
    Sequence lead = new Sequence(5, 6, 3);
    int leadOutput = lead.literalsLength + lead.matchLength;
    for (int literalsLength : LITERAL_LENGTHS) {
      for (int matchLength : MATCH_LENGTHS) {
        for (int offset : OFFSETS) {
          Sequence s = new Sequence(literalsLength, matchLength, offset);
          Sequence[] sequences = { lead, s };
          // the history the match needs before the output, beyond the lead's output
          int history = offset - literalsLength - leadOutput;
          for (int left : LITERALS_LEFT) {
            int literalsCount = lead.literalsLength + literalsLength + left;
            int needed = literalsLength + matchLength + Math.max(0, left);
            TreeSet<Integer> rooms = new TreeSet<>();
            for (int d = -1; d <= 1; d++) {
              rooms.add(needed + d);
              rooms.add(needed + 8 + d);
              rooms.add(48 + d);
            }
            rooms.add(needed + 100);
            for (int room : rooms) {
              for (int h = history - 1; h <= history + 1; h++) {
                if (h < 0 || room < 0) {
                  continue;
                }
                for (boolean atEnd : new boolean[] { false, true }) {
                  check(sequences, new Layout(h, leadOutput + room, literalsCount, atEnd), seed++);
                }
              }
            }
          }
        }
      }
    }
  }

  /** Many sequences in a row, of random lengths and offsets around the margins. */
  @Test
  public void testRandomSequences() {
    SplittableRandom random = new SplittableRandom(0x4d617267696e73L);
    for (int c = 0; c < 3000; c++) {
      int count = random.nextInt(1, 40);
      Sequence[] sequences = new Sequence[count];
      int literals = 0;
      int output = 0;
      for (int i = 0; i < count; i++) {
        int literalsLength = LITERAL_LENGTHS[random.nextInt(LITERAL_LENGTHS.length)];
        int matchLength = MATCH_LENGTHS[random.nextInt(MATCH_LENGTHS.length)];
        int offset = OFFSETS[random.nextInt(OFFSETS.length)];
        if (random.nextInt(50) == 0) {
          literalsLength = random.nextInt(1000);
        }
        if (random.nextInt(50) == 0) {
          matchLength = random.nextInt(MIN_MATCH, 1000);
        }
        sequences[i] = new Sequence(literalsLength, matchLength, offset);
        literals += literalsLength;
        output += literalsLength + matchLength;
      }
      int left = random.nextInt(20);
      // enough history for every offset, or about none
      int maxOffset = OFFSETS[OFFSETS.length - 1];
      int history = (random.nextInt(4) == 0 ? 0 : maxOffset) + random.nextInt(-1, 2);
      int space = output + left + random.nextInt(-2, 60);
      if (space < 0 || history < 0) {
        continue;
      }
      check(sequences, new Layout(history, space, literals + left, random.nextBoolean()), c);
    }
  }

  /**
   * Random bit streams, including ones that run out before the last sequence or end within the
   * first eight bytes, decoded with single-state tables of random extra bits, up to the most a
   * sequence can carry, and repeat codes: the result must be the same as that of
   * {@link ZstdArraySequenceDecoderReference}, whatever it is.
   */
  @Test
  public void testRandomStreamsAgainstReference() {
    SplittableRandom random = new SplittableRandom(0x52616e646f6dL);
    for (int c = 0; c < 20000; c++) {
      int literalsLengthBits = random.nextInt(17);
      int matchLengthBits = random.nextInt(17);
      int offsetBits = random.nextInt(29);
      long[] literalsLengthTable =
        table(literalsLengthBits == 0 && random.nextBoolean() ? 0 : random.nextInt(1, 64),
          literalsLengthBits);
      long[] matchLengthTable = table(random.nextInt(MIN_MATCH, 64), matchLengthBits);
      long[] offsetTable =
        table(offsetBits <= 1 ? random.nextInt(2) : (1 << offsetBits) - 3, offsetBits);
      byte[] stream = new byte[random.nextInt(1, 48)];
      random.nextBytes(stream);
      stream[stream.length - 1] |= (byte) (1 << random.nextInt(8));
      int count = random.nextInt(1, 24);
      int[] previous = { random.nextInt(1, 300), random.nextInt(1, 300), random.nextInt(1, 300) };
      Layout layout = new Layout(random.nextInt(0, 400), random.nextInt(0, 3000),
        random.nextInt(0, 600), random.nextBoolean());
      Outcome expected = null;
      int[] expectedPrevious = null;
      for (ZstdArraySequenceDecoder decoder : new ZstdArraySequenceDecoder[] {
        new ZstdArraySequenceDecoderReference(), ZstdArraySequenceDecoder.INSTANCE }) {
        int[] offsets = previous.clone();
        Kernel kernel = (output, outputOffset, outputLimit, outputStart, literals, literalsOffset,
          literalsLimit) -> decoder.decode(stream, 0, stream.length, count, literalsLengthTable, 0,
            offsetTable, 0, matchLengthTable, 0, offsets, output, outputOffset, outputLimit,
            outputStart, literals, literalsOffset, literalsLimit);
        Outcome actual = run(kernel, layout, c);
        if (expected == null) {
          expected = actual;
          expectedPrevious = offsets;
        } else {
          assertEquals(expected, actual, "case " + c + ", " + layout);
          if (actual.error == null) {
            assertArrayEquals(expectedPrevious, offsets, "case " + c + " previous offsets");
          }
        }
      }
    }
  }

  /**
   * A sequence with as many extra bits as the decoder accepts, 16 for each length and 26 for the
   * offset, read when seven bits of the bit stream are already consumed, so that the stream runs
   * past what was loaded before the states are read. The decoder then stops, or fails if more
   * sequences follow, as {@link ZstdArraySequenceDecoderReference} does. The offset needs 64 MiB of
   * history.
   */
  @Test
  public void testStreamOverrunAfterLongSequence() {
    int offsetBits = 26;
    int literalsLength = 65540;
    int matchLength = 65541;
    int offset = (1 << offsetBits) - 3 + 5;
    for (int count = 1; count <= 3; count++) {
      // the fields of each sequence as the decoder reads them, then filler bits so that the
      // end mark leaves seven bits consumed in the last byte
      BigInteger bits = BigInteger.ONE;
      int length = 0;
      for (int i = 0; i < count; i++) {
        int ll = i == 0 ? literalsLength : 20;
        int ml = i == 0 ? matchLength : 20;
        int of = i == 0 ? offset : (1 << offsetBits) - 3 + 1000;
        bits = bits.shiftLeft(offsetBits).or(BigInteger.valueOf(of - ((1 << offsetBits) - 3)));
        bits = bits.shiftLeft(16).or(BigInteger.valueOf(ml - MIN_MATCH));
        bits = bits.shiftLeft(16).or(BigInteger.valueOf(ll));
        length += offsetBits + 32;
      }
      int filler = Math.floorMod(1 - length, 8) + 64;
      bits = bits.shiftLeft(filler);
      byte[] bigEndian = bits.toByteArray();
      byte[] stream = new byte[(bits.bitLength() + 7) / 8];
      for (int i = 0; i < stream.length; i++) {
        stream[i] = bigEndian[bigEndian.length - 1 - i];
      }
      long[] literalsLengthTable = table(0, 16);
      long[] matchLengthTable = table(MIN_MATCH, 16);
      long[] offsetTable = table((1 << offsetBits) - 3, offsetBits);
      Layout layout =
        new Layout(offset, 3 * (literalsLength + matchLength), 2 * literalsLength, false);
      Outcome expected = null;
      for (ZstdArraySequenceDecoder decoder : new ZstdArraySequenceDecoder[] {
        new ZstdArraySequenceDecoderReference(), ZstdArraySequenceDecoder.INSTANCE }) {
        final int sequences = count;
        Kernel kernel = (output, outputOffset, outputLimit, outputStart, literals, literalsOffset,
          literalsLimit) -> decoder.decode(stream, 0, stream.length, sequences, literalsLengthTable,
            0, offsetTable, 0, matchLengthTable, 0, new int[] { 1, 4, 8 }, output, outputOffset,
            outputLimit, outputStart, literals, literalsOffset, literalsLimit);
        Outcome actual = run(kernel, layout, count);
        if (expected == null) {
          expected = actual;
        } else {
          assertEquals(expected, actual, count + " sequences");
        }
      }
    }
  }
}
