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

import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * LZ4 block encoder specialized for byte arrays.
 * <p>
 * It produces exactly the same output as {@link Lz4RawCompressor}, which serves every kind of
 * memory, but addresses memory with int indexes into the arrays, so the JIT compiles plain array
 * accesses with no dispatch on the kind of memory. See {@link Lz4RawCompressor} for the algorithm.
 * <p>
 * This is the tier 17 implementation of {@link Lz4RawArrayCompressor}.
 */
@InterfaceAudience.Private
class Lz4RawArrayCompressor17 implements Lz4RawArrayCompressor {

  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  private static final int MAX_INPUT_SIZE = 0x7E000000;
  private static final int COPY_LENGTH = 8;
  private static final int MATCH_FIND_LIMIT = COPY_LENGTH + MIN_MATCH;
  private static final int MIN_LENGTH = MATCH_FIND_LIMIT + 1;
  private static final int ML_BITS = 4;
  private static final int ML_MASK = (1 << ML_BITS) - 1;
  private static final int RUN_BITS = 8 - ML_BITS;
  private static final int RUN_MASK = (1 << RUN_BITS) - 1;
  private static final int MAX_DISTANCE = (1 << 16) - 1;
  private static final int SKIP_TRIGGER = 6;

  /**
   * Whether the bytes at a position are taken from the eight byte load already made for its hash:
   * in the search, the four bytes compared with the candidate come from the load that hashed the
   * position; after a match, the load at the position two back, which is hashed into the table,
   * also gives the hash and the four bytes of the position after the match, shifted down by two
   * bytes (the hash reads only the low five bytes of the value). No load is made that the other
   * variant does not make, so the margins are the same. By default on aarch64, and on x86-64 when
   * the selected tier is 21, where it is faster; on x86-64 at tier 17 it is not. The tier 21 class
   * shares this field, so the choice follows the selected tier, not the class. The system property
   * {@value Tier#LZ4_CARRY_WINDOW_PROPERTY} sets it either way, for testing and diagnosis. Both
   * variants find the same candidates and write the same bytes. Each variant is a method of its
   * own, {@link #compress0} and {@link #compressCarryWindow}, so that the JIT compiler compiles the
   * chosen one with no trace of the other.
   */
  private static final boolean CARRY_WINDOW =
    Tier.booleanProperty(Tier.LZ4_CARRY_WINDOW_PROPERTY, !Tier.isX86_64() || Tier.selected() >= 21);

  /**
   * Compresses {@code input[inputOffset, inputOffset + inputLength)} into {@code output} from
   * {@code outputOffset}, and returns the compressed length. The caller has checked that both
   * ranges lie within their arrays.
   */
  @Override
  public int compress(final byte[] input, final int inputOffset, final int inputLength,
    final byte[] output, final int outputOffset, final int maxOutputLength, final int[] table) {
    return CARRY_WINDOW
      ? compressCarryWindow(input, inputOffset, inputLength, output, outputOffset, maxOutputLength,
        table)
      : compress0(input, inputOffset, inputLength, output, outputOffset, maxOutputLength, table);
  }

