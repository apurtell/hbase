/* Copyright 2015 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli Java decoder at
   https://github.com/google/brotli commit 717514a67b3f8abf53365d4471a102a60fff8ef5.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import static org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliError.BROTLI_ERROR;
import static org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliError.BROTLI_ERROR_CORRUPTED_PADDING_BITS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliError.BROTLI_ERROR_READ_AFTER_END;
import static org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliError.BROTLI_ERROR_TRUNCATED_INPUT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliError.BROTLI_ERROR_UNUSED_BYTES_AFTER_END;
import static org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliError.BROTLI_OK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliError.BROTLI_PANIC_UNALIGNED_COPY_BYTES;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * Bit reading helpers.
 */
@InterfaceAudience.Private
final class BitReader {

  // 6: the accumulator is a long, and the input is read into it 32 bits at a time.
  private static final int LOG_BITNESS = 6;

  static final int BITNESS = 1 << LOG_BITNESS;

  private static final int BYTENESS = BITNESS / 8;
  private static final int CAPACITY = 4096;
  // After encountering the end of the input stream, this amount of zero bytes will be appended.
  private static final int SLACK = 64;
  private static final int BUFFER_SIZE = CAPACITY + SLACK;
  // Don't bother to replenish the buffer while this number of bytes is available.
  private static final int SAFEGUARD = 36;
  private static final int WATERLINE = CAPACITY - SAFEGUARD;

  // "Half" refers to half of the accumulator: the input is read 32 bits, an int, at a time.
  private static final int HALF_BITNESS = BITNESS / 2;
  private static final int HALF_SIZE = BYTENESS / 2;
  private static final int HALVES_CAPACITY = CAPACITY / HALF_SIZE;
  private static final int HALF_BUFFER_SIZE = BUFFER_SIZE / HALF_SIZE;

  private static final int LOG_HALF_SIZE = LOG_BITNESS - 4;

  static final int HALF_WATERLINE = WATERLINE / HALF_SIZE;

  /**
   * Fills up the input buffer.
   * <p>
   * Should not be called if there are at least 36 bytes present after current position.
   * <p>
   * After encountering the end of the input stream, 64 additional zero bytes are copied to the
   * buffer.
   */
  static int readMoreInput(State s) {
    if (s.endOfStreamReached != 0) {
      if (halfAvailable(s) >= -2) {
        return BROTLI_OK;
      }
      return Utils.makeError(s, BROTLI_ERROR_TRUNCATED_INPUT);
    }
    final int readOffset = s.halfOffset << LOG_HALF_SIZE;
    int bytesInBuffer = CAPACITY - readOffset;
    // Move unused bytes to the head of the buffer.
    Utils.copyBytesWithin(s.byteBuffer, 0, readOffset, CAPACITY);
    s.halfOffset = 0;
    while (bytesInBuffer < CAPACITY) {
      final int spaceLeft = CAPACITY - bytesInBuffer;
      final int len = Utils.readInput(s, s.byteBuffer, bytesInBuffer, spaceLeft);
      if (len < BROTLI_ERROR) {
        return len;
      }
      // EOF is -1 in Java, but 0 in C#.
      if (len <= 0) {
        s.endOfStreamReached = 1;
        s.tailBytes = bytesInBuffer;
        bytesInBuffer += HALF_SIZE - 1;
        break;
      }
      bytesInBuffer += len;
    }
    bytesToNibbles(s, bytesInBuffer);
    return BROTLI_OK;
  }

  static int checkHealth(State s, int endOfStream) {
    if (s.endOfStreamReached == 0) {
      return BROTLI_OK;
    }
    final int byteOffset = (s.halfOffset << LOG_HALF_SIZE) + ((s.bitOffset + 7) >> 3) - BYTENESS;
    if (byteOffset > s.tailBytes) {
      return Utils.makeError(s, BROTLI_ERROR_READ_AFTER_END);
    }
    if ((endOfStream != 0) && (byteOffset != s.tailBytes)) {
      return Utils.makeError(s, BROTLI_ERROR_UNUSED_BYTES_AFTER_END);
    }
    return BROTLI_OK;
  }

  /**
   * Checks, at the end of a stream, that the input holds no bytes after it, neither in the buffer
   * nor still to be read into it.
   */
  static int checkEndOfInput(State s) {
    if (s.endOfStreamReached != 0) {
      return checkHealth(s, 1);
    }
    final int byteOffset = (s.halfOffset << LOG_HALF_SIZE) + ((s.bitOffset + 7) >> 3) - BYTENESS;
    final long unused = (long) (s.inputLimit - s.inputPos) + CAPACITY - byteOffset;
    if (unused > 0) {
      return Utils.makeError(s, BROTLI_ERROR_UNUSED_BYTES_AFTER_END);
    }
    if (unused < 0) {
      return Utils.makeError(s, BROTLI_ERROR_READ_AFTER_END);
    }
    return BROTLI_OK;
  }

  static void fillBitWindow(State s) {
    if (s.bitOffset >= HALF_BITNESS) {
      // Same as doFillBitWindow. JVM fails to inline it.
      s.accumulator64 = ((long) s.intBuffer[s.halfOffset++] << HALF_BITNESS)
        | Utils.shr64(s.accumulator64, HALF_BITNESS);
      s.bitOffset -= HALF_BITNESS;
    }
  }

  static void doFillBitWindow(State s) {
    s.accumulator64 = ((long) s.intBuffer[s.halfOffset++] << HALF_BITNESS)
      | Utils.shr64(s.accumulator64, HALF_BITNESS);
    s.bitOffset -= HALF_BITNESS;
  }

