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

import static org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Constants.LAST_LITERAL_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Constants.MIN_MATCH;

import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;

/**
 * An LZ4 block decoder for byte arrays in the form of one loop that decodes every sequence with
 * every check, for differential tests of the byte array decoder of the selected tier, which must
 * decode exactly as this does: the same output and return value, or the same exception with the
 * same message.
 * <p>
 * It decodes the same format as {@link Lz4RawDecompressor}, which serves every kind of memory, and
 * accepts and rejects exactly the same inputs: every check below is the same as there, written for
 * int indexes so that no sum can overflow.
 * <p>
 * Every sequence but the last leaves at least {@code 12} bytes of output and {@code 8} bytes of
 * input after its literals (otherwise it is treated as the last, and must end the input exactly).
 * The copies rely on that room: literals, and matches at a distance of eight bytes or more, are
 * copied eight bytes at a time and may write up to seven bytes past their own end, but never past
 * {@code outputLimit}, and never read past {@code inputLimit}.
 * <p>
 * Format validation: lengths and offsets are checked against the remaining input and output and
 * against the data decoded so far before anything is copied. Malformed input is rejected with
 * {@link MalformedInputException}.
 * <p>
 * It uses the memory access of the selected tier, as the decoders under test do.
 */
final class Lz4LoopArrayDecompressor implements Lz4RawArrayDecompressor {

  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  private static final int OFFSET_SIZE = 2;
  private static final int TOKEN_SIZE = 1;

  /** Output that must follow the literals of any sequence but the last. */
  private static final int OUTPUT_MARGIN = 8 + MIN_MATCH;
  /** Input that must follow the literals of any sequence but the last. */
  private static final int INPUT_MARGIN = OFFSET_SIZE + TOKEN_SIZE + LAST_LITERAL_SIZE;

  // For a match at a distance shorter than eight bytes, how far to move the source after the
  // first four bytes, and back after the next four, so that the distance becomes a multiple of the
  // pattern length of at least eight
  private static final int[] INCREMENT_32 = { 4, 1, 2, 1, 4, 4, 4, 4 };
  private static final int[] DECREMENT_64 = { 0, 0, 0, -1, 0, 1, 2, 3 };

  /**
   * Decodes the block in {@code input[inputOffset, inputLimit)} into
   * {@code output[outputOffset, outputLimit)} and returns the decoded length, or -1 if the output
   * is empty and the input is not the encoding of empty data. The caller has checked that both
   * ranges lie within their arrays.
   */
  @Override
  public int decompress(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit) {
    return decompress0(input, inputOffset, inputLimit, output, outputOffset, outputLimit);
  }

  /** The body of {@link #decompress}. */
  @SuppressWarnings("checkstyle:MethodLength")
  private static int decompress0(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit) {
    if (inputOffset == inputLimit) {
      throw new MalformedInputException(0, "input is empty");
    }
    if (outputOffset == outputLimit) {
      if (inputLimit - inputOffset == 1 && input[inputOffset] == 0) {
        return 0;
      }
      return -1;
    }

    int ip = inputOffset;
    int op = outputOffset;
    while (ip < inputLimit) {
      final int token = input[ip++] & 0xFF;

      // literal length
      int literalLength = token >>> 4;
      if (literalLength == 0xF) {
        if (ip >= inputLimit) {
          throw new MalformedInputException(ip - inputOffset);
        }
        int value;
        do {
          value = input[ip++] & 0xFF;
          literalLength += value;
          // a run of length bytes long enough to overflow the length is not valid
          if (literalLength < 0) {
            throw new MalformedInputException(ip - inputOffset);
          }
        } while (value == 255 && ip < inputLimit - 15);
      }
      if (literalLength < 0) {
        throw new MalformedInputException(ip - inputOffset);
      }

      if (
        literalLength > outputLimit - OUTPUT_MARGIN - op
          || literalLength > inputLimit - INPUT_MARGIN - ip
      ) {
        // the last literals, which must end the input
        if (literalLength > outputLimit - op) {
          throw new MalformedInputException(ip - inputOffset,
            "attempt to write last literal outside of destination buffer");
        }
        if (literalLength != inputLimit - ip) {
          throw new MalformedInputException(ip - inputOffset, "all input must be consumed");
        }
        System.arraycopy(input, ip, output, op, literalLength);
        op += literalLength;
        break;
      }

      // copy literals; there is room for whole eight byte moves after them on both sides
      int i = 0;
      do {
        MEM.putLong(output, op + i, MEM.getLong(input, ip + i));
        i += 8;
      } while (i < literalLength);
      ip += literalLength;
      op += literalLength;

      // match offset; the room after the literals covers these two bytes
      int offset = MEM.getShort(input, ip) & 0xFFFF;
      ip += OFFSET_SIZE;
      int match = op - offset;
      if (offset == 0 || match < outputOffset) {
        throw new MalformedInputException(ip - inputOffset, "offset outside destination buffer");
      }

      // match length
      int matchLength = token & 0xF;
      if (matchLength == 0xF) {
        int value;
        do {
          // a block with a match ends with a token and at least the last literals
          if (ip >= inputLimit - (TOKEN_SIZE + LAST_LITERAL_SIZE)) {
            throw new MalformedInputException(ip - inputOffset);
          }
          value = input[ip++] & 0xFF;
          matchLength += value;
          // a run of length bytes long enough to overflow the length is not valid
          if (matchLength < 0) {
            throw new MalformedInputException(ip - inputOffset);
          }
        } while (value == 255);
      }
      matchLength += MIN_MATCH;
      if (matchLength < 0) {
        throw new MalformedInputException(ip - inputOffset);
      }

      if (offset >= 8 && matchLength <= outputLimit - OUTPUT_MARGIN - op) {
        // Eight byte moves in order are correct for any overlap at this distance. The loop runs on
        // long positions: for the one to three iterations a typical match needs, that measured
        // faster than an int loop, which the JIT compiles as a counted loop with setup costs.
        long from = match;
        long to = op;
        long end = to + matchLength;
        do {
          MEM.putLong(output, (int) to, MEM.getLong(output, (int) from));
          from += 8;
          to += 8;
        } while (to < end);
        op += matchLength;
        continue;
      }

      // Close to the end of the output, or a pattern shorter than eight bytes
      boolean nearEnd = matchLength > outputLimit - OUTPUT_MARGIN - op;
      if (nearEnd && matchLength > outputLimit - LAST_LITERAL_SIZE - op) {
        throw new MalformedInputException(ip - inputOffset,
          String.format("last %s bytes must be literals", LAST_LITERAL_SIZE));
      }
      int matchEnd = op + matchLength;
      // The first eight bytes; the room after the literals covers them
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
        match += 8;
      }
      op += 8;
      if (nearEnd) {
        while (op < outputLimit - 8) {
          MEM.putLong(output, op, MEM.getLong(output, match));
          op += 8;
          match += 8;
        }
        while (op < matchEnd) {
          output[op++] = output[match++];
        }
      } else {
        while (op < matchEnd) {
          MEM.putLong(output, op, MEM.getLong(output, match));
          op += 8;
          match += 8;
        }
      }
      op = matchEnd;
    }
    return op - outputOffset;
  }
}
