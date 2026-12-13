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
package org.apache.hadoop.hbase.io.compress.pure.lib.lzo;

import static org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoConstants.SIZE_OF_INT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoConstants.SIZE_OF_LONG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoConstants.SIZE_OF_SHORT;

import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * LZO block decoder specialized for byte arrays.
 * <p>
 * It decodes the same format as {@link LzoRawDecompressor}, which serves every kind of memory, and
 * accepts and rejects exactly the same inputs: every check below is the same as there, written for
 * int indexes so that no sum can overflow. Memory is addressed with int indexes into the arrays, so
 * the JIT compiles plain array accesses with no dispatch on the kind of memory.
 * <p>
 * Literals, and matches that end at least eight bytes before {@code outputLimit}, are copied eight
 * bytes at a time and may write up to seven bytes past their own end, but never past
 * {@code outputLimit}, and never read past {@code inputLimit}.
 * <p>
 * Format validation: lengths and offsets are checked against the remaining input and output and
 * against the data decoded so far before anything is copied. Malformed input is rejected with
 * {@link MalformedInputException}.
 * <p>
 * This is the tier 8 implementation of {@link LzoRawArrayDecompressor}.
 */
@InterfaceAudience.Private
final class LzoRawArrayDecompressor8 implements LzoRawArrayDecompressor {

  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  // For a match at a distance shorter than eight bytes, how far to move the source after the
  // first four bytes, and back after the next four, so that the distance becomes a multiple of the
  // pattern length of at least eight
  private static final int[] INCREMENT_32 = { 4, 1, 2, 1, 4, 4, 4, 4 };
  private static final int[] DECREMENT_64 = { 0, 0, 0, -1, 0, 1, 2, 3 };

  /**
   * Decodes the LZO blocks in {@code input[inputOffset, inputLimit)} into
   * {@code output[outputOffset, outputLimit)} and returns the decoded length. The caller has
   * checked that both ranges lie within their arrays.
   */
  @Override
  public int decompress(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit) {
    return decompress0(input, inputOffset, inputLimit, output, outputOffset, outputLimit);
  }