  /** The body of {@link #compress}; see {@link Tier} for why it is static. */
  private static int compress0(final byte[] input, final int inputOffset, final int inputLength,
    final byte[] output, final int outputOffset, final int maxOutputLength, final int[] table) {
    int tableSize = Lz4RawCompressor.computeTableSize(inputLength);
    // entries hold input indexes, all starting at the start of the input
    Arrays.fill(table, 0, tableSize, inputOffset);
    int mask = tableSize - 1;

    if (inputLength > MAX_INPUT_SIZE) {
      throw new IllegalArgumentException("Max input length exceeded");
    }
    if (maxOutputLength < Lz4RawCompressor.maxCompressedLength(inputLength)) {
      throw new IllegalArgumentException("Max output length must be larger than "
        + Lz4RawCompressor.maxCompressedLength(inputLength));
    }

    int ip = inputOffset;
    int op = outputOffset;
    final int inputLimit = inputOffset + inputLength;
    final int matchFindLimit = inputLimit - MATCH_FIND_LIMIT;
    final int matchLimit = inputLimit - LAST_LITERAL_SIZE;

    if (inputLength < MIN_LENGTH) {
      return emitLastLiteral(output, op, input, ip, inputLimit - ip) - outputOffset;
    }

    int anchor = ip;
    table[hash(MEM.getLong(input, ip), mask)] = ip;
    ip++;
    int nextHash = hash(MEM.getLong(input, ip), mask);

    while (true) {
      int next = ip;
      int findMatchAttempts = 1 << SKIP_TRIGGER;
      int step = 1;

      // find a four byte match, looking at fewer positions the longer none is found
      int match;
      do {
        int hash = nextHash;
        ip = next;
        next += step;
        step = (findMatchAttempts++) >>> SKIP_TRIGGER;
        if (next > matchFindLimit) {
          return emitLastLiteral(output, op, input, anchor, inputLimit - anchor) - outputOffset;
        }
        match = table[hash];
        nextHash = hash(MEM.getLong(input, next), mask);
        table[hash] = ip;
      } while (MEM.getInt(input, match) != MEM.getInt(input, ip) || match + MAX_DISTANCE < ip);

      // extend the match backwards
      while (ip > anchor && match > inputOffset && input[ip - 1] == input[match - 1]) {
        --ip;
        --match;
      }

      // literals; the output has room for whole eight byte moves after them
      int literalLength = ip - anchor;
      int token = op;
      op = encodeRunLength(output, op, literalLength);
      int literalEnd = op + literalLength;
      int from = anchor;
      do {
        MEM.putLong(output, op, MEM.getLong(input, from));
        from += 8;
        op += 8;
      } while (op < literalEnd);
      op = literalEnd;

      while (true) {
        // match
        int matchLength = count(input, ip + MIN_MATCH, matchLimit, match + MIN_MATCH);
        op = emitMatch(output, op, token, (short) (ip - match), matchLength);
        ip += matchLength + MIN_MATCH;
        anchor = ip;
        if (ip > matchFindLimit) {
          return emitLastLiteral(output, op, input, anchor, inputLimit - anchor) - outputOffset;
        }

        int position = ip - 2;
        table[hash(MEM.getLong(input, position), mask)] = position;

        // test the next position for an immediate match
        int hash = hash(MEM.getLong(input, ip), mask);
        match = table[hash];
        table[hash] = ip;
        if (match + MAX_DISTANCE < ip || MEM.getInt(input, match) != MEM.getInt(input, ip)) {
          ip++;
          nextHash = hash(MEM.getLong(input, ip), mask);
          break;
        }
        // another match with no literals before it
        token = op++;
        output[token] = 0;
      }
    }
  }

