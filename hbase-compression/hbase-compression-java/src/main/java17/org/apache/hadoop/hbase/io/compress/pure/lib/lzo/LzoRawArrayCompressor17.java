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

import static org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoConstants.SIZE_OF_LONG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoConstants.SIZE_OF_SHORT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoRawCompressor.LAST_LITERAL_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoRawCompressor.MIN_MATCH;

import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * LZO block encoder specialized for byte arrays.
 * <p>
 * It produces exactly the same output as {@link LzoRawCompressor}, which serves every kind of
 * memory, but addresses memory with int indexes into the arrays, so the JIT compiles plain array
 * accesses with no dispatch on the kind of memory. See {@link LzoRawCompressor} for the algorithm.
 * <p>
 * This is the tier 17 implementation of {@link LzoRawArrayCompressor}.
 */
@InterfaceAudience.Private
class LzoRawArrayCompressor17 implements LzoRawArrayCompressor {

  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  private static final int MAX_INPUT_SIZE = 0x7E000000;
  private static final int COPY_LENGTH = 8;
  private static final int MATCH_FIND_LIMIT = COPY_LENGTH + MIN_MATCH;
  private static final int MIN_LENGTH = MATCH_FIND_LIMIT + 1;
  private static final int ML_BITS = 4;
  private static final int RUN_BITS = 8 - ML_BITS;
  private static final int RUN_MASK = (1 << RUN_BITS) - 1;
  private static final int MAX_DISTANCE = 0b1100_0000_0000_0000 - 1;
  private static final int SKIP_TRIGGER = 6;

  /**
   * Whether literals of up to 16 bytes, the length of most matches and short matches at short
   * distances are handled without loops or calls: a literal moved with one or two eight byte moves,
   * the first eight bytes of a match compared in the main loop, and a match of up to 8 bytes at a
   * distance of up to 2048 written as one two byte store. By default on x86-64 only, where it is
   * faster; on aarch64 the loops are faster. The system property
   * {@value Tier#LZO_SHORT_PATHS_PROPERTY} sets it either way, for testing and diagnosis. Both
   * variants write the same bytes, to the same places. Each variant is a method of its own,
   * {@link #compress0} and {@link #compressShortPaths}, so that the JIT compiler compiles the
   * chosen one with no trace of the other: with both in one method, the loops measured 13 to 19%
   * slower on aarch64 with the short paths off.
   */
  private static final boolean SHORT_PATHS =
    Tier.booleanProperty(Tier.LZO_SHORT_PATHS_PROPERTY, Tier.isX86_64());

  /**
   * Compresses {@code input[inputOffset, inputOffset + inputLength)} into {@code output} from
   * {@code outputOffset}, and returns the compressed length. The caller has checked that both
   * ranges lie within their arrays.
   */
  @Override
  public int compress(final byte[] input, final int inputOffset, final int inputLength,
    final byte[] output, final int outputOffset, final int maxOutputLength, final int[] table) {
    return SHORT_PATHS
      ? compressShortPaths(input, inputOffset, inputLength, output, outputOffset, maxOutputLength,
        table)
      : compress0(input, inputOffset, inputLength, output, outputOffset, maxOutputLength, table);
  }