  /** The body of {@link #decompress}; see {@link Tier} for why it is static. */
  @SuppressWarnings({ "InnerAssignment", "checkstyle:MethodLength" })
  private static int decompress0(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit) {
    // nothing compresses to nothing
    if (inputOffset == inputLimit) {
      return 0;
    }

    // last index at which eight bytes can be written without passing outputLimit
    final int fastOutputLimit = outputLimit - SIZE_OF_LONG;

    int ip = inputOffset;
    int op = outputOffset;
    // LZO can concatenate blocks, so decode until all input is consumed
    while (ip < inputLimit) {
      int lastLiteralLength = 0;

      // the first command of a block is a literal run when its high nibble is set
      int first = input[ip] & 0xFF;
      if (first >= 0b0001_0000) {
        ip++;
        int literalLength = first - 17;
        if (
          literalLength < 0 || literalLength > outputLimit - op || literalLength > inputLimit - ip
        ) {
          throw new MalformedInputException(ip - inputOffset);
        }
        System.arraycopy(input, ip, output, op, literalLength);
        ip += literalLength;
        op += literalLength;
        lastLiteralLength = literalLength;
      }

      while (true) {
        if (ip >= inputLimit) {
          throw new MalformedInputException(ip - inputOffset);
        }
        int command = input[ip++] & 0xFF;
        // The command encodings are described in LzoRawDecompressor. They are tested in order of
        // how often they occur.

        int matchLength;
        int matchOffset;
        int literalLength;
        if (command >= 0b0100_0000) {
          // 0bMMMD_DDLL 0bHHHH_HHHH
          matchLength = (command >>> 5) + 1;
          if (ip >= inputLimit) {
            throw new MalformedInputException(ip - inputOffset);
          }
          matchOffset = (command & 0b0001_1100) >>> 2;
          matchOffset |= (input[ip++] & 0xFF) << 3;
          literalLength = command & 0b0000_0011;
        } else if (command >= 0b0010_0000) {
          // 0b001M_MMMM (0bMMMM_MMMM)* 0bDDDD_DDDD_DDDD_DDLL
          matchLength = command & 0b1_1111;
          if (matchLength == 0) {
            matchLength = 0b1_1111;
            int nextByte = 0;
            while (ip < inputLimit && (nextByte = input[ip++] & 0xFF) == 0) {
              matchLength += 0b1111_1111;
            }
            matchLength += nextByte;
          }
          matchLength += 2;

          if (inputLimit - ip < SIZE_OF_SHORT) {
            throw new MalformedInputException(ip - inputOffset);
          }
          int trailer = MEM.getShort(input, ip) & 0xFFFF;
          ip += SIZE_OF_SHORT;

          matchOffset = trailer >>> 2;
          literalLength = trailer & 0b11;
        } else if (command >= 0b0001_0000) {
          // 0b0001_HMMM (0bMMMM_MMMM)* 0bDDDD_DDDD_DDDD_DDLL
          matchLength = command & 0b111;
          if (matchLength == 0) {
            matchLength = 0b111;
            int nextByte = 0;
            while (ip < inputLimit && (nextByte = input[ip++] & 0xFF) == 0) {
              matchLength += 0b1111_1111;
            }
            matchLength += nextByte;
          }
          matchLength += 2;

          if (inputLimit - ip < SIZE_OF_SHORT) {
            throw new MalformedInputException(ip - inputOffset);
          }
          int trailer = MEM.getShort(input, ip) & 0xFFFF;
          ip += SIZE_OF_SHORT;

          matchOffset = (command & 0b1000) << 11;
          matchOffset += trailer >> 2;
          if (matchOffset == 0) {
            // a match offset of zero ends the block
            break;
          }
          matchOffset += 0b11_1111_1111_1111;
          literalLength = trailer & 0b11;
        } else if (lastLiteralLength == 0) {
          // 0b0000_LLLL (0bLLLL_LLLL)*: four or more literals only
          matchOffset = 0;
          matchLength = 0;
          literalLength = command & 0b1111;
          if (literalLength == 0) {
            literalLength = 0b1111;
            int nextByte = 0;
            while (ip < inputLimit && (nextByte = input[ip++] & 0xFF) == 0) {
              literalLength += 0b1111_1111;
            }
            literalLength += nextByte;
          }
          literalLength += 3;
        } else {
          // 0b0000_DDLL 0bHHHH_HHHH: a 2 byte match within 1 KiB after a run of one to three
          // literals, or a 3 byte match at a distance of 2049 to 3072 after a longer run
          if (ip >= inputLimit) {
            throw new MalformedInputException(ip - inputOffset);
          }
          matchOffset = (command & 0b1100) >>> 2;
          matchOffset |= (input[ip++] & 0xFF) << 2;
          if (lastLiteralLength <= 3) {
            matchLength = 2;
          } else {
            matchLength = 3;
            matchOffset |= 0b1000_0000_0000;
          }
          literalLength = command & 0b0000_0011;
        }

        if (matchLength < 0) {
          throw new MalformedInputException(ip - inputOffset);
        }

        // copy match
        if (matchLength != 0) {
          // LZO encodes the match offset minus one
          matchOffset++;
          int match = op - matchOffset;
          if (match < outputOffset || matchLength > outputLimit - op) {
            throw new MalformedInputException(ip - inputOffset);
          }
          final int matchEnd = op + matchLength;

          if (op > fastOutputLimit) {
            // too close to the end for wide moves
            while (op < matchEnd) {
              output[op++] = output[match++];
            }
          } else {
            // the first eight bytes, which may pass the end of a short match
            if (matchOffset < SIZE_OF_LONG) {
              output[op] = output[match];
              output[op + 1] = output[match + 1];
              output[op + 2] = output[match + 2];
              output[op + 3] = output[match + 3];
              match += INCREMENT_32[matchOffset];
              MEM.putInt(output, op + SIZE_OF_INT, MEM.getInt(output, match));
              match -= DECREMENT_64[matchOffset];
            } else {
              MEM.putLong(output, op, MEM.getLong(output, match));
              match += SIZE_OF_LONG;
            }
            op += SIZE_OF_LONG;

            if (op < matchEnd) {
              if (matchEnd >= fastOutputLimit) {
                while (op < fastOutputLimit) {
                  MEM.putLong(output, op, MEM.getLong(output, match));
                  match += SIZE_OF_LONG;
                  op += SIZE_OF_LONG;
                }
                while (op < matchEnd) {
                  output[op++] = output[match++];
                }
              } else {
                do {
                  MEM.putLong(output, op, MEM.getLong(output, match));
                  match += SIZE_OF_LONG;
                  op += SIZE_OF_LONG;
                } while (op < matchEnd);
              }
            }
          }
          // the wide moves may have passed the end of the match
          op = matchEnd;
        }

        // copy literals
        if (literalLength < 0) {
          throw new MalformedInputException(ip - inputOffset);
        }
        if (
          literalLength > fastOutputLimit - op || literalLength > inputLimit - SIZE_OF_LONG - ip
        ) {
          if (literalLength > outputLimit - op || literalLength > inputLimit - ip) {
            throw new MalformedInputException(ip - inputOffset);
          }
          // close to the end of the input or the output: exact copy
          System.arraycopy(input, ip, output, op, literalLength);
        } else if (literalLength <= SIZE_OF_INT) {
          // most runs are short
          MEM.putInt(output, op, MEM.getInt(input, ip));
        } else {
          // eight bytes at a time; there is room for the moves past the end on both sides
          int i = 0;
          do {
            MEM.putLong(output, op + i, MEM.getLong(input, ip + i));
            i += SIZE_OF_LONG;
          } while (i < literalLength);
        }
        ip += literalLength;
        op += literalLength;
        lastLiteralLength = literalLength;
      }
    }
    return op - outputOffset;
  }
}
