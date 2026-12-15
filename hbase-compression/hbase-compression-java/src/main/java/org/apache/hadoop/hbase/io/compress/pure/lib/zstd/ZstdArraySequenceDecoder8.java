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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.LITERAL_LENGTH_TABLE_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MATCH_LENGTH_TABLE_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.OFFSET_TABLE_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_LONG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.verify;

import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Decoding and execution of the sequences of a Zstandard compressed block, specialized for byte
 * arrays.
 * <p>
 * It decodes exactly as the sequence loop of {@link ZstdFrameDecompressor} does, which serves every
 * kind of memory, and accepts and rejects the same inputs. Memory is addressed with int indexes
 * into the arrays, so the JIT compiles plain array accesses with no dispatch on the kind of memory.
 * The bit stream state is kept in local variables, as in {@link HuffmanArrayDecoder}.
 * <p>
 * Every length and offset is checked against the remaining output, the remaining literals and the
 * data decoded so far before anything is copied. Literals and matches that end at least eight bytes
 * before {@code outputLimit} are copied eight bytes at a time and may write up to seven bytes past
 * their own end, but never past {@code outputLimit}; the literals may be read up to seven bytes
 * past {@code literalsLimit}, which the caller guarantees is within the literals array.
 * <p>
 * This is the tier 8 implementation of {@link ZstdArraySequenceDecoder}.
 */
@InterfaceAudience.Private
final class ZstdArraySequenceDecoder8 implements ZstdArraySequenceDecoder {

  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  // For a match at a distance shorter than eight bytes, how far to move the source after the
  // first four bytes, and back after the next four, so that the distance becomes a multiple of the
  // pattern length of at least eight
  private static final int[] INCREMENT_32 = { 4, 1, 2, 1, 4, 4, 4, 4 };
  private static final int[] DECREMENT_64 = { 0, 0, 0, -1, 0, 1, 2, 3 };

  /**
   * The masks of the low n bits, for n below 64. The fast loop of {@link #decode0} reads a field of
   * n bits, n at most 28 for extra bits and at most 9 for a state, with one shift and this mask;
   * the index is masked to six bits so that it needs no bounds check.
   */
  private static final long[] MASKS = new long[64];

  static {
    for (int n = 1; n < MASKS.length; n++) {
      MASKS[n] = (1L << n) - 1;
    }
  }

  /** Above this many extra bits in one sequence, the bit stream is reloaded before the states. */
  private static final int RELOAD_THRESHOLD =
    64 - 7 - (LITERAL_LENGTH_TABLE_LOG + MATCH_LENGTH_TABLE_LOG + OFFSET_TABLE_LOG);

  /**
   * The most bits a sequence of the fast loop of {@link #decode0} consumes after its reload: at
   * most 7 left over from the reload, at most {@link #RELOAD_THRESHOLD} extra bits (sequences with
   * more leave the fast loop before consuming anything), and the three state updates, at most
   * {@link Constants#LITERAL_LENGTH_TABLE_LOG} + {@link Constants#MATCH_LENGTH_TABLE_LOG} +
   * {@link Constants#OFFSET_TABLE_LOG} bits: 7 + 31 + 9 + 9 + 8 = 64, all within the loaded long.
   */
  private static final int FAST_LOOP_BITS =
    7 + RELOAD_THRESHOLD + LITERAL_LENGTH_TABLE_LOG + MATCH_LENGTH_TABLE_LOG + OFFSET_TABLE_LOG;

  static {
    // the fast loop relies on this; see FAST_LOOP_BITS
    if (FAST_LOOP_BITS > 64) {
      throw new AssertionError("FAST_LOOP_BITS");
    }
  }