  /** The body of {@link #compress}; see {@link Tier} for why it is static. */
  private static int compress0(final byte[] input, final int inputOffset, final int inputLength,
    final byte[] output, final int outputOffset, final int maxOutputLength, final int[] table) {
    int tableSize = LzoRawCompressor.computeTableSize(inputLength);
    // entries hold input indexes, all starting at the start of the input
    Arrays.fill(table, 0, tableSize, inputOffset);
    int mask = tableSize - 1;

    if (inputLength > MAX_INPUT_SIZE) {
      throw new IllegalArgumentException("Max input length exceeded");
    }
    if (maxOutputLength < LzoRawCompressor.maxCompressedLength(inputLength)) {
      throw new IllegalArgumentException("Max output length must be larger than "
        + LzoRawCompressor.maxCompressedLength(inputLength));
    }

    // nothing compresses to nothing
    if (inputLength == 0) {
      return 0;
    }

    int ip = inputOffset;
    int op = outputOffset;
    final int inputLimit = inputOffset + inputLength;
    final int matchFindLimit = inputLimit - MATCH_FIND_LIMIT;
    final int matchLimit = inputLimit - LAST_LITERAL_SIZE;

    if (inputLength < MIN_LENGTH) {
      return emitLastLiteral(true, output, op, input, ip, inputLimit - ip) - outputOffset;
    }

    int anchor = ip;
    table[hash(MEM.getLong(input, ip), mask)] = ip;
    ip++;
    // the eight bytes at the next position to look at, and their hash
    long nextValue = MEM.getLong(input, ip);
    int nextHash = hash(nextValue, mask);

    boolean firstLiteral = true;
    while (true) {
      int next = ip;
      int findMatchAttempts = 1 << SKIP_TRIGGER;
      int step = 1;

      // find a four byte match, looking at fewer positions the longer none is found
      int match;
      long value;
      do {
        int hash = nextHash;
        value = nextValue;
        ip = next;
        next += step;
        step = (findMatchAttempts++) >>> SKIP_TRIGGER;
        if (next > matchFindLimit) {
          return emitLastLiteral(firstLiteral, output, op, input, anchor, inputLimit - anchor)
            - outputOffset;
        }
        match = table[hash];
        nextValue = MEM.getLong(input, next);
        nextHash = hash(nextValue, mask);
        table[hash] = ip;
        // the low four bytes of value are the four bytes at ip
      } while (MEM.getInt(input, match) != (int) value || match + MAX_DISTANCE < ip);

      // extend the match backwards
      while (ip > anchor && match > inputOffset && input[ip - 1] == input[match - 1]) {
        --ip;
        --match;
      }

      // literals; the output has room for whole eight byte moves after them
      int literalLength = ip - anchor;
      op = encodeLiteralLength(firstLiteral, output, op, literalLength);
      firstLiteral = false;
      int literalEnd = op + literalLength;
      int from = anchor;
      do {
        MEM.putLong(output, op, MEM.getLong(input, from));
        from += SIZE_OF_LONG;
        op += SIZE_OF_LONG;
      } while (op < literalEnd);
      op = literalEnd;

      while (true) {
        int offset = ip - match;

        // match
        ip += MIN_MATCH;
        int matchLength = count(input, ip, match + MIN_MATCH, matchLimit);
        ip += matchLength;
        op = emitCopy(output, op, offset, matchLength + MIN_MATCH);
        anchor = ip;
        if (ip > matchFindLimit) {
          return emitLastLiteral(false, output, op, input, anchor, inputLimit - anchor)
            - outputOffset;
        }

        int position = ip - 2;
        table[hash(MEM.getLong(input, position), mask)] = position;

        // test the next position for an immediate match
        value = MEM.getLong(input, ip);
        int hash = hash(value, mask);
        match = table[hash];
        table[hash] = ip;
        if (match + MAX_DISTANCE < ip || MEM.getInt(input, match) != (int) value) {
          ip++;
          nextValue = MEM.getLong(input, ip);
          nextHash = hash(nextValue, mask);
          break;
        }
        // another match with no literals before it
      }
    }
  }

