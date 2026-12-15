/* Copyright 2013 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit ed738e842d2fbdf2d6459e39267a633c4a9b2f5d (v1.1.0),
   files c/enc/command.h, c/enc/command.c and c/enc/prefix.h.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * Commands: insert-and-copy instructions of the Brotli encoder.
 * <p>
 * Commands are held in an int array, {@link #STRIDE} entries per command: the insert length; the
 * copy length in the low 25 bits with the copy length code delta in the high 7 bits; the distance
 * extra bits; and the command prefix code in the low 16 bits with the distance prefix code in the
 * high 16 bits (distance code in the low 10 bits, number of extra bits in the high 6 bits).
 */
@InterfaceAudience.Private
final class Commands {

  static final int STRIDE = 4;

  static final int NUM_DISTANCE_SHORT_CODES = 16;

  private static final int[] INS_BASE = { 0, 1, 2, 3, 4, 5, 6, 8, 10, 14, 18, 26, 34, 50, 66, 98,
    130, 194, 322, 578, 1090, 2114, 6210, 22594 };
  private static final int[] INS_EXTRA =
    { 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 12, 14, 24 };
  private static final int[] COPY_BASE = { 2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 14, 18, 22, 30, 38, 54,
    70, 102, 134, 198, 326, 582, 1094, 2118 };
  private static final int[] COPY_EXTRA =
    { 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 24 };

  /** Non-instantiable. */
  private Commands() {
  }

  static int insertLen(int[] cmds, int i) {
    return cmds[i * STRIDE];
  }

  /** Returns the raw copy length field (length and code delta). */
  static int copyLenRaw(int[] cmds, int i) {
    return cmds[i * STRIDE + 1];
  }

  static int copyLen(int[] cmds, int i) {
    return cmds[i * STRIDE + 1] & 0x1FFFFFF;
  }

  static int distExtra(int[] cmds, int i) {
    return cmds[i * STRIDE + 2];
  }

  static int cmdPrefix(int[] cmds, int i) {
    return cmds[i * STRIDE + 3] & 0xFFFF;
  }

  static int distPrefix(int[] cmds, int i) {
    return cmds[i * STRIDE + 3] >>> 16;
  }

  static void setCmdPrefix(int[] cmds, int i, int cmdPrefix) {
    int ix = i * STRIDE + 3;
    cmds[ix] = (cmds[ix] & 0xFFFF0000) | (cmdPrefix & 0xFFFF);
  }

  /**
   * Encodes an intermediate distance code: one of the special codes or the actual distance
   * increased by NUM_DISTANCE_SHORT_CODES - 1. Returns the prefix code in the low 16 bits and the
   * extra bits in the high 32 bits.
   */
  static long prefixEncodeCopyDistance(long distanceCode, int numDirectCodes, int postfixBits) {
    if (distanceCode < NUM_DISTANCE_SHORT_CODES + numDirectCodes) {
      return distanceCode;
    } else {
      long dist =
        (1L << (postfixBits + 2)) + (distanceCode - NUM_DISTANCE_SHORT_CODES - numDirectCodes);
      long bucket = FastLog.log2FloorNonZero(dist) - 1;
      long postfixMask = (1L << postfixBits) - 1;
      long postfix = dist & postfixMask;
      long prefix = (dist >> bucket) & 1;
      long offset = (2 + prefix) << bucket;
      long nbits = bucket - postfixBits;
      long code = ((nbits << 10) | (NUM_DISTANCE_SHORT_CODES + numDirectCodes
        + ((2 * (nbits - 1) + prefix) << postfixBits) + postfix)) & 0xFFFF;
      long extra = ((dist - offset) >> postfixBits) & 0xFFFFFFFFL;
      return (extra << 32) | code;
    }
  }

  static int getInsertLengthCode(int insertLen) {
    if (insertLen < 6) {
      return insertLen;
    } else if (insertLen < 130) {
      int nbits = FastLog.log2FloorNonZero(insertLen - 2) - 1;
      return (nbits << 1) + ((insertLen - 2) >>> nbits) + 2;
    } else if (insertLen < 2114) {
      return FastLog.log2FloorNonZero(insertLen - 66) + 10;
    } else if (insertLen < 6210) {
      return 21;
    } else if (insertLen < 22594) {
      return 22;
    } else {
      return 23;
    }
  }

  static int getCopyLengthCode(int copyLen) {
    if (copyLen < 10) {
      return copyLen - 2;
    } else if (copyLen < 134) {
      int nbits = FastLog.log2FloorNonZero(copyLen - 6) - 1;
      return (nbits << 1) + ((copyLen - 6) >>> nbits) + 4;
    } else if (copyLen < 2118) {
      return FastLog.log2FloorNonZero(copyLen - 70) + 12;
    } else {
      return 23;
    }
  }

