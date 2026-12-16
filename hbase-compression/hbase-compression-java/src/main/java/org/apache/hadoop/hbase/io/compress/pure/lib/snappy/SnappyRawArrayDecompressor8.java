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

import java.nio.ByteOrder;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.hadoop.hbase.unsafe.HBasePlatformDependent;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Snappy block decoder specialized for byte arrays.
 * <p>
 * It decodes the same format as {@link SnappyRawDecompressor}, which serves every kind of memory,
 * and accepts and rejects the same inputs, but addresses memory with int indexes into the arrays,
 * so the JIT compiles plain array accesses with no dispatch on the kind of memory.
 * <p>
 * Copies are made eight bytes at a time. Short literals and copies, which are most of the elements
 * of typical data, are copied with two unconditional eight byte moves when at least {@link #SLOP}
 * bytes of input and output remain, so their common case needs no loop. A copy may write past its
 * own end, but never past the end of the decoded data recorded in the block header, and never reads
 * input past the end of the block; elements close to either end take a careful, exact path.
 * <p>
 * Format validation: every element is checked against the remaining input and output before it is
 * copied, and every copy offset against the data decoded so far. Malformed input is rejected with
 * {@link MalformedInputException}; a recorded length larger than the output is rejected with
 * {@link IllegalArgumentException}, as by {@link SnappyRawDecompressor}.
 * <p>
 * Multi-byte values are read and written with this class's own accessors, not those of
 * {@link MemoryAccess}: they check the bounds of the array with one comparison per access instead
 * of two, which measured markedly faster for this kernel, whose common elements are straight-line
 * eight byte moves. The shared accessors keep their two comparisons, which the JIT can remove from
 * the counted copy loops of other kernels.
 * <p>
 * This is the tier 8 implementation of {@link SnappyRawArrayDecompressor}.
 */
@InterfaceAudience.Private
final class SnappyRawArrayDecompressor8 implements SnappyRawArrayDecompressor {

  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  /**
   * Whether the accessors below use {@code sun.misc.Unsafe} directly: when it is available with
   * unaligned access on a little-endian platform. Otherwise they delegate to {@link #MEM}.
   */
  private static final boolean UNSAFE = HBasePlatformDependent.isUnsafeAvailable()
    && HBasePlatformDependent.unaligned() && ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
  private static final long BYTE_ARRAY_BASE_OFFSET =
    UNSAFE ? HBasePlatformDependent.arrayBaseOffset(byte[].class) : 0;

  /** Bytes of input and output that must remain for the unconditional sixteen byte copies. */
  private static final int SLOP = 16;

  // For a copy at a distance shorter than eight bytes, how far to move the source after the first
  // four bytes, and back after the next four, so that the distance becomes a multiple of the
  // pattern length of at least eight
  private static final int[] INCREMENT_32 = { 4, 1, 2, 1, 4, 4, 4, 4 };
  private static final int[] DECREMENT_64 = { 0, 0, 0, -1, 0, 1, 2, 3 };

  /**
   * Input bytes that must follow an element's tag for {@link #decodeElements} to decode it: the tag
   * and the 64 bytes after it, which hold the longest literal it takes (60 bytes) and the longest
   * read it makes (64 bytes after the tag). {@code ip < inputLimit - FAST_INPUT_MARGIN} makes
   * {@code ip + 65 <= inputLimit}.
   */
  static final int FAST_INPUT_MARGIN = 64;

  /**
   * Output bytes that must remain at an element's start for {@link #decodeElements} to decode it:
   * its widest write, eight eight-byte moves for an element of 33 to 64 bytes.
   * {@code op < outputLimit - FAST_OUTPUT_MARGIN} makes {@code op + 64 <= outputLimit}.
   */
  static final int FAST_OUTPUT_MARGIN = 63;

  /**
   * The smallest copy offset {@link #decodeElements} takes, at which eight byte moves in order copy
   * correctly however the source and destination overlap. Literals take this value as their offset
   * in {@link #ELEMENTS}, so the same test passes them once this many bytes are decoded.
   */
  static final int MIN_FAST_OFFSET = 8;

  /** Where the fixed part of the offset starts in an {@link #ELEMENTS} entry. */
  private static final int OFFSET_SHIFT = 16;

  /**
   * What {@link #decodeElements} needs of each tag, indexed by the tag byte, so that it decodes
   * literals and both kinds of copy with no branch on the kind of element:
   * <ul>
   * <li>bits 0 to 7: the element's length;</li>
   * <li>bits 8 to 15: the bytes the element takes in the input, tag included;</li>
   * <li>bits 16 to 31: the part of the offset the tag gives (the high three bits of a one byte
   * offset copy), or {@link #MIN_FAST_OFFSET} for a literal;</li>
   * <li>bits 32 to 63: the mask that takes the rest of the offset from the little-endian int after
   * the tag: 0xFF for a one byte offset, 0xFFFF for a two byte offset, 0 otherwise.</li>
   * </ul>
   * Literals of more than 60 bytes, whose length follows the tag, and copies with a four byte
   * offset have the entry 0: their offset comes out as 0, and {@link #decodeElements} declines
   * them.
   */
  private static final long[] ELEMENTS = new long[256];

  static {
    for (int tag = 0; tag < 256; tag++) {
      int data = tag >>> 2;
      long length;
      long size;
      long offset;
      long mask;
      switch (tag & 3) {
        case SnappyConstants.LITERAL:
          if (data >= 60) {
            continue;
          }
          length = data + 1;
          size = 1 + length;
          offset = MIN_FAST_OFFSET;
          mask = 0;
          break;
        case SnappyConstants.COPY_1_BYTE_OFFSET:
          length = (data & 7) + 4;
          size = 2;
          offset = (tag & 0xE0) << 3;
          mask = 0xFF;
          break;
        case SnappyConstants.COPY_2_BYTE_OFFSET:
          length = data + 1;
          size = 3;
          offset = 0;
          mask = 0xFFFF;
          break;
        default:
          continue;
      }
      ELEMENTS[tag] = length | size << 8 | offset << OFFSET_SHIFT | mask << 32;
    }
  }

  /**
   * Decodes the block in {@code input[inputOffset, inputLimit)} into {@code output} starting at
   * {@code outputOffset}, writing nothing at or after {@code outputLimit}, and returns the decoded
   * length. The caller has checked that both ranges lie within their arrays.
   */
  @Override
  public int decompress(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit) {
    return decompress0(input, inputOffset, inputLimit, output, outputOffset, outputLimit);
  }

  /** The body of {@link #decompress}; see {@link Tier} for why it is static. */
  private static int decompress0(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit) {
    // The uncompressed length, a little-endian base 128 varint of at most five bytes
    int ip = inputOffset;
    int expected = 0;
    for (int shift = 0;; shift += 7) {
      if (ip >= inputLimit) {
        throw new MalformedInputException(ip - inputOffset, "Input is truncated");
      }
      int b = input[ip++];
      if (shift == 28 && (b & 0xf0) != 0) {
        // The fifth byte holds bits 28 to 31: anything above its low four bits does not fit
        throw new MalformedInputException(ip - inputOffset,
          "compressed length does not fit in 32 bits");
      }
      expected |= (b & 0x7f) << shift;
      if ((b & 0x80) == 0) {
        break;
      }
    }
    if (expected < 0) {
      throw new MalformedInputException(inputOffset, "negative compressed length");
    }
    if (expected > outputLimit - outputOffset) {
      throw new IllegalArgumentException(String.format(
        "Uncompressed length %s must be less than %s", expected, outputLimit - outputOffset));
    }
    int decoded = decodeElements(input, ip, inputLimit, output, outputOffset,
      outputOffset + expected, inputOffset);
    if (decoded != expected) {
      throw new MalformedInputException(0,
        String.format(
          "Recorded length is %s bytes but actual length after decompression is %s bytes ",
          expected, decoded));
    }
    return expected;
  }

  /**
   * Decodes elements from {@code input[inputStart, inputLimit)} into
   * {@code output[outputStart, outputLimit)} and returns the number of bytes decoded.
   * {@code inputBase} is only used to report offsets.
   * <p>
   * Elements that start at least {@link #FAST_INPUT_MARGIN} bytes before the end of the input and
   * {@link #FAST_OUTPUT_MARGIN} bytes before the end of the output, once at least
   * {@link #MIN_FAST_OFFSET} bytes are decoded, are decoded here, see {@link #ELEMENTS}; any other
   * element, and any element this loop declines, goes with nothing consumed to {@link #decodeSlow},
   * which checks everything.
   */
  private static int decodeElements(byte[] input, int inputStart, int inputLimit, byte[] output,
    int outputStart, int outputLimit, int inputBase) {
    int ip = inputStart;
    int op = outputStart;
    // The caller checked both ranges, so both limits lie between 0 and their array's length and
    // these differences cannot overflow; they are negative when a range is shorter than its margin
    final int fastInputLimit = inputLimit - FAST_INPUT_MARGIN;
    final int fastOutputLimit = outputLimit - FAST_OUTPUT_MARGIN;
    for (;;) {
      if (op - outputStart >= MIN_FAST_OFFSET) {
        // Within the margins, which ip < fastInputLimit and op < fastOutputLimit test, every read
        // below stays before inputLimit and every write before outputLimit:
        // - the tag is at ip and the offset bytes at ip + 1 to ip + 4, all before inputLimit - 64;
        // - the first moves read input[ip + 1, ip + 65) at most, and ip + 65 <= inputLimit;
        // - writes go to output[op, op + 64), and op + 64 <= outputLimit.
        // A copy is taken only if MIN_FAST_OFFSET <= offset <= op - outputStart, so its source,
        // output[op - offset, op - offset + 64), lies in [outputStart, op + 64 - MIN_FAST_OFFSET);
        // a literal's second moves read output[op, op + 64). The element's own length is at most
        // 64, so it ends within the moves.
        while (ip < fastInputLimit && op < fastOutputLimit) {
          final int tag = input[ip] & 0xFF;
          final long element = ELEMENTS[tag];
          final int info = (int) element;
          final int offset =
            (getInt(input, ip + 1) & (int) (element >>> 32)) + (info >>> OFFSET_SHIFT);
          // Declines a copy at an offset below MIN_FAST_OFFSET or beyond the decoded data, and the
          // tags this loop does not take, whose offset is 0 (op - outputStart >= MIN_FAST_OFFSET)
          final int history = op - outputStart - MIN_FAST_OFFSET;
          if (Integer.compareUnsigned(offset - MIN_FAST_OFFSET, history) > 0) {
            break;
          }
          final int length = info & 0xFF;
          // The bytes after the tag go to the output first: all of a literal's data, and input
          // bytes that a copy's moves then overwrite. A copy moves from offset bytes back; a
          // literal from 0 bytes back, which rewrites its own bytes unchanged. Eight byte moves in
          // order copy correctly at any offset of at least eight bytes, and each byte a copy reads
          // at or after op was written by an earlier one of its own moves.
          final int match = op - (offset & ~(((tag & 3) - 1) >> 31));
          final int from = ip + 1;
          putLong(output, op, getLong(input, from));
          putLong(output, op + 8, getLong(input, from + 8));
          putLong(output, op, getLong(output, match));
          putLong(output, op + 8, getLong(output, match + 8));
          if (length > 16) {
            putLong(output, op + 16, getLong(input, from + 16));
            putLong(output, op + 24, getLong(input, from + 24));
            putLong(output, op + 16, getLong(output, match + 16));
            putLong(output, op + 24, getLong(output, match + 24));
            if (length > 32) {
              putLong(output, op + 32, getLong(input, from + 32));
              putLong(output, op + 40, getLong(input, from + 40));
              putLong(output, op + 48, getLong(input, from + 48));
              putLong(output, op + 56, getLong(input, from + 56));
              putLong(output, op + 32, getLong(output, match + 32));
              putLong(output, op + 40, getLong(output, match + 40));
              putLong(output, op + 48, getLong(output, match + 48));
              putLong(output, op + 56, getLong(output, match + 56));
            }
          }
          ip += (info >>> 8) & 0xFF;
          op += length;
        }
      }
      if (ip >= inputLimit) {
        return op - outputStart;
      }
      final long next =
        decodeSlow(input, ip, inputLimit, output, op, outputStart, outputLimit, inputBase);
      ip = (int) (next >>> 32);
      op = (int) next;
    }
  }

  /**
   * Decodes at least one element at {@code input[ip]}, writing at {@code output[op]}, and continues
   * until the input ends or an element starts within the margins of {@link #decodeElements};
   * returns the indexes of the next element, {@code ip} in the high half and {@code op} in the low
   * half. Checks every element against the remaining input and output and every copy offset against
   * the data decoded so far, and throws {@link MalformedInputException} on the first that fails.
   */
  @SuppressWarnings("checkstyle:MethodLength")
  private static long decodeSlow(byte[] input, int ip, int inputLimit, byte[] output, int op,
    int outputStart, int outputLimit, int inputBase) {
    final int fastInputLimit = inputLimit - FAST_INPUT_MARGIN;
    final int fastOutputLimit = outputLimit - FAST_OUTPUT_MARGIN;
    do {
      int tag = input[ip++] & 0xFF;
      int kind = tag & 3;
      if (kind == SnappyConstants.LITERAL) {
        int length = (tag >>> 2) + 1;
        if (length <= SLOP) {
          if (inputLimit - ip >= SLOP && outputLimit - op >= SLOP) {
            putLong(output, op, getLong(input, ip));
            putLong(output, op + 8, getLong(input, ip + 8));
            ip += length;
            op += length;
            continue;
          }
        } else if (length > 60) {
          // The length minus one follows the tag in one to four little-endian bytes
          int extra = length - 60;
          if (inputLimit - ip < extra) {
            throw new MalformedInputException(ip - inputBase);
          }
          int value = input[ip] & 0xFF;
          for (int i = 1; i < extra; i++) {
            value |= (input[ip + i] & 0xFF) << (i << 3);
          }
          ip += extra;
          length = value + 1;
          if (length <= 0) {
            throw new MalformedInputException(ip - inputBase);
          }
        }
        if (length > inputLimit - ip || length > outputLimit - op) {
          throw new MalformedInputException(ip - inputBase);
        }
        if (length <= 64 && inputLimit - ip >= length + 8 && outputLimit - op >= length + 8) {
          int i = 0;
          do {
            putLong(output, op + i, getLong(input, ip + i));
            i += 8;
          } while (i < length);
        } else {
          System.arraycopy(input, ip, output, op, length);
        }
        ip += length;
        op += length;
        continue;
      }

      int length;
      int offset;
      if (kind == SnappyConstants.COPY_1_BYTE_OFFSET) {
        if (ip >= inputLimit) {
          throw new MalformedInputException(ip - inputBase);
        }
        length = ((tag >>> 2) & 7) + 4;
        offset = ((tag & 0xE0) << 3) | (input[ip++] & 0xFF);
      } else if (kind == SnappyConstants.COPY_2_BYTE_OFFSET) {
        if (inputLimit - ip < 2) {
          throw new MalformedInputException(ip - inputBase);
        }
        length = (tag >>> 2) + 1;
        offset = getShort(input, ip) & 0xFFFF;
        ip += 2;
      } else {
        if (inputLimit - ip < 4) {
          throw new MalformedInputException(ip - inputBase);
        }
        length = (tag >>> 2) + 1;
        offset = getInt(input, ip);
        ip += 4;
      }
      // A negative four byte offset is out of range too
      if (offset <= 0 || offset > op - outputStart || length > outputLimit - op) {
        throw new MalformedInputException(ip - inputBase);
      }
      int match = op - offset;
      if (offset >= 8) {
        // Eight byte moves in order are correct for any overlap at this distance
        if (length <= SLOP && outputLimit - op >= SLOP) {
          putLong(output, op, getLong(output, match));
          putLong(output, op + 8, getLong(output, match + 8));
          op += length;
          continue;
        }
        if (outputLimit - op >= length + 8) {
          int i = 0;
          do {
            putLong(output, op + i, getLong(output, match + i));
            i += 8;
          } while (i < length);
          op += length;
          continue;
        }
      } else if (outputLimit - op >= length + 8) {
        // A pattern shorter than eight bytes: write its first eight bytes, after which the
        // distance to the source is a multiple of the pattern length of at least eight bytes, and
        // continue eight bytes at a time
        int end = op + length;
        output[op] = output[match];
        output[op + 1] = output[match + 1];
        output[op + 2] = output[match + 2];
        output[op + 3] = output[match + 3];
        match += INCREMENT_32[offset];
        putInt(output, op + 4, getInt(output, match));
        op += 8;
        match -= DECREMENT_64[offset];
        while (op < end) {
          putLong(output, op, getLong(output, match));
          op += 8;
          match += 8;
        }
        op = end;
        continue;
      }
      // Close to the end of the output: copy exactly, byte by byte
      int end = op + length;
      while (op < end) {
        output[op++] = output[match++];
      }
    } while (
      ip < inputLimit
        && (ip >= fastInputLimit || op >= fastOutputLimit || op - outputStart < MIN_FAST_OFFSET)
    );
    return ((long) ip << 32) | op;
  }

  /**
   * Throws {@link ArrayIndexOutOfBoundsException} unless {@code size} bytes at {@code index} lie
   * within {@code base}, the same condition as {@code index < 0 || index > base.length - size}
   * tested with one comparison: a negative index, taken as unsigned, becomes a long of at least
   * 2^31, greater than any array length, and {@code base.length - size} is negative, below every
   * index, when the array is shorter than the access.
   */
  private static void checkIndex(byte[] base, int index, int size) {
    if (Integer.toUnsignedLong(index) > base.length - size) {
      throw new ArrayIndexOutOfBoundsException("Index " + index + " out of bounds for an access of "
        + size + " bytes in an array of " + base.length + " bytes");
    }
  }

  private static short getShort(byte[] base, int index) {
    if (!UNSAFE) {
      return MEM.getShort(base, index);
    }
    checkIndex(base, index, 2);
    return HBasePlatformDependent.getShort(base, BYTE_ARRAY_BASE_OFFSET + index);
  }

  private static int getInt(byte[] base, int index) {
    if (!UNSAFE) {
      return MEM.getInt(base, index);
    }
    checkIndex(base, index, 4);
    return HBasePlatformDependent.getInt(base, BYTE_ARRAY_BASE_OFFSET + index);
  }

  private static void putInt(byte[] base, int index, int value) {
    if (!UNSAFE) {
      MEM.putInt(base, index, value);
      return;
    }
    checkIndex(base, index, 4);
    HBasePlatformDependent.putInt(base, BYTE_ARRAY_BASE_OFFSET + index, value);
  }

  private static long getLong(byte[] base, int index) {
    if (!UNSAFE) {
      return MEM.getLong(base, index);
    }
    checkIndex(base, index, 8);
    return HBasePlatformDependent.getLong(base, BYTE_ARRAY_BASE_OFFSET + index);
  }

  private static void putLong(byte[] base, int index, long value) {
    if (!UNSAFE) {
      MEM.putLong(base, index, value);
      return;
    }
    checkIndex(base, index, 8);
    HBasePlatformDependent.putLong(base, BYTE_ARRAY_BASE_OFFSET + index, value);
  }
}
