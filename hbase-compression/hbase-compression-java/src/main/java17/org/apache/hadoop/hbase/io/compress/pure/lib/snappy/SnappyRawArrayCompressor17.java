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
   * Whether the search for a match starts with sixteen positions hashed from four eight byte loads,
   * a literal of up to 16 bytes is written with two eight byte moves, and the first eight bytes of
   * a match are compared in the main loop. By default on x86-64 only, where it is faster; on
   * aarch64 the loops are faster. The system property {@value Tier#SNAPPY_FAST_SEARCH_PROPERTY}
   * sets it either way, for testing and diagnosis. Both variants probe the same positions in the
   * same order and write the same bytes. Each variant is a method of its own,
   * {@link #compressBlock} and {@link #compressBlockFastSearch}, so that the JIT compiler compiles
   * the chosen one with no trace of the other.
   * <p>
   * Margins, with ip <= fastInputLimit = blockLimit - INPUT_MARGIN_BYTES wherever a search, a
   * literal or a copy starts:
   * <ul>
   * <li>The sixteen positions are searched only when ip + 16 <= fastInputLimit, so every one of
   * them, p <= ip + 15, meets the scalar loop's condition p + 1 <= fastInputLimit, and the loads
   * read up to ip + 19 <= blockLimit - 12.</li>
   * <li>A literal of L <= 16 bytes, from nextEmit = ip - L, is read up to nextEmit + 15 <= ip + 14
   * <= blockLimit - 1, and written up to its tag plus 16 bytes, at most 15 bytes past its encoding.
   * With W bytes written before the tag, W <= 5 + c + 2c / 61 + 3b as in {@link #compress0} for the
   * c bytes of input consumed before the literal, and a copy of at least 4 bytes after it, c + L +
   * 4 <= n, so the moves end at W + 17 <= 22 + c + 2c / 61 + 3c / 65536 < 32 + n + n / 6.</li>
   * <li>The first compare of a copy reads ip + 4 to ip + 11 <= blockLimit - 4, and its candidate is
   * before ip; it finds what {@code count} finds, since {@code count} compares eight bytes at ip +
   * 4 too when ip + 4 < blockLimit - 7.</li>
   * </ul>
   */
  private static final boolean FAST_SEARCH =
    Tier.booleanProperty(Tier.SNAPPY_FAST_SEARCH_PROPERTY, Tier.isX86_64());

  /**
   * Without {@link #FAST_SEARCH}, blocks of at least this many bytes are compressed by
   * {@link #compressBlockInlineCompare} (or {@link #compressBlockFullTable}, which differs only in
   * its constant hash shift), smaller ones by {@link #compressBlock}. The inline compare is faster
   * on HFile blocks and cell blocks; on the small inputs of WAL value compression the loop of
   * {@code count} is faster.
   */
  private static final int INLINE_COMPARE_MIN_LENGTH = 1024;

  /**
   * Without {@link #FAST_SEARCH}, blocks of more than this many bytes, whose hash table has the
   * full {@link SnappyRawCompressor#MAX_HASH_TABLE_SIZE} entries, are compressed by
   * {@link #compressBlockFullTable}.
   */
  private static final int FULL_TABLE_MIN_LENGTH = SnappyRawCompressor.MAX_HASH_TABLE_SIZE / 2;

  /** The hash shift for a table of {@link SnappyRawCompressor#MAX_HASH_TABLE_SIZE} entries. */
  private static final int FULL_TABLE_SHIFT =
    32 - Integer.numberOfTrailingZeros(SnappyRawCompressor.MAX_HASH_TABLE_SIZE);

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

  /**
   * The body of {@link #compress}; see {@link Tier} for why it is static. A copy of up to 64 bytes
   * is written with one store: a two byte store for the two byte encoding (length 4 to 11, offset
   * under 2048), else a four byte store for the three byte encoding, whose fourth byte the next
   * item overwrites, if there is one.
   * <p>
   * The four byte store writes one byte past the copy's encoding, which stays within the output
   * that this method requires, {@code maxCompressedLength(n) = 32 + n + n / 6} bytes for n bytes of
   * input. Within a block every literal run is followed by a copy, and a copy of m >= 4 bytes
   * encodes in at most m - 1 bytes, which pays for the tag byte of the run. A run of more than 60
   * bytes costs at most two bytes more (its length bytes, as a block holds at most 2^16 bytes), and
   * the last run of a block, which no copy follows, at most three. So with c bytes of input
   * consumed before a copy, over b finished blocks, at most 5 + c + 2c / 61 + 3b + 1 bytes have
   * been written (5 for the varint header, 1 for the unpaid tag of the run before the copy), b <= c
   * / 65536, and the store ends at most 4 bytes later. With the m >= 4 bytes of the copy still to
   * consume, c + 4 <= n, and 10 + c + 2c / 61 + 3c / 65536 < 32 + n + n / 6.
   */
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
      op = FAST_SEARCH ? compressBlockFastSearch(input, blockStart, blockLimit, output, op, table)
        : blockLimit - blockStart > FULL_TABLE_MIN_LENGTH
          ? compressBlockFullTable(input, blockStart, blockLimit, output, op, table)
        : blockLimit - blockStart >= INLINE_COMPARE_MIN_LENGTH
          ? compressBlockInlineCompare(input, blockStart, blockLimit, output, op, table)
        : compressBlock(input, blockStart, blockLimit, output, op, table);
      blockStart = blockLimit;
    }
    return op - outputOffset;
  }

  /** Compresses one block of at most 64 KiB, starting at {@code op}, and returns the end. */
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
      ip += 1;
      search: {
        for (; ip + (skip >>> 5) <= fastInputLimit; ip += ((skip++) >>> 5)) {
          int currentInt = MEM.getInt(input, ip);
          int hash = SnappyRawCompressor.hashBytes(currentInt, shift);
          candidate = blockStart + (table[hash] & 0xFFFF);
          table[hash] = (short) (ip - blockStart);
          if (currentInt == MEM.getInt(input, candidate)) {
            break search;
          }
        }
        // No match before the end of the block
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
        if (matched <= 64) {
          if (matched < 12 && offset < 2048) {
            // tag 0bOOOL_LL01 (length - 4, offset bits 8 to 10), then offset bits 0 to 7
            MEM.putShort(output, op,
              (short) ((COPY_1_BYTE_OFFSET + ((matched - 4) << 2) + ((offset >>> 8) << 5))
                | ((offset & 0xFF) << 8)));
            op += 2;
          } else {
            // tag 0bLLLL_LL10 (length - 1), then the offset in two bytes, and one byte that what
            // follows, if anything, overwrites; see compress0 for the margin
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

  /**
   * {@link #compressBlock} with the first eight bytes of a match compared in the main loop, for
   * blocks of at least {@link #INLINE_COMPARE_MIN_LENGTH} bytes: the same steps, which find the
   * same matches and write the same bytes. The compare reads ip + 4 to ip + 11 <= blockLimit - 4,
   * as ip < fastInputLimit = blockLimit - INPUT_MARGIN_BYTES wherever a copy starts, and its
   * candidate is before ip; it finds what {@code count} finds, since {@code count} compares eight
   * bytes at ip + 4 too when ip + 4 < blockLimit - 7.
   */
  private static int compressBlockInlineCompare(byte[] input, final int blockStart,
    final int blockLimit, byte[] output, int op, short[] table) {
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
      ip += 1;
      search: {
        for (; ip + (skip >>> 5) <= fastInputLimit; ip += ((skip++) >>> 5)) {
          int currentInt = MEM.getInt(input, ip);
          int hash = SnappyRawCompressor.hashBytes(currentInt, shift);
          candidate = blockStart + (table[hash] & 0xFFFF);
          table[hash] = (short) (ip - blockStart);
          if (currentInt == MEM.getInt(input, candidate)) {
            break search;
          }
        }
        // No match before the end of the block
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
        int matched;
        long diff = MEM.getLong(input, candidate + 4) ^ MEM.getLong(input, ip + 4);
        matched = diff != 0
          ? 4 + (Long.numberOfTrailingZeros(diff) >> 3)
          : 12 + count(input, ip + 12, candidate + 12, blockLimit);
        int offset = ip - candidate;
        if (matched <= 64) {
          if (matched < 12 && offset < 2048) {
            // tag 0bOOOL_LL01 (length - 4, offset bits 8 to 10), then offset bits 0 to 7
            MEM.putShort(output, op,
              (short) ((COPY_1_BYTE_OFFSET + ((matched - 4) << 2) + ((offset >>> 8) << 5))
                | ((offset & 0xFF) << 8)));
            op += 2;
          } else {
            // tag 0bLLLL_LL10 (length - 1), then the offset in two bytes, and one byte that what
            // follows, if anything, overwrites; see compress0 for the margin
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

  /**
   * {@link #compressBlockInlineCompare} for blocks of more than {@link #FULL_TABLE_MIN_LENGTH}
   * bytes, whose hash table has {@link SnappyRawCompressor#MAX_HASH_TABLE_SIZE} entries: the same
   * steps with the hash shift a constant, which finds the same matches and writes the same bytes.
   */
  private static int compressBlockFullTable(byte[] input, final int blockStart,
    final int blockLimit, byte[] output, int op, short[] table) {
    Arrays.fill(table, 0, SnappyRawCompressor.MAX_HASH_TABLE_SIZE, (short) 0);

    // Bytes in [nextEmit, ip) will be emitted as literal bytes
    int nextEmit = blockStart;
    int ip = blockStart;
    final int fastInputLimit = blockLimit - INPUT_MARGIN_BYTES;
    while (ip <= fastInputLimit) {
      // Step 1: look for a four byte match, looking at fewer positions the longer none is found
      int skip = 32;
      int candidate = 0;
      ip += 1;
      search: {
        for (; ip + (skip >>> 5) <= fastInputLimit; ip += ((skip++) >>> 5)) {
          int currentInt = MEM.getInt(input, ip);
          int hash = SnappyRawCompressor.hashBytes(currentInt, FULL_TABLE_SHIFT);
          candidate = blockStart + (table[hash] & 0xFFFF);
          table[hash] = (short) (ip - blockStart);
          if (currentInt == MEM.getInt(input, candidate)) {
            break search;
          }
        }
        // No match before the end of the block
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
        int matched;
        long diff = MEM.getLong(input, candidate + 4) ^ MEM.getLong(input, ip + 4);
        matched = diff != 0
          ? 4 + (Long.numberOfTrailingZeros(diff) >> 3)
          : 12 + count(input, ip + 12, candidate + 12, blockLimit);
        int offset = ip - candidate;
        if (matched <= 64) {
          if (matched < 12 && offset < 2048) {
            // tag 0bOOOL_LL01 (length - 4, offset bits 8 to 10), then offset bits 0 to 7
            MEM.putShort(output, op,
              (short) ((COPY_1_BYTE_OFFSET + ((matched - 4) << 2) + ((offset >>> 8) << 5))
                | ((offset & 0xFF) << 8)));
            op += 2;
          } else {
            // tag 0bLLLL_LL10 (length - 1), then the offset in two bytes, and one byte that what
            // follows, if anything, overwrites; see compress0 for the margin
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
        int prevHash = SnappyRawCompressor.hashBytes(prevInt, FULL_TABLE_SHIFT);
        table[prevHash] = (short) (ip - blockStart - 1);
        int curHash = SnappyRawCompressor.hashBytes(inputBytes, FULL_TABLE_SHIFT);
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

  /**
   * {@link #compressBlock} with {@link #FAST_SEARCH}: the same steps, with the search started from
   * eight byte loads, short literals moved without a loop and the first compare of a copy inline.
   */
  private static int compressBlockFastSearch(byte[] input, final int blockStart,
    final int blockLimit, byte[] output, int op, short[] table) {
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
      ip += 1;
      search: {
        if (ip + 16 <= fastInputLimit) {
          // The first sixteen positions, which the loop below would probe one by one (skip >>> 5
          // stays 1 for 32 probes), with the four byte values taken from eight byte loads
          for (int j = 0; j < 16; j += 4) {
            long data = MEM.getLong(input, ip + j);
            for (int k = 0; k < 4; k++) {
              int currentInt = (int) data;
              int hash = SnappyRawCompressor.hashBytes(currentInt, shift);
              candidate = blockStart + (table[hash] & 0xFFFF);
              table[hash] = (short) (ip + j + k - blockStart);
              if (currentInt == MEM.getInt(input, candidate)) {
                ip += j + k;
                break search;
              }
              data >>>= 8;
            }
          }
          ip += 16;
          skip += 16;
        }
        for (; ip + (skip >>> 5) <= fastInputLimit; ip += ((skip++) >>> 5)) {
          int currentInt = MEM.getInt(input, ip);
          int hash = SnappyRawCompressor.hashBytes(currentInt, shift);
          candidate = blockStart + (table[hash] & 0xFFFF);
          table[hash] = (short) (ip - blockStart);
          if (currentInt == MEM.getInt(input, candidate)) {
            break search;
          }
        }
        // No match before the end of the block
        break;
      }

      // Step 2: emit the bytes before the match as a literal. The copy may move up to seven bytes
      // more than the literal on both sides: the input has INPUT_MARGIN_BYTES left, and the output
      // has the spare room of maxCompressedLength.
      int literalLength = ip - nextEmit;
      if (literalLength <= 16) {
        // One tag byte, then the literal in two eight byte moves; see FAST_SEARCH for the margins
        output[op] = (byte) ((literalLength - 1) << 2);
        MEM.putLong(output, op + 1, MEM.getLong(input, nextEmit));
        MEM.putLong(output, op + 9, MEM.getLong(input, nextEmit + 8));
        op += 1 + literalLength;
      } else {
        op = emitLiteralLength(output, op, literalLength);
        int literalEnd = op + literalLength;
        int from = nextEmit;
        do {
          MEM.putLong(output, op, MEM.getLong(input, from));
          from += 8;
          op += 8;
        } while (op < literalEnd);
        op = literalEnd;
      }

      // Step 3: emit copies for as long as the bytes after a copy match again
      int inputBytes;
      do {
        int matched;
        long diff = MEM.getLong(input, candidate + 4) ^ MEM.getLong(input, ip + 4);
        matched = diff != 0
          ? 4 + (Long.numberOfTrailingZeros(diff) >> 3)
          : 12 + count(input, ip + 12, candidate + 12, blockLimit);
        int offset = ip - candidate;
        if (matched <= 64) {
          if (matched < 12 && offset < 2048) {
            // tag 0bOOOL_LL01 (length - 4, offset bits 8 to 10), then offset bits 0 to 7
            MEM.putShort(output, op,
              (short) ((COPY_1_BYTE_OFFSET + ((matched - 4) << 2) + ((offset >>> 8) << 5))
                | ((offset & 0xFF) << 8)));
            op += 2;
          } else {
            // tag 0bLLLL_LL10 (length - 1), then the offset in two bytes, and one byte that what
            // follows, if anything, overwrites; see compress0 for the margin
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
