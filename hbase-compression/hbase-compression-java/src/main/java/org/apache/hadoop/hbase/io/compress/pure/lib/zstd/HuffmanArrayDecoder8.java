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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MIN_LITERALS_FOR_4_STREAMS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_INT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_LONG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.verify;

import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Huffman decoding of Zstandard literals, specialized for byte arrays.
 * <p>
 * It decodes exactly as {@link Huffman#decodeSingleStream} and {@link Huffman#decode4Streams} do,
 * which serve every kind of memory, and accepts and rejects the same inputs. Memory is addressed
 * with int indexes into the arrays, so the JIT compiles plain array accesses with no dispatch on
 * the kind of memory, and four decoded symbols are written with one four byte store.
 * <p>
 * Each bit stream is read backwards from its end, eight bytes at a time, as {@link BitInputStream}
 * describes. Its state is three local variables: the index of the eight bytes last loaded, the bits
 * loaded, and the number of those bits consumed. Reloading the stream is written out where it is
 * needed so that the state stays in registers; {@link #reloadNearStart} handles the last bytes.
 * <p>
 * This is the tier 8 implementation of {@link HuffmanArrayDecoder}.
 */
@InterfaceAudience.Private
final class HuffmanArrayDecoder8 implements HuffmanArrayDecoder {

  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  /** The index shift of the fast loop of {@link #decode4Streams}, for tables of that log. */
  private static final int FAST_SHIFT = 64 - Huffman.FAST_TABLE_LOG;

  /**
   * The most bits of a stream consumed at the end of a round of the fast loop of
   * {@link #decode4Streams}. A stream enters its first round with at most 8 bits consumed, 8 when
   * its last byte holds only the end mark, and later rounds with at most 7, left over from the
   * reload; a round decodes four symbols of at most {@link Huffman#FAST_TABLE_LOG} bits. So a round
   * ends with at most 8 + 4 * 11 = 52 bits consumed, which must be below {@link #FAST_SHIFT}: every
   * index of the round then reads bits of the stream only, above the marker bit, and the marker
   * stays in the word.
   */
  private static final int FAST_ROUND_BITS = 8 + 4 * Huffman.FAST_TABLE_LOG;

  /**
   * How far a stream's loaded bytes move back, at most, in the reload at the end of a round of the
   * fast loop: {@link #FAST_ROUND_BITS} / 8 = 6 bytes, which leaves at most 7 bits consumed.
   */
  private static final int FAST_ROUND_BYTES = FAST_ROUND_BITS / 8;

  static {
    // the fast loop relies on this; see FAST_ROUND_BITS
    if (FAST_ROUND_BITS >= FAST_SHIFT) {
      throw new AssertionError("FAST_ROUND_BITS");
    }
  }

  /** Decodes {@code input[inputOffset, inputLimit)}, one stream, into the whole output range. */
  @Override
  public void decodeSingleStream(short[] table, int tableLog, byte[] input, int inputOffset,
    int inputLimit, byte[] output, int outputOffset, int outputLimit) {
    decodeSingleStream0(table, tableLog, input, inputOffset, inputLimit, output, outputOffset,
      outputLimit);
  }

  /** The body of {@link #decodeSingleStream}; see {@link Tier} for why it is static. */
  private static void decodeSingleStream0(short[] table, int tableLog, byte[] input,
    int inputOffset, int inputLimit, byte[] output, int outputOffset, int outputLimit) {
    final int start = inputOffset;
    verify(inputLimit - start >= 1, start, "Bitstream is empty");
    int lastByte = input[inputLimit - 1] & 0xFF;
    verify(lastByte != 0, inputLimit, "Bitstream end mark not present");
    int consumed = SIZE_OF_LONG - Util.highestBit(lastByte);
    int current;
    long bits;
    int inputSize = inputLimit - start;
    if (inputSize >= SIZE_OF_LONG) {
      current = inputLimit - SIZE_OF_LONG;
      bits = MEM.getLong(input, current);
    } else {
      current = start;
      bits = readTail(input, start, inputSize);
      consumed += (SIZE_OF_LONG - inputSize) * 8;
    }

    final int shift = 64 - tableLog;
    int op = outputOffset;
    final int fastOutputLimit = outputLimit - SIZE_OF_INT;
    while (op < fastOutputLimit) {
      // reload
      if (consumed > 64 || current == start) {
        break;
      }
      if (current - start >= SIZE_OF_LONG) {
        current -= consumed >>> 3;
        bits = MEM.getLong(input, current);
        consumed &= 0b111;
      } else {
        long state = reloadNearStart(start, current, consumed);
        current = (int) (state >>> 32);
        consumed = ((int) state) >>> 1;
        bits = MEM.getLong(input, current);
        if ((state & 1) != 0) {
          break;
        }
      }

      int entry = table[(int) ((bits << consumed) >>> shift)];
      int value = (entry >>> 8) & 0xFF;
      consumed += entry & 0xFF;
      entry = table[(int) ((bits << consumed) >>> shift)];
      value |= entry & 0xFF00;
      consumed += entry & 0xFF;
      entry = table[(int) ((bits << consumed) >>> shift)];
      value |= (entry & 0xFF00) << 8;
      consumed += entry & 0xFF;
      entry = table[(int) ((bits << consumed) >>> shift)];
      value |= (entry & 0xFF00) << 16;
      consumed += entry & 0xFF;
      MEM.putInt(output, op, value);
      op += SIZE_OF_INT;
    }

    decodeTail(table, shift, input, start, current, consumed, bits, output, op, outputLimit);
  }

  /**
   * Decodes {@code input[inputOffset, inputLimit)}, a jump table and four streams, into the whole
   * output range, each stream into its quarter.
   */
  @Override
  public void decode4Streams(short[] table, int tableLog, byte[] input, int inputOffset,
    int inputLimit, byte[] output, int outputOffset, int outputLimit) {
    decode4Streams0(table, tableLog, input, inputOffset, inputLimit, output, outputOffset,
      outputLimit);
  }

  /** The body of {@link #decode4Streams}; see {@link Tier} for why it is static. */
  @SuppressWarnings("checkstyle:MethodLength")
  private static void decode4Streams0(short[] table, int tableLog, byte[] input, int inputOffset,
    int inputLimit, byte[] output, int outputOffset, int outputLimit) {
    // jump table + 1 byte per stream
    verify(inputLimit - inputOffset >= 10, inputOffset, "Input is corrupted");
    // four streams hold at least MIN_LITERALS_FOR_4_STREAMS literals, as the literals header is
    // checked for; the layout of the streams relies on it: the outputs of the first three streams
    // are (size + 3) / 4 bytes each, and for every size of at least 6 the three fit the output, so
    // the output of the fourth stream starts within it
    int outputSize = outputLimit - outputOffset;
    verify(outputSize >= MIN_LITERALS_FOR_4_STREAMS, inputOffset,
      "Not enough literals for four streams");

    int size1 = MEM.getShort(input, inputOffset) & 0xFFFF;
    int size2 = MEM.getShort(input, inputOffset + 2) & 0xFFFF;
    int size3 = MEM.getShort(input, inputOffset + 4) & 0xFFFF;
    // the sum cannot overflow: each size is at most 65535
    verify(size2 > 0 && size3 > 0 && 6 + size1 + size2 + size3 < inputLimit - inputOffset,
      inputOffset, "Input is corrupted");
    final int start1 = inputOffset + 6;
    final int start2 = start1 + size1;
    final int start3 = start2 + size2;
    final int start4 = start3 + size3;

    // initialize the four streams, each ending where the next starts
    verify(start2 - start1 >= 1, start1, "Bitstream is empty");
    int lastByte = input[start2 - 1] & 0xFF;
    verify(lastByte != 0, start2, "Bitstream end mark not present");
    int consumed1 = SIZE_OF_LONG - Util.highestBit(lastByte);
    int current1;
    long bits1;
    if (start2 - start1 >= SIZE_OF_LONG) {
      current1 = start2 - SIZE_OF_LONG;
      bits1 = MEM.getLong(input, current1);
    } else {
      current1 = start1;
      bits1 = readTail(input, start1, start2 - start1);
      consumed1 += (SIZE_OF_LONG - (start2 - start1)) * 8;
    }

    lastByte = input[start3 - 1] & 0xFF;
    verify(lastByte != 0, start3, "Bitstream end mark not present");
    int consumed2 = SIZE_OF_LONG - Util.highestBit(lastByte);
    int current2;
    long bits2;
    if (start3 - start2 >= SIZE_OF_LONG) {
      current2 = start3 - SIZE_OF_LONG;
      bits2 = MEM.getLong(input, current2);
    } else {
      current2 = start2;
      bits2 = readTail(input, start2, start3 - start2);
      consumed2 += (SIZE_OF_LONG - (start3 - start2)) * 8;
    }

    lastByte = input[start4 - 1] & 0xFF;
    verify(lastByte != 0, start4, "Bitstream end mark not present");
    int consumed3 = SIZE_OF_LONG - Util.highestBit(lastByte);
    int current3;
    long bits3;
    if (start4 - start3 >= SIZE_OF_LONG) {
      current3 = start4 - SIZE_OF_LONG;
      bits3 = MEM.getLong(input, current3);
    } else {
      current3 = start3;
      bits3 = readTail(input, start3, start4 - start3);
      consumed3 += (SIZE_OF_LONG - (start4 - start3)) * 8;
    }

    lastByte = input[inputLimit - 1] & 0xFF;
    verify(lastByte != 0, inputLimit, "Bitstream end mark not present");
    int consumed4 = SIZE_OF_LONG - Util.highestBit(lastByte);
    int current4;
    long bits4;
    if (inputLimit - start4 >= SIZE_OF_LONG) {
      current4 = inputLimit - SIZE_OF_LONG;
      bits4 = MEM.getLong(input, current4);
    } else {
      current4 = start4;
      bits4 = readTail(input, start4, inputLimit - start4);
      consumed4 += (SIZE_OF_LONG - (inputLimit - start4)) * 8;
    }

    final int segmentSize = (outputLimit - outputOffset + 3) / 4;
    final int outputStart2 = outputOffset + segmentSize;
    final int outputStart3 = outputStart2 + segmentSize;
    final int outputStart4 = outputStart3 + segmentSize;

    int output1 = outputOffset;
    int output2 = outputStart2;
    int output3 = outputStart3;
    int output4 = outputStart4;

    final int shift = 64 - tableLog;
    final int fastOutputLimit = outputLimit - 7;
    // The fast loop, for tables of log FAST_TABLE_LOG: the index shift is a constant, and each
    // stream keeps its loaded bits shifted left by the number of bits consumed, the next bit to
    // decode at the top, with bit 0 of the loaded bits set as a marker, so that the number of bits
    // consumed is the number of trailing zeros and consuming a code takes one shift.
    // It runs only if every stream has at least eight bytes: the loaded bytes of each are then a
    // full eight bytes of the stream with at most 8 bits consumed, 8 when the stream's last byte
    // holds only the end mark. A round decodes four symbols from each stream, at most
    // 4 * FAST_TABLE_LOG = 44 bits, so the first round ends with at most 8 + 44 = 52 bits consumed,
    // FAST_ROUND_BITS, and later rounds, which start with at most 7, with at most 51: the marker,
    // which moves up by the bits consumed, stays below the top 11 bits that an index reads, and
    // the reload at the end of the round moves the loaded bytes back by at most 52 / 8 = 6 =
    // FAST_ROUND_BYTES bytes, leaving at most 7 bits consumed.
    // Margins, from the caller's limits: a reload stays at or after the start of its stream if the
    // loaded bytes are at least FAST_ROUND_BYTES after it, so with them current - start bytes
    // after it, (current - start) / FAST_ROUND_BYTES rounds can run; the stores of a round end at
    // output4 + 4 for the fourth stream (and before the start of the next segment for the
    // others, whose outputs are behind by whole segments of at least the fourth's size), so
    // (outputLimit - output4) / 4 rounds can run. The number of rounds is computed from both
    // before each batch, so the rounds need no tests. At the end the streams are converted to the
    // state the loop below starts from, as after a reload.
    if (
      tableLog == Huffman.FAST_TABLE_LOG && start2 - start1 >= SIZE_OF_LONG
        && start3 - start2 >= SIZE_OF_LONG && start4 - start3 >= SIZE_OF_LONG
        && inputLimit - start4 >= SIZE_OF_LONG
    ) {
      // the tables Huffman builds have 2^MAX_TABLE_LOG entries, so masking an index of
      // FAST_TABLE_LOG bits with it changes nothing, and lets the compiler drop the range checks
      final int tableMask = table.length - 1;
      long marked1 = (bits1 | 1) << consumed1;
      long marked2 = (bits2 | 1) << consumed2;
      long marked3 = (bits3 | 1) << consumed3;
      long marked4 = (bits4 | 1) << consumed4;
      while (true) {
        int rounds = (outputLimit - output4) / SIZE_OF_INT;
        rounds = Math.min(rounds, (current1 - start1) / FAST_ROUND_BYTES);
        rounds = Math.min(rounds, (current2 - start2) / FAST_ROUND_BYTES);
        rounds = Math.min(rounds, (current3 - start3) / FAST_ROUND_BYTES);
        rounds = Math.min(rounds, (current4 - start4) / FAST_ROUND_BYTES);
        if (rounds <= 0) {
          break;
        }
        for (int round = 0; round < rounds; round++) {
          int entry1 = table[(int) (marked1 >>> FAST_SHIFT) & tableMask];
          int entry2 = table[(int) (marked2 >>> FAST_SHIFT) & tableMask];
          int entry3 = table[(int) (marked3 >>> FAST_SHIFT) & tableMask];
          int entry4 = table[(int) (marked4 >>> FAST_SHIFT) & tableMask];
          marked1 <<= entry1;
          marked2 <<= entry2;
          marked3 <<= entry3;
          marked4 <<= entry4;
          int value1 = (entry1 >>> 8) & 0xFF;
          int value2 = (entry2 >>> 8) & 0xFF;
          int value3 = (entry3 >>> 8) & 0xFF;
          int value4 = (entry4 >>> 8) & 0xFF;

          entry1 = table[(int) (marked1 >>> FAST_SHIFT) & tableMask];
          entry2 = table[(int) (marked2 >>> FAST_SHIFT) & tableMask];
          entry3 = table[(int) (marked3 >>> FAST_SHIFT) & tableMask];
          entry4 = table[(int) (marked4 >>> FAST_SHIFT) & tableMask];
          marked1 <<= entry1;
          marked2 <<= entry2;
          marked3 <<= entry3;
          marked4 <<= entry4;
          value1 |= entry1 & 0xFF00;
          value2 |= entry2 & 0xFF00;
          value3 |= entry3 & 0xFF00;
          value4 |= entry4 & 0xFF00;

          entry1 = table[(int) (marked1 >>> FAST_SHIFT) & tableMask];
          entry2 = table[(int) (marked2 >>> FAST_SHIFT) & tableMask];
          entry3 = table[(int) (marked3 >>> FAST_SHIFT) & tableMask];
          entry4 = table[(int) (marked4 >>> FAST_SHIFT) & tableMask];
          marked1 <<= entry1;
          marked2 <<= entry2;
          marked3 <<= entry3;
          marked4 <<= entry4;
          value1 |= (entry1 & 0xFF00) << 8;
          value2 |= (entry2 & 0xFF00) << 8;
          value3 |= (entry3 & 0xFF00) << 8;
          value4 |= (entry4 & 0xFF00) << 8;

          entry1 = table[(int) (marked1 >>> FAST_SHIFT) & tableMask];
          entry2 = table[(int) (marked2 >>> FAST_SHIFT) & tableMask];
          entry3 = table[(int) (marked3 >>> FAST_SHIFT) & tableMask];
          entry4 = table[(int) (marked4 >>> FAST_SHIFT) & tableMask];
          marked1 <<= entry1;
          marked2 <<= entry2;
          marked3 <<= entry3;
          marked4 <<= entry4;
          value1 |= (entry1 & 0xFF00) << 16;
          value2 |= (entry2 & 0xFF00) << 16;
          value3 |= (entry3 & 0xFF00) << 16;
          value4 |= (entry4 & 0xFF00) << 16;

          MEM.putInt(output, output1 + (round << 2), value1);
          MEM.putInt(output, output2 + (round << 2), value2);
          MEM.putInt(output, output3 + (round << 2), value3);
          MEM.putInt(output, output4 + (round << 2), value4);

          // reload, as the loop below does
          int consumed = Long.numberOfTrailingZeros(marked1);
          current1 -= consumed >>> 3;
          marked1 = (MEM.getLong(input, current1) | 1) << (consumed & 0b111);
          consumed = Long.numberOfTrailingZeros(marked2);
          current2 -= consumed >>> 3;
          marked2 = (MEM.getLong(input, current2) | 1) << (consumed & 0b111);
          consumed = Long.numberOfTrailingZeros(marked3);
          current3 -= consumed >>> 3;
          marked3 = (MEM.getLong(input, current3) | 1) << (consumed & 0b111);
          consumed = Long.numberOfTrailingZeros(marked4);
          current4 -= consumed >>> 3;
          marked4 = (MEM.getLong(input, current4) | 1) << (consumed & 0b111);
        }
        output1 += rounds << 2;
        output2 += rounds << 2;
        output3 += rounds << 2;
        output4 += rounds << 2;
      }
      // back to the representation of the loop below, just after a reload
      consumed1 = Long.numberOfTrailingZeros(marked1);
      bits1 = MEM.getLong(input, current1);
      consumed2 = Long.numberOfTrailingZeros(marked2);
      bits2 = MEM.getLong(input, current2);
      consumed3 = Long.numberOfTrailingZeros(marked3);
      bits3 = MEM.getLong(input, current3);
      consumed4 = Long.numberOfTrailingZeros(marked4);
      bits4 = MEM.getLong(input, current4);
    }

    while (output4 < fastOutputLimit) {
      // four symbols from each stream, interleaved
      int entry1 = table[(int) ((bits1 << consumed1) >>> shift)];
      int entry2 = table[(int) ((bits2 << consumed2) >>> shift)];
      int entry3 = table[(int) ((bits3 << consumed3) >>> shift)];
      int entry4 = table[(int) ((bits4 << consumed4) >>> shift)];
      int value1 = (entry1 >>> 8) & 0xFF;
      int value2 = (entry2 >>> 8) & 0xFF;
      int value3 = (entry3 >>> 8) & 0xFF;
      int value4 = (entry4 >>> 8) & 0xFF;
      consumed1 += entry1 & 0xFF;
      consumed2 += entry2 & 0xFF;
      consumed3 += entry3 & 0xFF;
      consumed4 += entry4 & 0xFF;

      entry1 = table[(int) ((bits1 << consumed1) >>> shift)];
      entry2 = table[(int) ((bits2 << consumed2) >>> shift)];
      entry3 = table[(int) ((bits3 << consumed3) >>> shift)];
      entry4 = table[(int) ((bits4 << consumed4) >>> shift)];
      value1 |= entry1 & 0xFF00;
      value2 |= entry2 & 0xFF00;
      value3 |= entry3 & 0xFF00;
      value4 |= entry4 & 0xFF00;
      consumed1 += entry1 & 0xFF;
      consumed2 += entry2 & 0xFF;
      consumed3 += entry3 & 0xFF;
      consumed4 += entry4 & 0xFF;

      entry1 = table[(int) ((bits1 << consumed1) >>> shift)];
      entry2 = table[(int) ((bits2 << consumed2) >>> shift)];
      entry3 = table[(int) ((bits3 << consumed3) >>> shift)];
      entry4 = table[(int) ((bits4 << consumed4) >>> shift)];
      value1 |= (entry1 & 0xFF00) << 8;
      value2 |= (entry2 & 0xFF00) << 8;
      value3 |= (entry3 & 0xFF00) << 8;
      value4 |= (entry4 & 0xFF00) << 8;
      consumed1 += entry1 & 0xFF;
      consumed2 += entry2 & 0xFF;
      consumed3 += entry3 & 0xFF;
      consumed4 += entry4 & 0xFF;

      entry1 = table[(int) ((bits1 << consumed1) >>> shift)];
      entry2 = table[(int) ((bits2 << consumed2) >>> shift)];
      entry3 = table[(int) ((bits3 << consumed3) >>> shift)];
      entry4 = table[(int) ((bits4 << consumed4) >>> shift)];
      value1 |= (entry1 & 0xFF00) << 16;
      value2 |= (entry2 & 0xFF00) << 16;
      value3 |= (entry3 & 0xFF00) << 16;
      value4 |= (entry4 & 0xFF00) << 16;
      consumed1 += entry1 & 0xFF;
      consumed2 += entry2 & 0xFF;
      consumed3 += entry3 & 0xFF;
      consumed4 += entry4 & 0xFF;

      MEM.putInt(output, output1, value1);
      MEM.putInt(output, output2, value2);
      MEM.putInt(output, output3, value3);
      MEM.putInt(output, output4, value4);
      output1 += SIZE_OF_INT;
      output2 += SIZE_OF_INT;
      output3 += SIZE_OF_INT;
      output4 += SIZE_OF_INT;

      // reload the streams in order, stopping at the first that is near its start
      if (consumed1 > 64 || current1 == start1) {
        break;
      }
      if (current1 - start1 >= SIZE_OF_LONG) {
        current1 -= consumed1 >>> 3;
        bits1 = MEM.getLong(input, current1);
        consumed1 &= 0b111;
      } else {
        long state = reloadNearStart(start1, current1, consumed1);
        current1 = (int) (state >>> 32);
        consumed1 = ((int) state) >>> 1;
        bits1 = MEM.getLong(input, current1);
        if ((state & 1) != 0) {
          break;
        }
      }

      if (consumed2 > 64 || current2 == start2) {
        break;
      }
      if (current2 - start2 >= SIZE_OF_LONG) {
        current2 -= consumed2 >>> 3;
        bits2 = MEM.getLong(input, current2);
        consumed2 &= 0b111;
      } else {
        long state = reloadNearStart(start2, current2, consumed2);
        current2 = (int) (state >>> 32);
        consumed2 = ((int) state) >>> 1;
        bits2 = MEM.getLong(input, current2);
        if ((state & 1) != 0) {
          break;
        }
      }

      if (consumed3 > 64 || current3 == start3) {
        break;
      }
      if (current3 - start3 >= SIZE_OF_LONG) {
        current3 -= consumed3 >>> 3;
        bits3 = MEM.getLong(input, current3);
        consumed3 &= 0b111;
      } else {
        long state = reloadNearStart(start3, current3, consumed3);
        current3 = (int) (state >>> 32);
        consumed3 = ((int) state) >>> 1;
        bits3 = MEM.getLong(input, current3);
        if ((state & 1) != 0) {
          break;
        }
      }

      if (consumed4 > 64 || current4 == start4) {
        break;
      }
      if (current4 - start4 >= SIZE_OF_LONG) {
        current4 -= consumed4 >>> 3;
        bits4 = MEM.getLong(input, current4);
        consumed4 &= 0b111;
      } else {
        long state = reloadNearStart(start4, current4, consumed4);
        current4 = (int) (state >>> 32);
        consumed4 = ((int) state) >>> 1;
        bits4 = MEM.getLong(input, current4);
        if ((state & 1) != 0) {
          break;
        }
      }
    }

    verify(output1 <= outputStart2 && output2 <= outputStart3 && output3 <= outputStart4,
      inputOffset, "Input is corrupted");

    // finish the streams one by one
    decodeTail(table, shift, input, start1, current1, consumed1, bits1, output, output1,
      outputStart2);
    decodeTail(table, shift, input, start2, current2, consumed2, bits2, output, output2,
      outputStart3);
    decodeTail(table, shift, input, start3, current3, consumed3, bits3, output, output3,
      outputStart4);
    decodeTail(table, shift, input, start4, current4, consumed4, bits4, output, output4,
      outputLimit);
  }

  private static void decodeTail(short[] table, int shift, byte[] input, int start, int current,
    int consumed, long bits, byte[] output, int op, int outputLimit) {
    // closer to the end
    while (op < outputLimit) {
      if (consumed > 64 || current == start) {
        break;
      }
      if (current - start >= SIZE_OF_LONG) {
        current -= consumed >>> 3;
        bits = MEM.getLong(input, current);
        consumed &= 0b111;
      } else {
        long state = reloadNearStart(start, current, consumed);
        current = (int) (state >>> 32);
        consumed = ((int) state) >>> 1;
        bits = MEM.getLong(input, current);
        if ((state & 1) != 0) {
          break;
        }
      }
      int entry = table[(int) ((bits << consumed) >>> shift)];
      output[op++] = (byte) (entry >>> 8);
      consumed += entry & 0xFF;
    }

    // no more data in the bit stream, so no need to reload
    while (op < outputLimit) {
      int entry = table[(int) ((bits << consumed) >>> shift)];
      output[op++] = (byte) (entry >>> 8);
      consumed += entry & 0xFF;
    }

    verify(current == start && consumed == Long.SIZE, start, "Bit stream is not fully consumed");
  }

  /**
   * Reloads a stream whose eight loaded bytes start fewer than eight bytes after the start of the
   * stream, as {@link BitInputStream.Loader#load} does. Returns the new index of the loaded bytes
   * in the high 32 bits, the new number of bits consumed shifted left by one, and in the lowest bit
   * whether the stream has reached its start. The caller loads the eight bytes at the new index.
   */
  static long reloadNearStart(int start, int current, int consumed) {
    int bytes = consumed >>> 3;
    boolean atStart;
    if (current - bytes < start) {
      bytes = current - start;
      current = start;
      atStart = true;
    } else {
      current -= bytes;
      atStart = false;
    }
    consumed -= bytes * SIZE_OF_LONG;
    return ((long) current << 32) | ((long) consumed << 1) | (atStart ? 1 : 0);
  }

  /** Reads the first {@code inputSize} bytes, fewer than eight, as a little-endian value. */
  static long readTail(byte[] input, int offset, int inputSize) {
    long bits = input[offset] & 0xFF;
    switch (inputSize) {
      case 7:
        bits |= (input[offset + 6] & 0xFFL) << 48;
      case 6:
        bits |= (input[offset + 5] & 0xFFL) << 40;
      case 5:
        bits |= (input[offset + 4] & 0xFFL) << 32;
      case 4:
        bits |= (input[offset + 3] & 0xFFL) << 24;
      case 3:
        bits |= (input[offset + 2] & 0xFFL) << 16;
      case 2:
        bits |= (input[offset + 1] & 0xFFL) << 8;
      default:
        // nothing more to read
    }
    return bits;
  }
}