  /**
   * Builds the decoding table of a sequence code from its FSE table: one long per state, holding
   * everything decoding the state needs, so that it takes one table lookup. The low 32 bits hold
   * the base value of the state's code, the next 8 bits the number of extra bits of the code, the
   * next 8 the number of bits of the next state, and the high 16 bits the base of the next state.
   * Only the states of the table are written.
   * @param table     the FSE table, whose symbols are valid codes
   * @param base      the base value of each code
   * @param extraBits the number of extra bits of each code
   * @param decode    the decoding table to fill
   */
  @Override
  public void buildDecodeTable(FiniteStateEntropy.Table table, int[] base, int[] extraBits,
    long[] decode) {
    buildDecodeTable0(table, base, extraBits, decode);
  }

  /** The body of {@link #buildDecodeTable}; see {@link Tier} for why it is static. */
  private static void buildDecodeTable0(FiniteStateEntropy.Table table, int[] base, int[] extraBits,
    long[] decode) {
    int size = 1 << table.log2Size;
    byte[] symbol = table.symbol;
    byte[] numberOfBits = table.numberOfBits;
    int[] newState = table.newState;
    for (int i = 0; i < size; i++) {
      int code = symbol[i] & 0xFF;
      decode[i] = (base[code] & 0xFFFF_FFFFL) | ((long) extraBits[code] << 32)
        | ((long) (numberOfBits[i] & 0xFF) << 40) | ((long) newState[i] << 48);
    }
  }

  /** The base value of the code of a decoding table entry. */
  private static int baseValue(long entry) {
    return (int) entry;
  }

  /** The number of extra bits of the code of a decoding table entry. */
  private static int extraBits(long entry) {
    return (int) (entry >>> 32) & 0xFF;
  }

  /** The number of bits of the next state of a decoding table entry. */
  private static int stateBits(long entry) {
    return (int) (entry >>> 40) & 0xFF;
  }

  /** The base of the next state of a decoding table entry. */
  private static int stateBase(long entry) {
    return (int) (entry >>> 48);
  }

  /**
   * Decodes {@code sequenceCount} sequences, at least one, from the bit stream
   * {@code input[inputOffset, inputLimit)}, writing their literals, taken from
   * {@code literals[literalsOffset, literalsLimit)}, and matches to {@code output} from
   * {@code outputOffset}, followed by the literals left over. Returns the number of bytes written.
   * Matches may refer back to {@code outputStart}, the earliest output of the frame within its
   * window. The extra bits of the last sequence must end the bit stream exactly.
   */
  @Override
  public int decode(byte[] input, final int inputOffset, final int inputLimit, int sequenceCount,
    long[] literalsLengthDecode, int literalsLengthLog, long[] offsetCodesDecode,
    int offsetCodesLog, long[] matchLengthDecode, int matchLengthLog, int[] previousOffsets,
    byte[] output, final int outputOffset, final int outputLimit, final int outputStart,
    byte[] literals, final int literalsOffset, final int literalsLimit) {
    return decode0(input, inputOffset, inputLimit, sequenceCount, literalsLengthDecode,
      literalsLengthLog, offsetCodesDecode, offsetCodesLog, matchLengthDecode, matchLengthLog,
      previousOffsets, output, outputOffset, outputLimit, outputStart, literals, literalsOffset,
      literalsLimit);
  }