  /**
   * The body of {@link #compress} with {@link #SHORT_PATHS}: the same steps as {@link #compress0},
   * with short literals, the length of most matches and short matches handled without loops or
   * calls.
   */
  private static int compressShortPaths(final byte[] input, final int inputOffset,
    final int inputLength, final byte[] output, final int outputOffset, final int maxOutputLength,
    final int[] table) {
    int tableSize = LzoRawCompressor.computeTableSize(inputLength);
    // entries hold input indexes, all starting at the start of the input
    Arrays.fill(table, 0, tableSize, inputOffset);
    int mask = tableSize - 1;

    if (inputLength > MAX_INPUT_SIZE) {
      throw new IllegalArgumentException("Max input length exceeded");
    }
    if (maxOutputLength < LzoRawCompressor.maxCompressedLength(inputLength)) {
      throw new IllegalArgumentException("Max output length must be larger than "
        + LzoRawCompressor.maxCompressedLength(inputLength));
    }

    // nothing compresses to nothing
    if (inputLength == 0) {
      return 0;
    }

    int ip = inputOffset;
    int op = outputOffset;
    final int inputLimit = inputOffset + inputLength;
    final int matchFindLimit = inputLimit - MATCH_FIND_LIMIT;
    final int matchLimit = inputLimit - LAST_LITERAL_SIZE;

    if (inputLength < MIN_LENGTH) {
      return emitLastLiteral(true, output, op, input, ip, inputLimit - ip) - outputOffset;
    }

    int anchor = ip;
    table[hash(MEM.getLong(input, ip), mask)] = ip;
    ip++;
    // the eight bytes at the next position to look at, and their hash
    long nextValue = MEM.getLong(input, ip);
    int nextHash = hash(nextValue, mask);

    boolean firstLiteral = true;
    while (true) {
      int next = ip;
      int findMatchAttempts = 1 << SKIP_TRIGGER;
      int step = 1;

      // find a four byte match, looking at fewer positions the longer none is found
      int match;
      long value;
      do {
        int hash = nextHash;
        value = nextValue;
        ip = next;
        next += step;
        step = (findMatchAttempts++) >>> SKIP_TRIGGER;
        if (next > matchFindLimit) {
          return emitLastLiteral(firstLiteral, output, op, input, anchor, inputLimit - anchor)
            - outputOffset;
        }
        match = table[hash];
        nextValue = MEM.getLong(input, next);
        nextHash = hash(nextValue, mask);
        table[hash] = ip;
        // the low four bytes of value are the four bytes at ip
      } while (MEM.getInt(input, match) != (int) value || match + MAX_DISTANCE < ip);

      // extend the match backwards
      while (ip > anchor && match > inputOffset && input[ip - 1] == input[match - 1]) {
        --ip;
        --match;
      }

      // literals; the output has room for whole eight byte moves after them
      int literalLength = ip - anchor;
      op = encodeLiteralLength(firstLiteral, output, op, literalLength);
      firstLiteral = false;
      if (literalLength <= 2 * SIZE_OF_LONG) {
        MEM.putLong(output, op, MEM.getLong(input, anchor));
        if (literalLength > SIZE_OF_LONG) {
          MEM.putLong(output, op + SIZE_OF_LONG, MEM.getLong(input, anchor + SIZE_OF_LONG));
        }
        op += literalLength;
      } else {
        op = copyLiteral(output, op, input, anchor, literalLength);
      }

      while (true) {
        int offset = ip - match;

        // match: the first comparison decides most lengths; it reads ip + 4 to ip + 12, within
        // the input since ip <= matchFindLimit = inputLimit - 12, and the same span before it at
        // the candidate
        ip += MIN_MATCH;
        long diff = MEM.getLong(input, match + MIN_MATCH) ^ MEM.getLong(input, ip);
        int matchLength;
        if (diff != 0) {
          matchLength = Math.min(Long.numberOfTrailingZeros(diff) >> 3, matchLimit - ip);
        } else {
          matchLength = count(input, ip, match + MIN_MATCH, matchLimit);
        }
        ip += matchLength;
        matchLength += MIN_MATCH;
        if (matchLength <= 8 && offset <= 2048 && offset >= 1) {
          // 0bMMMP_PPLL 0bPPPP_PPPP, with the match length and offset minus one
          int m = offset - 1;
          MEM.putShort(output, op,
            (short) (((matchLength - 1) << 5) | ((m & 0b111) << 2) | ((m >>> 3) << 8)));
          op += SIZE_OF_SHORT;
        } else {
          op = emitCopy(output, op, offset, matchLength);
        }
        anchor = ip;
        if (ip > matchFindLimit) {
          return emitLastLiteral(false, output, op, input, anchor, inputLimit - anchor)
            - outputOffset;
        }

        int position = ip - 2;
        table[hash(MEM.getLong(input, position), mask)] = position;

        // test the next position for an immediate match
        value = MEM.getLong(input, ip);
        int hash = hash(value, mask);
        match = table[hash];
        table[hash] = ip;
        if (match + MAX_DISTANCE < ip || MEM.getInt(input, match) != (int) value) {
          ip++;
          nextValue = MEM.getLong(input, ip);
          nextHash = hash(nextValue, mask);
          break;
        }
        // another match with no literals before it
      }
    }
  }

