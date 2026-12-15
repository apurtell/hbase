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
package org.apache.hadoop.hbase.io.compress.pure.lib.snappy;

import static org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyConstants.COPY_1_BYTE_OFFSET;
import static org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyConstants.COPY_2_BYTE_OFFSET;

import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Snappy block encoder specialized for byte arrays.
 * <p>
 * It produces exactly the same output as {@link SnappyRawCompressor}, which serves every kind of
 * memory, but addresses memory with int indexes into the arrays, so the JIT compiles plain array
 * accesses with no dispatch on the kind of memory. See {@link SnappyRawCompressor} for the
 * algorithm.
 * <p>
 * This is the tier 17 implementation of {@link SnappyRawArrayCompressor}.
 */
@InterfaceAudience.Private
class SnappyRawArrayCompressor17 implements SnappyRawArrayCompressor {

  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  private static final int BLOCK_SIZE = 1 << 16;
  private static final int INPUT_MARGIN_BYTES = 15;

  /**
   * Whether a copy of up to 64 bytes is written with one store: a two byte store for the two byte
   * encoding (length 4 to 11, offset under 2048), else a four byte store for the three byte
   * encoding, whose fourth byte the next item overwrites, if there is one. By default on every
   * platform. The system property {@value Tier#SNAPPY_COPY_STORES_PROPERTY} sets it either way, for
   * testing and diagnosis. Both variants write the same bytes.
   * <p>
   * The four byte store writes one byte past the copy's encoding, which stays within the output
   * that {@link #compress0} requires, {@code maxCompressedLength(n) = 32 + n + n / 6} bytes for n
   * bytes of input. Within a block every literal run is followed by a copy, and a copy of m >= 4
   * bytes encodes in at most m - 1 bytes, which pays for the tag byte of the run. A run of more
   * than 60 bytes costs at most two bytes more (its length bytes, as a block holds at most 2^16
   * bytes), and the last run of a block, which no copy follows, at most three. So with c bytes of
   * input consumed before a copy, over b finished blocks, at most 5 + c + 2c / 61 + 3b + 1 bytes
   * have been written (5 for the varint header, 1 for the unpaid tag of the run before the copy), b
   * <= c / 65536, and the store ends at most 4 bytes later. With the m >= 4 bytes of the copy still
   * to consume, c + 4 <= n, and 10 + c + 2c / 61 + 3c / 65536 < 32 + n + n / 6.
   */
  private static final boolean COPY_STORES =
    Tier.booleanProperty(Tier.SNAPPY_COPY_STORES_PROPERTY, true);

  /**
   * Compresses {@code input[inputOffset, inputLimit)} into {@code output} from
   * {@code outputOffset}, and returns the compressed length. The caller has checked that both
   * ranges lie within their arrays.
   */
  @Override
  public int compress(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit, short[] table) {
    return compress0(input, inputOffset, inputLimit, output, outputOffset, outputLimit, table);
  }

  /** The body of {@link #compress}; see {@link Tier} for why it is static. */
  private static int compress0(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit, short[] table) {
    // The encoder writes without checking against the end of the output, relying on this
    int maxCompressedLength = SnappyRawCompressor.maxCompressedLength(inputLimit - inputOffset);
    if (outputLimit - outputOffset < maxCompressedLength) {
      throw new IllegalArgumentException(
        "Output buffer must be at least " + maxCompressedLength + " bytes");
    }

    int op = writeUncompressedLength(output, outputOffset, inputLimit - inputOffset);

    int blockStart = inputOffset;
    while (blockStart < inputLimit) {
      final int blockLimit = blockStart + Math.min(BLOCK_SIZE, inputLimit - blockStart);
      op = compressBlock(input, blockStart, blockLimit, output, op, table);
      blockStart = blockLimit;
    }
    return op - outputOffset;
  }