  /** The body of {@link #decode}; see {@link Tier} for why it is static. */
  @SuppressWarnings("checkstyle:MethodLength")
  private static int decode0(byte[] input, final int inputOffset, final int inputLimit,
    int sequenceCount, long[] literalsLengthDecode, int literalsLengthLog, long[] offsetCodesDecode,
    int offsetCodesLog, long[] matchLengthDecode, int matchLengthLog, int[] previousOffsets,
    byte[] output, final int outputOffset, final int outputLimit, final int outputStart,
    byte[] literals, final int literalsOffset, final int literalsLimit) {
    final int fastOutputLimit = outputLimit - SIZE_OF_LONG;
    final int fastMatchOutputLimit = fastOutputLimit - SIZE_OF_LONG;
    final int start = inputOffset;

    int op = outputOffset;
    int literalsInput = literalsOffset;

    // initialize the bit stream
    verify(inputLimit - start >= 1, start, "Bitstream is empty");
    int lastByte = input[inputLimit - 1] & 0xFF;
    verify(lastByte != 0, inputLimit, "Bitstream end mark not present");
    int consumed = SIZE_OF_LONG - Util.highestBit(lastByte);
    int current;
    long bits;
    if (inputLimit - start >= SIZE_OF_LONG) {
      current = inputLimit - SIZE_OF_LONG;
      bits = MEM.getLong(input, current);
    } else {
      current = start;
      bits = HuffmanArrayDecoder8.readTail(input, start, inputLimit - start);
      consumed += (SIZE_OF_LONG - (inputLimit - start)) * 8;
    }

    int literalsLengthState = (int) BitInputStream.peekBits(consumed, bits, literalsLengthLog);
    consumed += literalsLengthLog;
    int offsetCodesState = (int) BitInputStream.peekBits(consumed, bits, offsetCodesLog);
    consumed += offsetCodesLog;
    int matchLengthState = (int) BitInputStream.peekBits(consumed, bits, matchLengthLog);
    consumed += matchLengthLog;

    int offset0 = previousOffsets[0];
    int offset1 = previousOffsets[1];
    int offset2 = previousOffsets[2];

    // The bits of the stream left after the extra bits of the last sequence, which must be none: no
    // state update follows the last sequence in the stream. Only the general loop sets it. The
    // fast loop decodes a sequence only while the loaded bytes are at least eight bytes after the
    // start of the stream, and consumes at most 7 + RELOAD_THRESHOLD = 38 bits of the loaded long
    // up to the end of its extra bits, so at least 26 bits of the stream are left there: if the
    // fast loop decodes the last sequence, the stream is not consumed exactly, and the initial
    // value fails the check after the loops.
    int bitsLeftAtEnd = -1;

    // The fast loop, while the loaded bytes are at least eight bytes after the start of the stream:
    // one reload per sequence, which needs no test. FAST_LOOP_BITS bounds what a sequence of this
    // loop consumes after its reload, so at the top of the loop at most 64 bits are consumed (the
    // states read first take at most 8 + 9 + 8 + 9 = 34), the stream has not run out, and moving
    // back consumed / 8 <= 8 bytes keeps the loaded bytes at or after start. A sequence with more
    // extra bits than that bound allows, and the sequences near the start of the stream, are
    // decoded by the general loop below.
    while (sequenceCount > 0 && current - start >= SIZE_OF_LONG) {
      current -= consumed >>> 3;
      bits = MEM.getLong(input, current);
      consumed &= 0b111;
      // the bits not consumed yet are the low avail bits of bits; a field of n bits is the top n
      // of them
      int avail = 64 - consumed;

      // decode the sequence. Codes without extra bits read none: the mask of zero bits is zero.
      final long literalsLengthEntry = literalsLengthDecode[literalsLengthState];
      final long matchLengthEntry = matchLengthDecode[matchLengthState];
      final long offsetCodesEntry = offsetCodesDecode[offsetCodesState];

      int literalsLengthBits = extraBits(literalsLengthEntry);
      int matchLengthBits = extraBits(matchLengthEntry);
      // the number of extra bits of an offset code is the code
      int offsetBits = extraBits(offsetCodesEntry);
      if (literalsLengthBits + matchLengthBits + offsetBits > RELOAD_THRESHOLD) {
        // the general loop decodes this sequence from the same state: its reload moves nothing
        // now that fewer than eight bits are consumed
        break;
      }
      sequenceCount--;

      avail -= offsetBits;
      int offset =
        baseValue(offsetCodesEntry) + (int) ((bits >>> avail) & MASKS[offsetBits & 0x3F]);

      if (offsetBits <= 1) {
        // literal length code zero is the only code with a base value of zero
        if (baseValue(literalsLengthEntry) == 0) {
          offset++;
        }
        if (offset != 0) {
          int temp;
          if (offset == 3) {
            temp = offset0 - 1;
          } else if (offset == 1) {
            temp = offset1;
          } else {
            temp = offset2;
          }
          // a repeat offset of zero is not valid
          verify(temp != 0, inputOffset, "Repeat offset is zero");
          if (offset != 1) {
            offset2 = offset1;
          }
          offset1 = offset0;
          offset0 = temp;
          offset = temp;
        } else {
          offset = offset0;
        }
      } else {
        offset2 = offset1;
        offset1 = offset0;
        offset0 = offset;
      }

      avail -= matchLengthBits;
      int matchLength =
        baseValue(matchLengthEntry) + (int) ((bits >>> avail) & MASKS[matchLengthBits & 0x3F]);

      avail -= literalsLengthBits;
      int literalsLength = baseValue(literalsLengthEntry)
        + (int) ((bits >>> avail) & MASKS[literalsLengthBits & 0x3F]);

      // update the states
      int numberOfBits = stateBits(literalsLengthEntry);
      avail -= numberOfBits;
      literalsLengthState =
        stateBase(literalsLengthEntry) + (int) ((bits >>> avail) & MASKS[numberOfBits & 0x3F]);

      numberOfBits = stateBits(matchLengthEntry);
      avail -= numberOfBits;
      matchLengthState =
        stateBase(matchLengthEntry) + (int) ((bits >>> avail) & MASKS[numberOfBits & 0x3F]);

      numberOfBits = stateBits(offsetCodesEntry);
      avail -= numberOfBits;
      offsetCodesState =
        stateBase(offsetCodesEntry) + (int) ((bits >>> avail) & MASKS[numberOfBits & 0x3F]);
      consumed = 64 - avail;

      // execute the sequence; the lengths are below 2^18, so the sums cannot overflow
      verify(literalsLength + matchLength <= outputLimit - op, inputOffset,
        "Output buffer too small");
      verify(literalsLength <= literalsLimit - literalsInput, inputOffset, "Input is corrupted");
      final int literalOutputLimit = op + literalsLength;
      final int matchOutputLimit = literalOutputLimit + matchLength;
      int match = literalOutputLimit - offset;
      verify(match >= outputStart, inputOffset, "Input is corrupted");

      if (literalOutputLimit > fastOutputLimit) {
        executeLastSequence(output, op, literalOutputLimit, matchOutputLimit, fastOutputLimit,
          literals, literalsInput, match);
      } else {
        // literals, eight bytes at a time, with room after them in the output and the literals
        int i = 0;
        do {
          MEM.putLong(output, op + i, MEM.getLong(literals, literalsInput + i));
          i += SIZE_OF_LONG;
        } while (i < literalsLength);
        op = literalOutputLimit;

        // the first eight bytes of the match, which may pass its end
        if (offset < 8) {
          output[op] = output[match];
          output[op + 1] = output[match + 1];
          output[op + 2] = output[match + 2];
          output[op + 3] = output[match + 3];
          match += INCREMENT_32[offset];
          MEM.putInt(output, op + 4, MEM.getInt(output, match));
          match -= DECREMENT_64[offset];
        } else {
          MEM.putLong(output, op, MEM.getLong(output, match));
          match += SIZE_OF_LONG;
        }
        op += SIZE_OF_LONG;

        // the rest of the match
        if (matchOutputLimit < fastMatchOutputLimit) {
          int copied = SIZE_OF_LONG;
          do {
            MEM.putLong(output, op, MEM.getLong(output, match));
            op += SIZE_OF_LONG;
            match += SIZE_OF_LONG;
            copied += SIZE_OF_LONG;
          } while (copied < matchLength);
        } else {
          while (op < fastOutputLimit) {
            MEM.putLong(output, op, MEM.getLong(output, match));
            match += SIZE_OF_LONG;
            op += SIZE_OF_LONG;
          }
          while (op < matchOutputLimit) {
            output[op++] = output[match++];
          }
        }
      }
      op = matchOutputLimit;
      literalsInput += literalsLength;
    }

    while (sequenceCount > 0) {
      sequenceCount--;

      // reload. A stream that has run out has no bits left for this sequence.
      verify(consumed <= 64, inputOffset, "Not all sequences were consumed");
      if (current != start) {
        if (current - start >= SIZE_OF_LONG) {
          current -= consumed >>> 3;
          bits = MEM.getLong(input, current);
          consumed &= 0b111;
        } else {
          long state = HuffmanArrayDecoder8.reloadNearStart(start, current, consumed);
          current = (int) (state >>> 32);
          consumed = ((int) state) >>> 1;
          bits = MEM.getLong(input, current);
        }
      }

      // decode the sequence. Codes without extra bits read none: peekBits of zero bits is zero.
      final long literalsLengthEntry = literalsLengthDecode[literalsLengthState];
      final long matchLengthEntry = matchLengthDecode[matchLengthState];
      final long offsetCodesEntry = offsetCodesDecode[offsetCodesState];

      int literalsLengthBits = extraBits(literalsLengthEntry);
      int matchLengthBits = extraBits(matchLengthEntry);
      // the number of extra bits of an offset code is the code
      int offsetBits = extraBits(offsetCodesEntry);

      int offset =
        baseValue(offsetCodesEntry) + (int) BitInputStream.peekBits(consumed, bits, offsetBits);
      consumed += offsetBits;

      if (offsetBits <= 1) {
        // literal length code zero is the only code with a base value of zero
        if (baseValue(literalsLengthEntry) == 0) {
          offset++;
        }
        if (offset != 0) {
          int temp;
          if (offset == 3) {
            temp = offset0 - 1;
          } else if (offset == 1) {
            temp = offset1;
          } else {
            temp = offset2;
          }
          // a repeat offset of zero is not valid
          verify(temp != 0, inputOffset, "Repeat offset is zero");
          if (offset != 1) {
            offset2 = offset1;
          }
          offset1 = offset0;
          offset0 = temp;
          offset = temp;
        } else {
          offset = offset0;
        }
      } else {
        offset2 = offset1;
        offset1 = offset0;
        offset0 = offset;
      }

      int matchLength = baseValue(matchLengthEntry)
        + (int) BitInputStream.peekBits(consumed, bits, matchLengthBits);
      consumed += matchLengthBits;

      int literalsLength = baseValue(literalsLengthEntry)
        + (int) BitInputStream.peekBits(consumed, bits, literalsLengthBits);
      consumed += literalsLengthBits;

      if (literalsLengthBits + matchLengthBits + offsetBits > RELOAD_THRESHOLD) {
        // reload, as above, ignoring whether the stream has run out
        if (consumed <= 64 && current != start) {
          if (current - start >= SIZE_OF_LONG) {
            current -= consumed >>> 3;
            bits = MEM.getLong(input, current);
            consumed &= 0b111;
          } else {
            long state = HuffmanArrayDecoder8.reloadNearStart(start, current, consumed);
            current = (int) (state >>> 32);
            consumed = ((int) state) >>> 1;
            bits = MEM.getLong(input, current);
          }
        }
      }

      if (sequenceCount == 0) {
        // the last sequence: no state update follows it, and its extra bits end the stream
        bitsLeftAtEnd = ((current - start) << 3) + 64 - consumed;
      } else {
        // update the states
        int numberOfBits = stateBits(literalsLengthEntry);
        literalsLengthState = stateBase(literalsLengthEntry)
          + (int) BitInputStream.peekBits(consumed, bits, numberOfBits);
        consumed += numberOfBits;

        numberOfBits = stateBits(matchLengthEntry);
        matchLengthState =
          stateBase(matchLengthEntry) + (int) BitInputStream.peekBits(consumed, bits, numberOfBits);
        consumed += numberOfBits;

        numberOfBits = stateBits(offsetCodesEntry);
        offsetCodesState =
          stateBase(offsetCodesEntry) + (int) BitInputStream.peekBits(consumed, bits, numberOfBits);
        consumed += numberOfBits;
      }

      // execute the sequence; the lengths are below 2^18, so the sums cannot overflow
      verify(literalsLength + matchLength <= outputLimit - op, inputOffset,
        "Output buffer too small");
      verify(literalsLength <= literalsLimit - literalsInput, inputOffset, "Input is corrupted");
      final int literalOutputLimit = op + literalsLength;
      final int matchOutputLimit = literalOutputLimit + matchLength;
      int match = literalOutputLimit - offset;
      verify(match >= outputStart, inputOffset, "Input is corrupted");

      if (literalOutputLimit > fastOutputLimit) {
        executeLastSequence(output, op, literalOutputLimit, matchOutputLimit, fastOutputLimit,
          literals, literalsInput, match);
      } else {
        // literals, eight bytes at a time, with room after them in the output and the literals
        int i = 0;
        do {
          MEM.putLong(output, op + i, MEM.getLong(literals, literalsInput + i));
          i += SIZE_OF_LONG;
        } while (i < literalsLength);
        op = literalOutputLimit;

        // the first eight bytes of the match, which may pass its end
        if (offset < 8) {
          output[op] = output[match];
          output[op + 1] = output[match + 1];
          output[op + 2] = output[match + 2];
          output[op + 3] = output[match + 3];
          match += INCREMENT_32[offset];
          MEM.putInt(output, op + 4, MEM.getInt(output, match));
          match -= DECREMENT_64[offset];
        } else {
          MEM.putLong(output, op, MEM.getLong(output, match));
          match += SIZE_OF_LONG;
        }
        op += SIZE_OF_LONG;

        // the rest of the match
        if (matchOutputLimit < fastMatchOutputLimit) {
          int copied = SIZE_OF_LONG;
          do {
            MEM.putLong(output, op, MEM.getLong(output, match));
            op += SIZE_OF_LONG;
            match += SIZE_OF_LONG;
            copied += SIZE_OF_LONG;
          } while (copied < matchLength);
        } else {
          while (op < fastOutputLimit) {
            MEM.putLong(output, op, MEM.getLong(output, match));
            match += SIZE_OF_LONG;
            op += SIZE_OF_LONG;
          }
          while (op < matchOutputLimit) {
            output[op++] = output[match++];
          }
        }
      }
      op = matchOutputLimit;
      literalsInput += literalsLength;
    }

    verify(bitsLeftAtEnd == 0, inputOffset, "Sequence bit stream is not fully consumed");

    previousOffsets[0] = offset0;
    previousOffsets[1] = offset1;
    previousOffsets[2] = offset2;

    // the literals left over
    int lastLiteralsSize = literalsLimit - literalsInput;
    verify(lastLiteralsSize <= outputLimit - op, inputOffset, "Output buffer too small");
    System.arraycopy(literals, literalsInput, output, op, lastLiteralsSize);
    op += lastLiteralsSize;
    return op - outputOffset;
  }

  private static void executeLastSequence(byte[] output, int op, int literalOutputLimit,
    int matchOutputLimit, int fastOutputLimit, byte[] literals, int literalsInput, int match) {
    // literals
    if (op < fastOutputLimit) {
      // wild copy up to the last eight bytes of the output
      do {
        MEM.putLong(output, op, MEM.getLong(literals, literalsInput));
        op += SIZE_OF_LONG;
        literalsInput += SIZE_OF_LONG;
      } while (op < fastOutputLimit);
      literalsInput -= op - fastOutputLimit;
      op = fastOutputLimit;
    }
    while (op < literalOutputLimit) {
      output[op++] = literals[literalsInput++];
    }
    // match
    while (op < matchOutputLimit) {
      output[op++] = output[match++];
    }
  }
}