  /**
   * The body of {@link #compress} with {@link #CARRY_WINDOW}: the same steps as {@link #compress0},
   * with the bytes at a position taken from the load made for its hash.
   */
  private static int compressCarryWindow(final byte[] input, final int inputOffset,
    final int inputLength, final byte[] output, final int outputOffset, final int maxOutputLength,
    final int[] table) {
    int tableSize = Lz4RawCompressor.computeTableSize(inputLength);
    // entries hold input indexes, all starting at the start of the input
    Arrays.fill(table, 0, tableSize, inputOffset);
    int mask = tableSize - 1;

    if (inputLength > MAX_INPUT_SIZE) {
      throw new IllegalArgumentException("Max input length exceeded");
    }
    if (maxOutputLength < Lz4RawCompressor.maxCompressedLength(inputLength)) {
      throw new IllegalArgumentException("Max output length must be larger than "
        + Lz4RawCompressor.maxCompressedLength(inputLength));
    }

    int ip = inputOffset;
    int op = outputOffset;
    final int inputLimit = inputOffset + inputLength;
    final int matchFindLimit = inputLimit - MATCH_FIND_LIMIT;
    final int matchLimit = inputLimit - LAST_LITERAL_SIZE;

    if (inputLength < MIN_LENGTH) {
      return emitLastLiteral(output, op, input, ip, inputLimit - ip) - outputOffset;
    }

    int anchor = ip;
    table[hash(MEM.getLong(input, ip), mask)] = ip;
    ip++;
    long nextValue = MEM.getLong(input, ip);
    int nextHash = hash(nextValue, mask);

    while (true) {
      int next = ip;
      int findMatchAttempts = 1 << SKIP_TRIGGER;
      int step = 1;

      // find a four byte match, looking at fewer positions the longer none is found
      int match;
      int value;
      do {
        int hash = nextHash;
        value = (int) nextValue;
        ip = next;
        next += step;
        step = (findMatchAttempts++) >>> SKIP_TRIGGER;
        if (next > matchFindLimit) {
          return emitLastLiteral(output, op, input, anchor, inputLimit - anchor) - outputOffset;
        }
        match = table[hash];
        nextValue = MEM.getLong(input, next);
        nextHash = hash(nextValue, mask);
        table[hash] = ip;
      } while (MEM.getInt(input, match) != value || match + MAX_DISTANCE < ip);

      // extend the match backwards
      while (ip > anchor && match > inputOffset && input[ip - 1] == input[match - 1]) {
        --ip;
        --match;
      }

      // literals; the output has room for whole eight byte moves after them
      int literalLength = ip - anchor;
      int token = op;
      op = encodeRunLength(output, op, literalLength);
      int literalEnd = op + literalLength;
      int from = anchor;
      do {
        MEM.putLong(output, op, MEM.getLong(input, from));
        from += 8;
        op += 8;
      } while (op < literalEnd);
      op = literalEnd;

      while (true) {
        // match
        int matchLength = count(input, ip + MIN_MATCH, matchLimit, match + MIN_MATCH);
        op = emitMatch(output, op, token, (short) (ip - match), matchLength);
        ip += matchLength + MIN_MATCH;
        anchor = ip;
        if (ip > matchFindLimit) {
          return emitLastLiteral(output, op, input, anchor, inputLimit - anchor) - outputOffset;
        }

        int position = ip - 2;
        long window = MEM.getLong(input, position);
        table[hash(window, mask)] = position;

        // test the next position for an immediate match; the hash reads the low five bytes
        window >>>= 16;
        int hash = hash(window, mask);
        match = table[hash];
        table[hash] = ip;
        if (match + MAX_DISTANCE < ip || MEM.getInt(input, match) != (int) window) {
          ip++;
          nextValue = MEM.getLong(input, ip);
          nextHash = hash(nextValue, mask);
          break;
        }
        // another match with no literals before it
        token = op++;
        output[token] = 0;
      }
    }
  }

  private static int hash(long value, int mask) {
    return (int) ((value * 889523592379L >>> 28) & mask);
  }

  private static int emitMatch(byte[] output, int op, int token, short offset, int matchLength) {
    MEM.putShort(output, op, offset);
    op += 2;
    if (matchLength >= ML_MASK) {
      output[token] = (byte) (output[token] | ML_MASK);
      int remaining = matchLength - ML_MASK;
      while (remaining >= 510) {
        MEM.putShort(output, op, (short) 0xFFFF);
        op += 2;
        remaining -= 510;
      }
      if (remaining >= 255) {
        output[op++] = (byte) 255;
        remaining -= 255;
      }
      output[op++] = (byte) remaining;
    } else {
      output[token] = (byte) (output[token] | matchLength);
    }
    return op;
  }

  /** The number of equal bytes at {@code start} and {@code match}, up to {@code limit}. */
  private static int count(byte[] input, final int start, final int limit, final int match) {
    int ip = start;
    int mp = match;
    int remaining = limit - start;
    int count = 0;
    while (count < remaining - 7) {
      long diff = MEM.getLong(input, mp) ^ MEM.getLong(input, ip);
      if (diff != 0) {
        return count + (Long.numberOfTrailingZeros(diff) >> 3);
      }
      count += 8;
      ip += 8;
      mp += 8;
    }
    while (count < remaining && input[mp] == input[ip]) {
      count++;
      mp++;
      ip++;
    }
    return count;
  }

  private static int emitLastLiteral(byte[] output, int op, byte[] input, int from, int length) {
    op = encodeRunLength(output, op, length);
    System.arraycopy(input, from, output, op, length);
    return op + length;
  }

  private static int encodeRunLength(byte[] output, int op, int length) {
    if (length >= RUN_MASK) {
      output[op++] = (byte) (RUN_MASK << ML_BITS);
      int remaining = length - RUN_MASK;
      while (remaining >= 255) {
        output[op++] = (byte) 255;
        remaining -= 255;
      }
      output[op++] = (byte) remaining;
    } else {
      output[op++] = (byte) (length << ML_BITS);
    }
    return op;
  }
}