  private static int compressBlock(byte[] input, final int blockStart, final int blockLimit,
    byte[] output, int op, short[] table) {
    int hashTableSize = SnappyRawCompressor.getHashTableSize(blockLimit - blockStart);
    Arrays.fill(table, 0, hashTableSize, (short) 0);
    final int shift = 32 - Integer.numberOfTrailingZeros(hashTableSize);

    // Bytes in [nextEmit, ip) will be emitted as literal bytes
    int nextEmit = blockStart;
    int ip = blockStart;
    final int fastInputLimit = blockLimit - INPUT_MARGIN_BYTES;
    while (ip <= fastInputLimit) {
      // Step 1: look for a four byte match, looking at fewer positions the longer none is found
      int skip = 32;
      int candidate = 0;
      for (ip += 1; ip + (skip >>> 5) <= fastInputLimit; ip += ((skip++) >>> 5)) {
        int currentInt = MEM.getInt(input, ip);
        int hash = SnappyRawCompressor.hashBytes(currentInt, shift);
        candidate = blockStart + (table[hash] & 0xFFFF);
        table[hash] = (short) (ip - blockStart);
        if (currentInt == MEM.getInt(input, candidate)) {
          break;
        }
      }
      if (ip + (skip >>> 5) > fastInputLimit) {
        break;
      }

      // Step 2: emit the bytes before the match as a literal. The copy may move up to seven bytes
      // more than the literal on both sides: the input has INPUT_MARGIN_BYTES left, and the output
      // has the spare room of maxCompressedLength.
      int literalLength = ip - nextEmit;
      op = emitLiteralLength(output, op, literalLength);
      int literalEnd = op + literalLength;
      int from = nextEmit;
      do {
        MEM.putLong(output, op, MEM.getLong(input, from));
        from += 8;
        op += 8;
      } while (op < literalEnd);
      op = literalEnd;

      // Step 3: emit copies for as long as the bytes after a copy match again
      int inputBytes;
      do {
        int matched = 4 + count(input, ip + 4, candidate + 4, blockLimit);
        int offset = ip - candidate;
        if (COPY_STORES && matched <= 64) {
          if (matched < 12 && offset < 2048) {
            // tag 0bOOOL_LL01 (length - 4, offset bits 8 to 10), then offset bits 0 to 7
            MEM.putShort(output, op,
              (short) ((COPY_1_BYTE_OFFSET + ((matched - 4) << 2) + ((offset >>> 8) << 5))
                | ((offset & 0xFF) << 8)));
            op += 2;
          } else {
            // tag 0bLLLL_LL10 (length - 1), then the offset in two bytes, and one byte that what
            // follows, if anything, overwrites; see COPY_STORES for the margin
            MEM.putInt(output, op, (COPY_2_BYTE_OFFSET + ((matched - 1) << 2)) | (offset << 8));
            op += 3;
          }
        } else {
          op = emitCopy(output, op, offset, matched);
        }
        ip += matched;
        if (ip >= fastInputLimit) {
          break;
        }
        // Improve compression by also hashing the position before the current one
        long longValue = MEM.getLong(input, ip - 1);
        int prevInt = (int) longValue;
        inputBytes = (int) (longValue >>> 8);
        table[SnappyRawCompressor.hashBytes(prevInt, shift)] = (short) (ip - blockStart - 1);
        int curHash = SnappyRawCompressor.hashBytes(inputBytes, shift);
        candidate = blockStart + (table[curHash] & 0xFFFF);
        table[curHash] = (short) (ip - blockStart);
      } while (inputBytes == MEM.getInt(input, candidate));
      nextEmit = ip;
    }

    // Emit the remaining bytes as a literal
    if (nextEmit < blockLimit) {
      int literalLength = blockLimit - nextEmit;
      op = emitLiteralLength(output, op, literalLength);
      System.arraycopy(input, nextEmit, output, op, literalLength);
      op += literalLength;
    }
    return op;
  }

  /** The number of equal bytes at {@code start} and {@code matchStart}, up to {@code limit}. */
  private static int count(byte[] input, final int start, int matchStart, int limit) {
    int current = start;
    while (current < limit - 7) {
      long diff = MEM.getLong(input, matchStart) ^ MEM.getLong(input, current);
      if (diff != 0) {
        return current + (Long.numberOfTrailingZeros(diff) >> 3) - start;
      }
      current += 8;
      matchStart += 8;
    }
    if (current < limit - 3 && MEM.getInt(input, matchStart) == MEM.getInt(input, current)) {
      current += 4;
      matchStart += 4;
    }
    if (current < limit - 1 && MEM.getShort(input, matchStart) == MEM.getShort(input, current)) {
      current += 2;
      matchStart += 2;
    }
    if (current < limit && input[matchStart] == input[current]) {
      ++current;
    }
    return current - start;
  }

  private static int emitLiteralLength(byte[] output, int op, int literalLength) {
    int n = literalLength - 1; // Zero-length literals are disallowed
    if (n < 60) {
      output[op++] = (byte) (n << 2);
    } else {
      int bytes;
      if (n < (1 << 8)) {
        output[op++] = (byte) (59 + 1 << 2);
        bytes = 1;
      } else if (n < (1 << 16)) {
        output[op++] = (byte) (59 + 2 << 2);
        bytes = 2;
      } else if (n < (1 << 24)) {
        output[op++] = (byte) (59 + 3 << 2);
        bytes = 3;
      } else {
        output[op++] = (byte) (59 + 4 << 2);
        bytes = 4;
      }
      // Little-endian, so the bytes past the length are written but not counted
      MEM.putInt(output, op, n);
      op += bytes;
    }
    return op;
  }

  private static int emitCopy(byte[] output, int op, int offset, int matchLength) {
    // Emit 64 byte copies but make sure to keep at least four bytes reserved
    while (matchLength >= 68) {
      output[op] = (byte) (COPY_2_BYTE_OFFSET + ((64 - 1) << 2));
      MEM.putShort(output, op + 1, (short) offset);
      op += 3;
      matchLength -= 64;
    }
    // Emit an extra 60 byte copy if there is too much data to fit in one copy
    if (matchLength > 64) {
      output[op] = (byte) (COPY_2_BYTE_OFFSET + ((60 - 1) << 2));
      MEM.putShort(output, op + 1, (short) offset);
      op += 3;
      matchLength -= 60;
    }
    // Emit the remainder
    if ((matchLength < 12) && (offset < 2048)) {
      output[op] = (byte) (COPY_1_BYTE_OFFSET + ((matchLength - 4) << 2) + ((offset >>> 8) << 5));
      output[op + 1] = (byte) offset;
      op += 2;
    } else {
      output[op] = (byte) (COPY_2_BYTE_OFFSET + ((matchLength - 1) << 2));
      MEM.putShort(output, op + 1, (short) offset);
      op += 3;
    }
    return op;
  }

  /** Writes the uncompressed length as a little-endian base 128 varint. */
  private static int writeUncompressedLength(byte[] output, int op, int length) {
    while ((length & ~0x7F) != 0) {
      output[op++] = (byte) (length | 0x80);
      length >>>= 7;
    }
    output[op++] = (byte) length;
    return op;
  }
}