  static int peekBits(State s) {
    return (int) Utils.shr64(s.accumulator64, s.bitOffset);
  }

  /**
   * Fetches bits from accumulator. WARNING: accumulator MUST contain at least the specified amount
   * of bits, otherwise BitReader will become broken.
   */
  static int readFewBits(State s, int n) {
    final int v = peekBits(s) & ((1 << n) - 1);
    s.bitOffset += n;
    return v;
  }

  /** As {@link #readFewBits(State, int)}. */
  static int readBits(State s, int n) {
    return readFewBits(s, n);
  }

  static int initBitReader(State s) {
    // Buffers kept from an earlier stream are cleared, so that the bit reader starts as with new
    // buffers
    if (s.byteBuffer == null) {
      s.byteBuffer = new byte[BUFFER_SIZE];
    } else {
      Utils.fillBytesWithZeroes(s.byteBuffer, 0, BUFFER_SIZE);
    }
    s.accumulator64 = 0;
    if (s.intBuffer == null) {
      s.intBuffer = new int[HALF_BUFFER_SIZE];
    } else {
      Utils.fillIntsWithZeroes(s.intBuffer, 0, HALF_BUFFER_SIZE);
    }
    s.bitOffset = BITNESS;
    s.halfOffset = HALVES_CAPACITY;
    s.endOfStreamReached = 0;
    return prepare(s);
  }

  private static int prepare(State s) {
    if (s.halfOffset > BitReader.HALF_WATERLINE) {
      final int result = readMoreInput(s);
      if (result != BROTLI_OK) {
        return result;
      }
    }
    int health = checkHealth(s, 0);
    if (health != BROTLI_OK) {
      return health;
    }
    doFillBitWindow(s);
    doFillBitWindow(s);
    return BROTLI_OK;
  }

  static int reload(State s) {
    if (s.bitOffset == BITNESS) {
      return prepare(s);
    }
    return BROTLI_OK;
  }

  static int jumpToByteBoundary(State s) {
    final int padding = (BITNESS - s.bitOffset) & 7;
    if (padding != 0) {
      final int paddingBits = readFewBits(s, padding);
      if (paddingBits != 0) {
        return Utils.makeError(s, BROTLI_ERROR_CORRUPTED_PADDING_BITS);
      }
    }
    return BROTLI_OK;
  }

  static int halfAvailable(State s) {
    int limit = HALVES_CAPACITY;
    if (s.endOfStreamReached != 0) {
      limit = (s.tailBytes + (HALF_SIZE - 1)) >> LOG_HALF_SIZE;
    }
    return limit - s.halfOffset;
  }

  static int copyRawBytes(State s, byte[] data, int offset, int length) {
    int pos = offset;
    int len = length;
    if ((s.bitOffset & 7) != 0) {
      return Utils.makeError(s, BROTLI_PANIC_UNALIGNED_COPY_BYTES);
    }

    // Drain accumulator.
    while ((s.bitOffset != BITNESS) && (len != 0)) {
      data[pos++] = (byte) peekBits(s);
      s.bitOffset += 8;
      len--;
    }
    if (len == 0) {
      return BROTLI_OK;
    }

    // Get data from shadow buffer with "sizeof(int)" granularity.
    final int copyNibbles = Utils.min(halfAvailable(s), len >> LOG_HALF_SIZE);
    if (copyNibbles > 0) {
      final int readOffset = s.halfOffset << LOG_HALF_SIZE;
      final int delta = copyNibbles << LOG_HALF_SIZE;
      Utils.copyBytes(data, pos, s.byteBuffer, readOffset, readOffset + delta);
      pos += delta;
      len -= delta;
      s.halfOffset += copyNibbles;
    }
    if (len == 0) {
      return BROTLI_OK;
    }

    // Read tail bytes.
    if (halfAvailable(s) > 0) {
      // length = 1..3
      fillBitWindow(s);
      while (len != 0) {
        data[pos++] = (byte) peekBits(s);
        s.bitOffset += 8;
        len--;
      }
      return checkHealth(s, 0);
    }

    // Now it is possible to copy bytes directly.
    while (len > 0) {
      final int chunkLen = Utils.readInput(s, data, pos, len);
      if (chunkLen < BROTLI_ERROR) {
        return chunkLen;
      }
      // EOF is -1 in Java, but 0 in C#.
      if (chunkLen <= 0) {
        return Utils.makeError(s, BROTLI_ERROR_TRUNCATED_INPUT);
      }
      pos += chunkLen;
      len -= chunkLen;
    }
    return BROTLI_OK;
  }

  /**
   * Translates bytes to halves, little-endian ints.
   */
  static void bytesToNibbles(State s, int byteLen) {
    final byte[] byteBuffer = s.byteBuffer;
    final int halfLen = byteLen >> LOG_HALF_SIZE;
    final int[] intBuffer = s.intBuffer;
    for (int i = 0; i < halfLen; ++i) {
      intBuffer[i] =
        ((int) byteBuffer[i * 4] & 0xFF) | (((int) byteBuffer[(i * 4) + 1] & 0xFF) << 8)
          | (((int) byteBuffer[(i * 4) + 2] & 0xFF) << 16)
          | (((int) byteBuffer[(i * 4) + 3] & 0xFF) << 24);
    }
  }

  /** Non-instantiable. */
  private BitReader() {
  }
}
