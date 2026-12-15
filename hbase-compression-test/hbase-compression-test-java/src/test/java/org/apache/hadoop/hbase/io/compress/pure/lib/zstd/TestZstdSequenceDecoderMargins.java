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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * {@link ZstdArraySequenceDecoderReference}: the same output, or the same exception and message,
 * and for a stream with bits left after the last sequence also the output of the sequences. Bytes
 * past the end of the output must be unchanged, as must the literals, and the output and literals
 * are also placed at the very end of their arrays, so that any access past them fails.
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
    return table(base, extraBits, 0);
  }

  /**
   * A decoding table of 2^stateBits states that all decode the same code and all read stateBits
   * bits for the next state, from a state base of zero: the states consume bits, as real ones do,
   * without changing what is decoded.
   */
  private static long[] table(int base, int extraBits, int stateBits) {
    long[] table = new long[1 << stateBits];
    Arrays.fill(table, (base & 0xFFFF_FFFFL) | ((long) extraBits << 32) | ((long) stateBits << 40));
    return table;
  }

  /**
   * The bit stream of the sequences: for each, its offset, match length and literal length, in the
   * order the decoder reads them, starting from the end of the stream, each field of the given
   * width (literal length, match length, offset), each but the last followed by random state bits
   * of the given widths (literal length, match length, offset states), after random initial states,
   * and then, if a seventh width is given, that many filler bits, which leave the stream not
   * consumed exactly.
   */
  private static byte[] bitStream(Sequence[] sequences, int[] widths) {
    SplittableRandom random = new SplittableRandom(sequences.length);
    BigInteger bits = BigInteger.ONE; // the end mark
    // the initial states, then for each sequence its values and its state updates
    bits = bits.shiftLeft(widths[3]).or(BigInteger.valueOf(random.nextInt(1 << widths[3])));
    bits = bits.shiftLeft(widths[5]).or(BigInteger.valueOf(random.nextInt(1 << widths[5])));
    bits = bits.shiftLeft(widths[4]).or(BigInteger.valueOf(random.nextInt(1 << widths[4])));
    for (int i = 0; i < sequences.length; i++) {
      Sequence s = sequences[i];
      bits = bits.shiftLeft(widths[2]).or(BigInteger.valueOf(s.offset - 1));
      bits = bits.shiftLeft(widths[1]).or(BigInteger.valueOf(s.matchLength - MIN_MATCH));
      bits = bits.shiftLeft(widths[0]).or(BigInteger.valueOf(s.literalsLength));
      if (i < sequences.length - 1) {
        bits = bits.shiftLeft(widths[3]).or(BigInteger.valueOf(random.nextInt(1 << widths[3])));
        bits = bits.shiftLeft(widths[4]).or(BigInteger.valueOf(random.nextInt(1 << widths[4])));
        bits = bits.shiftLeft(widths[5]).or(BigInteger.valueOf(random.nextInt(1 << widths[5])));
      }
    }
    if (widths.length > 6) {
      // filler bits at the start of the stream, which the decoders do not read
      bits = bits.shiftLeft(widths[6]);
    }
    return littleEndian(bits);
  }

  /** The bytes of a bit stream, the end mark in the last. */
  private static byte[] littleEndian(BigInteger bits) {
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
   * by byte copies. An offset of zero stands for a repeat offset that works out to zero. If the
   * stream is not consumed exactly, the decode fails after the sequences, before the literals left
   * over.
   */
  private static int model(Sequence[] sequences, boolean exact, byte[] output, int outputOffset,
    int outputLimit, int outputStart, byte[] literals, int literalsOffset, int literalsLimit) {
    int op = outputOffset;
    int literalsInput = literalsOffset;
    for (Sequence s : sequences) {
      if (s.offset == 0) {
        throw new MalformedInputException(0, "Repeat offset is zero");
      }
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
    if (!exact) {
      throw new MalformedInputException(0, "Sequence bit stream is not fully consumed");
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
    return run(kernel, layout, seed, 0);
  }

  /**
   * Runs one decode. If it fails because the stream is not consumed exactly, the outcome also holds
   * the first {@code written} bytes of the output, those of the sequences.
   */
  private static Outcome run(Kernel kernel, Layout layout, long seed, int written) {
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
      byte[] bytes = null;
      if (
        e.getMessage() != null
          && e.getMessage().contains("Sequence bit stream is not fully consumed")
      ) {
        bytes = Arrays.copyOfRange(output, outputOffset, outputOffset + written);
      }
      outcome = new Outcome(bytes, e.getClass().getName() + ": " + e.getMessage());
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

  /** The field widths of most tests: more extra bits than the decoders' fast loops take. */
  private static final int[] WIDE =
    { LITERALS_LENGTH_BITS, MATCH_LENGTH_BITS, OFFSET_BITS, 0, 0, 0 };

  private static void check(Sequence[] sequences, Layout layout, long seed) {
    check(sequences, layout, seed, WIDE);
  }

  private static Outcome check(Sequence[] sequences, Layout layout, long seed, int[] widths) {
    byte[] stream = bitStream(sequences, widths);
    long[] literalsLengthTable = table(0, widths[0], widths[3]);
    long[] matchLengthTable = table(MIN_MATCH, widths[1], widths[4]);
    long[] offsetTable = table(1, widths[2], widths[5]);
    boolean exact = widths.length <= 6 || widths[6] == 0;
    int written = 0;
    for (Sequence s : sequences) {
      written += s.literalsLength + s.matchLength;
    }
    final int sequencesOutput = written;
    Kernel model = (output, outputOffset, outputLimit, outputStart, literals, literalsOffset,
      literalsLimit) -> model(sequences, exact, output, outputOffset, outputLimit, outputStart,
        literals, literalsOffset, literalsLimit);
    Outcome expected = run(model, layout, seed, sequencesOutput);
    for (ZstdArraySequenceDecoder decoder : new ZstdArraySequenceDecoder[] {
      ZstdArraySequenceDecoder.INSTANCE, new ZstdArraySequenceDecoderReference() }) {
      Kernel kernel = (output, outputOffset, outputLimit, outputStart, literals, literalsOffset,
        literalsLimit) -> decoder.decode(stream, 0, stream.length, sequences.length,
          literalsLengthTable, widths[3], offsetTable, widths[5], matchLengthTable, widths[4],
          new int[] { 1, 4, 8 }, output, outputOffset, outputLimit, outputStart, literals,
          literalsOffset, literalsLimit);
      Outcome actual = run(kernel, layout, seed, sequencesOutput);
      assertEquals(expected, actual, decoder.getClass().getSimpleName() + " "
        + Arrays.toString(sequences) + ", " + layout + ", widths " + Arrays.toString(widths));
    }
    return expected;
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

  /**
   * The field widths of the fast-loop tests: literal and match lengths of 8 bits each and offsets
   * of 15, 31 extra bits in all, the most a sequence of the decoders' fast loops may carry, and the
   * largest state tables (9, 9 and 8 bits), so that a sequence consumes 57 bits, and 72 filler
   * bits, so that the last sequence is decoded more than eight bytes from the start of the stream.
   * The filler bits leave the stream not consumed exactly, so the decode fails after the sequences
   * with their output written.
   */
  private static final int[] FAST = { 8, 8, 15, 9, 9, 8, 72 };

  /**
   * As {@link #testSequenceAtEveryMargin}, with extra bits the fast sequence loop takes, after one
   * lead sequence or six and before a last sequence of three match bytes, which the general loop
   * decodes: with the filler bits of {@link #FAST} the sequence under test is decoded by the fast
   * loop, and the output of the sequences is compared before the decode fails, and without them,
   * near the start of the stream, by the general loop.
   */
  @Test
  public void testSequenceAtEveryMarginInFastLoop() {
    long seed = 1;
    Sequence lead = new Sequence(5, 6, 3);
    Sequence last = new Sequence(0, 3, 1);
    int[] nearStart = Arrays.copyOf(FAST, 6);
    for (int[] widths : new int[][] { FAST, nearStart }) {
      for (int leads : new int[] { 1, 6 }) {
        for (int literalsLength : LITERAL_LENGTHS) {
          for (int matchLength : MATCH_LENGTHS) {
            for (int offset : OFFSETS) {
              Sequence s = new Sequence(literalsLength, matchLength, offset);
              Sequence[] sequences = new Sequence[leads + 2];
              Arrays.fill(sequences, lead);
              sequences[leads] = s;
              sequences[leads + 1] = last;
              int leadOutput = leads * (lead.literalsLength + lead.matchLength);
              int history = Math.max(0, offset - literalsLength - leadOutput);
              for (int left : LITERALS_LEFT) {
                int literalsCount = leads * lead.literalsLength + literalsLength + left;
                int needed = literalsLength + matchLength + last.matchLength + Math.max(0, left);
                TreeSet<Integer> rooms = new TreeSet<>();
                // every room from one byte short to one past what the copies of eight bytes need
                for (int d = -1; d <= 9; d++) {
                  rooms.add(needed + d);
                }
                for (int d = -1; d <= 1; d++) {
                  rooms.add(48 + d);
                }
                for (int room : rooms) {
                  for (int h = history - 1; h <= history + 1; h++) {
                    if (h < 0 || room < 0) {
                      continue;
                    }
                    for (boolean atEnd : new boolean[] { false, true }) {
                      check(sequences, new Layout(h, leadOutput + room, literalsCount, atEnd),
                        seed++, widths);
                    }
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  /**
   * The offsets of sequences of literal length zero whose offset code is 1, with their extra bit:
   * offset value 2 selects repeat offset 3, and offset value 3 selects repeat offset 1 minus one.
   * Updates the repeat offsets as the decoders do. An offset that works out to zero, which the
   * decoders reject, is returned as zero, and the offsets after it are not resolved.
   */
  private static int[] resolveRepeats(int[] extraBits, int[] previous) {
    int[] offsets = new int[extraBits.length];
    for (int i = 0; i < extraBits.length; i++) {
      int value = 2 + extraBits[i];
      int offset = value == 3 ? previous[0] - 1 : previous[2];
      if (offset == 0) {
        break;
      }
      previous[2] = previous[1];
      previous[1] = previous[0];
      previous[0] = offset;
      offsets[i] = offset;
    }
    return offsets;
  }

  /**
   * Sequences of literal length zero whose offset code is 1 with an extra bit of 1, offset value 3,
   * which selects repeat offset 1 minus one, with repeat offset 1 equal to 1, so that it works out
   * to zero, which the decoders reject as corrupt input, or equal to 2, so that it works out to 1.
   * Each such sequence comes first, in a stream long enough that the fast loop decodes it, and
   * last, near the start of the stream, where the general loop decodes it; the sequences around it
   * use offset value 2, repeat offset 3. The output, or the exception and message, must be those of
   * the model, and the repeat offsets after the sequences must be those the model leaves, or
   * unchanged if the decoder fails.
   */
  @Test
  public void testRepeatOffsetMinusOneInFastLoop() {
    // literal length code zero, without extra bits; offset code 1 with its one extra bit; match
    // lengths of 8 extra bits; and the largest state tables, so that each sequence takes 35 bits
    // and the first of seven is decoded more than eight bytes from the start of the stream. The
    // repeat offsets rotate with a period of three sequences, so the seventh sees the first's.
    int[] widths = { 0, 8, 1, 9, 9, 8 };
    int count = 7;
    long seed = 1;
    for (int repeat1 : new int[] { 1, 2 }) {
      for (boolean first : new boolean[] { true, false }) {
        for (int matchLength : new int[] { 3, 4, 8, 9, 16, 17, 40 }) {
          int tested = first ? 0 : count - 1;
          int[] extraBits = new int[count];
          extraBits[tested] = 1;
          int[] previous = { repeat1, 4, 8 };
          int[] before = previous.clone();
          resolveRepeats(Arrays.copyOf(extraBits, tested), before);
          assertEquals(repeat1, before[0], "repeat offset 1 of the sequence under test");
          int[] expectedPrevious = previous.clone();
          int[] offsets = resolveRepeats(extraBits, expectedPrevious);
          if (offsets[tested] == 0) {
            // the decoders write the repeat offsets back only after the last sequence
            expectedPrevious = previous;
          }
          Sequence[] coded = new Sequence[count];
          Sequence[] resolved = new Sequence[count];
          int output = 0;
          for (int i = 0; i < count; i++) {
            int length = i == tested ? matchLength : MIN_MATCH + i;
            // the bit stream carries the offset field as its value minus one: the extra bit
            coded[i] = new Sequence(0, length, extraBits[i] + 1);
            resolved[i] = new Sequence(0, length, offsets[i]);
            output += length;
          }
          byte[] stream = bitStream(coded, widths);
          long[] literalsLengthTable = table(0, widths[0], widths[3]);
          long[] matchLengthTable = table(MIN_MATCH, widths[1], widths[4]);
          long[] offsetTable = table(1, widths[2], widths[5]);
          for (int room : new int[] { output, output + 7, output + 8, output + 48 }) {
            for (boolean atEnd : new boolean[] { false, true }) {
              Layout layout = new Layout(16, room, 0, atEnd);
              String what = "repeat offset 1 " + repeat1 + ", " + (first ? "first" : "last")
                + ", match length " + matchLength + ", " + layout;
              Kernel model = (out, outputOffset, outputLimit, outputStart, literals, literalsOffset,
                literalsLimit) -> model(resolved, true, out, outputOffset, outputLimit, outputStart,
                  literals, literalsOffset, literalsLimit);
              Outcome expected = run(model, layout, seed);
              for (ZstdArraySequenceDecoder decoder : new ZstdArraySequenceDecoder[] {
                ZstdArraySequenceDecoder.INSTANCE, new ZstdArraySequenceDecoderReference() }) {
                int[] repeats = previous.clone();
                Kernel kernel = (out, outputOffset, outputLimit, outputStart, literals,
                  literalsOffset, literalsLimit) -> decoder.decode(stream, 0, stream.length, count,
                    literalsLengthTable, widths[3], offsetTable, widths[5], matchLengthTable,
                    widths[4], repeats, out, outputOffset, outputLimit, outputStart, literals,
                    literalsOffset, literalsLimit);
                Outcome actual = run(kernel, layout, seed);
                String who = decoder.getClass().getSimpleName() + " " + what;
                assertEquals(expected, actual, who);
                assertArrayEquals(expectedPrevious, repeats, who + ": repeat offsets");
              }
              seed++;
            }
          }
        }
      }
    }
  }

  /**
   * Streams of 1 to 16 sequences whose extra bits come to one fewer than, as many as, and one more
   * than the fast loop takes (30, 31, 32 and around), with the largest state tables, so that the
   * loaded bytes pass the eight bytes from the start of the stream where the fast loop ends at
   * every alignment, and sequences that leave the fast loop for the general one at any point.
   */
  @Test
  public void testFastLoopEntryAndExit() {
    SplittableRandom random = new SplittableRandom(0x46617374L);
    int c = 0;
    for (int total = 28; total <= 34; total++) {
      int[] widths = { 8, 8, total - 16, 9, 9, 8 };
      for (int count = 1; count <= 16; count++) {
        for (int k = 0; k < 6; k++) {
          Sequence[] sequences = new Sequence[count];
          int literals = 0;
          int output = 0;
          for (int i = 0; i < count; i++) {
            int literalsLength = LITERAL_LENGTHS[random.nextInt(LITERAL_LENGTHS.length)];
            int matchLength = MATCH_LENGTHS[random.nextInt(MATCH_LENGTHS.length)];
            int offset = OFFSETS[random.nextInt(OFFSETS.length)];
            sequences[i] = new Sequence(literalsLength, matchLength, offset);
            literals += literalsLength;
            output += literalsLength + matchLength;
          }
          int left = random.nextInt(20);
          int history = 100 + random.nextInt(-1, 2);
          int space = output + left + random.nextInt(-2, 60);
          if (space < 0) {
            continue;
          }
          check(sequences, new Layout(history, space, literals + left, random.nextBoolean()), c++,
            widths);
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
   * {@link ZstdArraySequenceDecoderReference}, whatever it is. Half the streams hold exactly the
   * bits the sequences read, and half are random bytes.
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
      int count = random.nextInt(1, 24);
      byte[] stream = randomStream(random, 48, count, literalsLengthTable, 0, offsetTable, 0,
        matchLengthTable, 0);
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
   * A bit stream that the decoders consume exactly when they decode {@code count} sequences with
   * the given tables, or, if {@code exact} is false, random bytes up to {@code maxLength} long with
   * an end mark: random initial states, and for each sequence random extra bits of the widths that
   * the codes of its states give, and random state bits for each sequence but the last, in the
   * order the decoders read them.
   */
  private static byte[] randomStream(SplittableRandom random, int maxLength, int count,
    long[] literalsLengthTable, int literalsLengthLog, long[] offsetTable, int offsetLog,
    long[] matchLengthTable, int matchLengthLog) {
    if (random.nextBoolean()) {
      byte[] stream = new byte[random.nextInt(1, maxLength)];
      random.nextBytes(stream);
      stream[stream.length - 1] |= (byte) (1 << random.nextInt(8));
      return stream;
    }
    BigInteger bits = BigInteger.ONE; // the end mark
    int literalsLengthState = random.nextInt(1 << literalsLengthLog);
    int offsetState = random.nextInt(1 << offsetLog);
    int matchLengthState = random.nextInt(1 << matchLengthLog);
    bits = append(bits, literalsLengthLog, literalsLengthState);
    bits = append(bits, offsetLog, offsetState);
    bits = append(bits, matchLengthLog, matchLengthState);
    for (int i = 0; i < count; i++) {
      long literalsLength = literalsLengthTable[literalsLengthState];
      long offset = offsetTable[offsetState];
      long matchLength = matchLengthTable[matchLengthState];
      bits = appendRandom(bits, random, (int) (offset >>> 32) & 0xFF);
      bits = appendRandom(bits, random, (int) (matchLength >>> 32) & 0xFF);
      bits = appendRandom(bits, random, (int) (literalsLength >>> 32) & 0xFF);
      if (i < count - 1) {
        literalsLengthState = nextState(random, literalsLength);
        bits = append(bits, (int) (literalsLength >>> 40) & 0xFF,
          literalsLengthState - (int) (literalsLength >>> 48));
        matchLengthState = nextState(random, matchLength);
        bits = append(bits, (int) (matchLength >>> 40) & 0xFF,
          matchLengthState - (int) (matchLength >>> 48));
        offsetState = nextState(random, offset);
        bits = append(bits, (int) (offset >>> 40) & 0xFF, offsetState - (int) (offset >>> 48));
      }
    }
    return littleEndian(bits);
  }

  private static BigInteger append(BigInteger bits, int width, int value) {
    return bits.shiftLeft(width).or(BigInteger.valueOf(value));
  }

  private static BigInteger appendRandom(BigInteger bits, SplittableRandom random, int width) {
    return append(bits, width, (int) (random.nextLong() >>> (64 - width) & ((1L << width) - 1)));
  }

  /** A random next state of a table entry: its state base plus random state bits. */
  private static int nextState(SplittableRandom random, long entry) {
    int stateBits = (int) (entry >>> 40) & 0xFF;
    return (int) (entry >>> 48) + random.nextInt(1 << stateBits);
  }

  /**
   * Streams of 1 to 12 sequences that end with the extra bits of the last sequence, which decode,
   * and the same streams with 1 to 80 bits more, which the decoders reject after writing the output
   * of the sequences, whichever loop decodes the last sequence; and streams declared to hold one
   * sequence more than they do, which the decoders reject as
   * {@link ZstdArraySequenceDecoderReference} does.
   */
  @Test
  public void testStreamNotConsumedExactly() {
    SplittableRandom random = new SplittableRandom(0x4578616374L);
    long seed = 1;
    for (int[] base : new int[][] { WIDE, Arrays.copyOf(FAST, 6) }) {
      for (int count = 1; count <= 12; count++) {
        Sequence[] sequences = new Sequence[count];
        int literals = 0;
        int output = 0;
        for (int i = 0; i < count; i++) {
          int literalsLength = LITERAL_LENGTHS[random.nextInt(LITERAL_LENGTHS.length)];
          int matchLength = MATCH_LENGTHS[random.nextInt(MATCH_LENGTHS.length)];
          int offset = OFFSETS[random.nextInt(OFFSETS.length)];
          sequences[i] = new Sequence(literalsLength, matchLength, offset);
          literals += literalsLength;
          output += literalsLength + matchLength;
        }
        Layout layout = new Layout(100, output + 64, literals + 8, random.nextBoolean());
        for (int filler = 0; filler <= 80; filler++) {
          int[] widths = Arrays.copyOf(base, 7);
          widths[6] = filler;
          Outcome outcome = check(sequences, layout, seed++, widths);
          if (filler == 0) {
            assertEquals(null, outcome.error, Arrays.toString(sequences));
          } else {
            assertTrue(
              outcome.error != null
                && outcome.error.contains("Sequence bit stream is not fully consumed"),
              filler + " filler bits, " + Arrays.toString(sequences) + ": " + outcome);
          }
        }
        byte[] stream = bitStream(sequences, base);
        long[] literalsLengthTable = table(0, base[0], base[3]);
        long[] matchLengthTable = table(MIN_MATCH, base[1], base[4]);
        long[] offsetTable = table(1, base[2], base[5]);
        Outcome expected = null;
        for (ZstdArraySequenceDecoder decoder : new ZstdArraySequenceDecoder[] {
          new ZstdArraySequenceDecoderReference(), ZstdArraySequenceDecoder.INSTANCE }) {
          final int declared = count + 1;
          Kernel kernel = (out, outputOffset, outputLimit, outputStart, lits, literalsOffset,
            literalsLimit) -> decoder.decode(stream, 0, stream.length, declared,
              literalsLengthTable, base[3], offsetTable, base[5], matchLengthTable, base[4],
              new int[] { 1, 4, 8 }, out, outputOffset, outputLimit, outputStart, lits,
              literalsOffset, literalsLimit);
          Outcome actual = run(kernel, layout, seed, output);
          if (expected == null) {
            expected = actual;
            assertTrue(actual.error != null, "one sequence more than the stream holds: " + actual);
          } else {
            assertEquals(expected, actual, "one sequence more, " + Arrays.toString(sequences));
          }
        }
        seed++;
      }
    }
  }

  /**
   * A random decoding table of 2^log states, each with its own extra bits, as chosen by
   * {@code extra}, and its own next state bits and base within the table. Half the states read all
   * {@code log} bits for the next state, the most a state can. Offset codes have the base values of
   * their extra bits, or zero or one for repeat codes; literal lengths have base values of zero
   * (the code that changes what a repeat code means) or up to 40, match lengths of 3 to 40.
   */
  private static long[] randomTable(SplittableRandom random, int log, int[] extra, char kind) {
    long[] table = new long[1 << log];
    for (int i = 0; i < table.length; i++) {
      int extraBits = extra[i];
      int base;
      if (kind == 'o') {
        base = extraBits <= 1 ? random.nextInt(2) : (1 << extraBits) - 3;
      } else if (kind == 'l') {
        base = random.nextInt(4) == 0 ? 0 : random.nextInt(1, 41);
      } else {
        base = random.nextInt(MIN_MATCH, 41);
      }
      int stateBits = random.nextBoolean() ? log : random.nextInt(log + 1);
      int stateBase = random.nextInt((1 << log) - (1 << stateBits) + 1);
      table[i] = (base & 0xFFFF_FFFFL) | ((long) extraBits << 32) | ((long) stateBits << 40)
        | ((long) stateBase << 48);
    }
    return table;
  }

  /**
   * Random bit streams decoded with random tables of as many states as the decoders allow (9, 9 and
   * 8 bits), whose extra bits come to around what the fast sequence loop takes, at most 33 in all:
   * sequences enter and leave the fast loop at every point, and the loop runs up to its margins of
   * 64 bits consumed and eight bytes from the start of the stream. The result must be the same as
   * that of {@link ZstdArraySequenceDecoderReference}, whatever it is. Half the streams hold
   * exactly the bits the sequences read, and half are random bytes.
   */
  @Test
  public void testFastLoopAgainstReference() {
    SplittableRandom random = new SplittableRandom(0x466173744c6f6f70L);
    for (int c = 0; c < 20000; c++) {
      int[] literalsLengthExtra = new int[1 << 9];
      int[] matchLengthExtra = new int[1 << 9];
      int[] offsetExtra = new int[1 << 9];
      for (int i = 0; i < offsetExtra.length; i++) {
        int total = random.nextInt(26, 34);
        literalsLengthExtra[i] = random.nextInt(12);
        matchLengthExtra[i] = random.nextInt(11);
        offsetExtra[i] =
          Math.max(0, Math.min(12, total - literalsLengthExtra[i] - matchLengthExtra[i]));
      }
      long[] literalsLengthTable = randomTable(random, 9, literalsLengthExtra, 'l');
      long[] matchLengthTable = randomTable(random, 9, matchLengthExtra, 'm');
      long[] offsetTable = randomTable(random, 8, offsetExtra, 'o');
      int count = random.nextInt(1, 40);
      byte[] stream = randomStream(random, 200, count, literalsLengthTable, 9, offsetTable, 8,
        matchLengthTable, 9);
      int[] previous = { random.nextInt(1, 300), random.nextInt(1, 300), random.nextInt(1, 300) };
      Layout layout = new Layout(8300, random.nextInt(0, 40 * 4200), random.nextInt(0, 40 * 2200),
        random.nextBoolean());
      Outcome expected = null;
      int[] expectedPrevious = null;
      for (ZstdArraySequenceDecoder decoder : new ZstdArraySequenceDecoder[] {
        new ZstdArraySequenceDecoderReference(), ZstdArraySequenceDecoder.INSTANCE }) {
        int[] offsets = previous.clone();
        Kernel kernel = (output, outputOffset, outputLimit, outputStart, literals, literalsOffset,
          literalsLimit) -> decoder.decode(stream, 0, stream.length, count, literalsLengthTable, 9,
            offsetTable, 8, matchLengthTable, 9, offsets, output, outputOffset, outputLimit,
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
   * past what was loaded. The decoder fails, as {@link ZstdArraySequenceDecoderReference} does: the
   * stream has run out for the sequences that follow, or, if none follows, the extra bits did not
   * end the stream exactly. The offset needs 64 MiB of history.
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
      String message = count == 1
        ? "Sequence bit stream is not fully consumed"
        : "Not all sequences were consumed";
      assertTrue(expected.error != null && expected.error.contains(message),
        count + " sequences: " + expected);
    }
  }
}