  static int combineLengthCodes(int inscode, int copycode, boolean useLastDistance) {
    int bits64 = (copycode & 0x7) | ((inscode & 0x7) << 3);
    if (useLastDistance && inscode < 8 && copycode < 16) {
      return (copycode < 8) ? bits64 : (bits64 | 64);
    } else {
      // Specification: 5 Encoding of ... (last table)
      // offset = 2 * index, where index is in range [0..8]
      int offset = 2 * ((copycode >>> 3) + 3 * (inscode >>> 3));
      // All values in specification are K * 64, where K = [2, 3, 6, 4, 5, 8, 7, 9, 10],
      // i + 1 = [1, 2, 3, 4, 5, 6, 7, 8, 9], K - i - 1 = [1, 1, 3, 0, 0, 2, 0, 1, 2] = D.
      // All values in D require only 2 bits to encode. Magic constant is shifted 6 bits left, to
      // avoid final multiplication.
      offset = (offset << 5) + 0x40 + ((0x520D40 >>> offset) & 0xC0);
      return (offset | bits64) & 0xFFFF;
    }
  }

  static int getLengthCode(int insertLen, int copyLen, boolean useLastDistance) {
    int inscode = getInsertLengthCode(insertLen);
    int copycode = getCopyLengthCode(copyLen);
    return combineLengthCodes(inscode, copycode, useLastDistance);
  }

  static int getInsertBase(int inscode) {
    return INS_BASE[inscode];
  }

  static int getInsertExtra(int inscode) {
    return INS_EXTRA[inscode];
  }

  static int getCopyBase(int copycode) {
    return COPY_BASE[copycode];
  }

  static int getCopyExtra(int copycode) {
    return COPY_EXTRA[copycode];
  }

  /**
   * Initializes command {@code i}. {@code distanceCode} is e.g. 0 for same-as-last short code, or
   * 16 for offset 1.
   */
  static void initCommand(int[] cmds, int i, int numDirectCodes, int postfixBits, int insertLen,
    int copyLen, int copyLenCodeDelta, long distanceCode) {
    int base = i * STRIDE;
    // Don't rely on signed int representation, use honest casts.
    int delta = copyLenCodeDelta & 0xFF;
    cmds[base] = insertLen;
    cmds[base + 1] = copyLen | (delta << 25);
    // The distance prefix and extra bits are stored in this Command as if npostfix and ndirect
    // were 0, they are only recomputed later after the clustering if needed.
    long pe = prefixEncodeCopyDistance(distanceCode, numDirectCodes, postfixBits);
    int distPrefix = (int) (pe & 0xFFFF);
    cmds[base + 2] = (int) (pe >>> 32);
    int cmdPrefix = getLengthCode(insertLen, copyLen + copyLenCodeDelta, (distPrefix & 0x3FF) == 0);
    cmds[base + 3] = cmdPrefix | (distPrefix << 16);
  }

  static void initInsertCommand(int[] cmds, int i, int insertLen) {
    int base = i * STRIDE;
    cmds[base] = insertLen;
    cmds[base + 1] = 4 << 25;
    cmds[base + 2] = 0;
    int cmdPrefix = getLengthCode(insertLen, 4, false);
    cmds[base + 3] = cmdPrefix | (NUM_DISTANCE_SHORT_CODES << 16);
  }

  static int restoreDistanceCode(int[] cmds, int i, int numDirectCodes, int postfixBits) {
    int distPrefix = distPrefix(cmds, i);
    if ((distPrefix & 0x3FF) < NUM_DISTANCE_SHORT_CODES + numDirectCodes) {
      return distPrefix & 0x3FF;
    } else {
      int dcode = distPrefix & 0x3FF;
      int nbits = distPrefix >>> 10;
      int extra = distExtra(cmds, i);
      int postfixMask = (1 << postfixBits) - 1;
      int hcode = (dcode - numDirectCodes - NUM_DISTANCE_SHORT_CODES) >>> postfixBits;
      int lcode = (dcode - numDirectCodes - NUM_DISTANCE_SHORT_CODES) & postfixMask;
      int offset = ((2 + (hcode & 1)) << nbits) - 4;
      return ((offset + extra) << postfixBits) + lcode + numDirectCodes + NUM_DISTANCE_SHORT_CODES;
    }
  }

  static int distanceContext(int[] cmds, int i) {
    int cmdPrefix = cmdPrefix(cmds, i);
    int r = cmdPrefix >>> 6;
    int c = cmdPrefix & 7;
    if ((r == 0 || r == 2 || r == 4 || r == 7) && (c <= 2)) {
      return c;
    }
    return 3;
  }

  static int copyLenCode(int[] cmds, int i) {
    int raw = copyLenRaw(cmds, i);
    int modifier = raw >>> 25;
    int delta = (byte) (modifier | ((modifier & 0x40) << 1));
    return (raw & 0x1FFFFFF) + delta;
  }
}