  /**
   * Copies a literal in whole eight byte moves, which may write up to seven bytes past it; the
   * output has room for them, see the caller.
   */
  private static int copyLiteral(byte[] output, int op, byte[] input, int from, int literalLength) {
    int literalEnd = op + literalLength;
    do {
      MEM.putLong(output, op, MEM.getLong(input, from));
      from += SIZE_OF_LONG;
      op += SIZE_OF_LONG;
    } while (op < literalEnd);
    return literalEnd;
  }

  private static int hash(long value, int mask) {
    return (int) ((value * 889523592379L >>> 28) & mask);
  }

  /** The number of equal bytes at {@code start} and {@code match}, up to {@code limit}. */
  private static int count(byte[] input, final int start, int match, final int limit) {
    int n = Arrays.mismatch(input, start, limit, input, match, match + (limit - start));
    return n < 0 ? limit - start : n;
  }

  private static int emitLastLiteral(boolean firstLiteral, byte[] output, int op, byte[] input,
    int from, int length) {
    op = encodeLiteralLength(firstLiteral, output, op, length);
    System.arraycopy(input, from, output, op, length);
    op += length;
    // the stop command: a 0b0001_HMMM command with a match offset of zero
    output[op++] = (byte) 0b0001_0001;
    MEM.putShort(output, op, (short) 0);
    return op + SIZE_OF_SHORT;
  }

  private static int encodeLiteralLength(boolean firstLiteral, byte[] output, int op, int length) {
    if (firstLiteral && length < (0xFF - 17)) {
      output[op++] = (byte) (length + 17);
    } else if (length < 4) {
      // Up to three literals are encoded in the low two bits of the previous command's trailer,
      // a little-endian short that ends at the current position
      output[op - 2] = (byte) (output[op - 2] | length);
    } else {
      length -= 3;
      if (length > RUN_MASK) {
        output[op++] = 0;
        int remaining = length - RUN_MASK;
        while (remaining > 255) {
          output[op++] = 0;
          remaining -= 255;
        }
        output[op++] = (byte) remaining;
      } else {
        output[op++] = (byte) length;
      }
    }
    return op;
  }

  private static int emitCopy(byte[] output, int op, int matchOffset, int matchLength) {
    if (matchOffset > MAX_DISTANCE || matchOffset < 1) {
      throw new IllegalArgumentException("Unsupported copy offset: " + matchOffset);
    }

    // a short command for a short match at a short distance
    if (matchLength <= 8 && matchOffset <= 2048) {
      // 0bMMMP_PPLL 0bPPPP_PPPP, with the match length and offset minus one
      matchLength--;
      matchOffset--;
      output[op++] = (byte) ((matchLength << 5) | ((matchOffset & 0b111) << 2));
      output[op++] = (byte) (matchOffset >>> 3);
      return op;
    }

    // LZO encodes the match length minus two
    matchLength -= 2;
    if (matchOffset >= (1 << 15)) {
      // 0b0001_1MMM (0bMMMM_MMMM)* 0bPPPP_PPPP_PPPP_PPLL
      op = encodeMatchLength(output, op, matchLength, 0b0000_0111, 0b0001_1000);
    } else if (matchOffset > (1 << 14)) {
      // 0b0001_0MMM (0bMMMM_MMMM)* 0bPPPP_PPPP_PPPP_PPLL
      op = encodeMatchLength(output, op, matchLength, 0b0000_0111, 0b0001_0000);
    } else {
      // 0b001M_MMMM (0bMMMM_MMMM)* 0bPPPP_PPPP_PPPP_PPLL, with the offset minus one
      op = encodeMatchLength(output, op, matchLength, 0b0001_1111, 0b0010_0000);
      matchOffset--;
    }
    MEM.putShort(output, op, (short) (matchOffset << 2));
    return op + SIZE_OF_SHORT;
  }

  private static int encodeMatchLength(byte[] output, int op, int matchLength, int baseMatchLength,
    int command) {
    if (matchLength <= baseMatchLength) {
      output[op++] = (byte) (command | matchLength);
    } else {
      output[op++] = (byte) command;
      int remaining = matchLength - baseMatchLength;
      while (remaining > 510) {
        MEM.putShort(output, op, (short) 0);
        op += SIZE_OF_SHORT;
        remaining -= 510;
      }
      if (remaining > 255) {
        output[op++] = 0;
        remaining -= 255;
      }
      output[op++] = (byte) remaining;
    }
    return op;
  }
}
