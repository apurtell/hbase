/* Copyright 2010 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit 028fb5a23661f123017c060daa546b55cf4bde29 (v1.2.0),
   files c/enc/entropy_encode.h and c/enc/entropy_encode.c.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * Entropy encoding (Huffman) utilities.
 * <p>
 * A Huffman tree node is held in a long: the population count in the high 32 bits, the left child
 * index in bits 16 to 31 and the right child index or the symbol value in bits 0 to 15; both
 * indices are signed 16-bit values, -1 meaning none.
 */
@InterfaceAudience.Private
final class EntropyEncode {

  static final int REPEAT_PREVIOUS_CODE_LENGTH = 16;
  static final int REPEAT_ZERO_CODE_LENGTH = 17;
  static final int INITIAL_REPEATED_CODE_LENGTH = 8;

  private static final int[] SHELL_GAPS = { 132, 57, 23, 10, 4, 1 };

  private static final long SENTINEL = node(0xFFFFFFFFL, -1, -1);

  /** Non-instantiable. */
  private EntropyEncode() {
  }

  static long node(long count, int left, int rightOrValue) {
    return (count << 32) | ((left & 0xFFFFL) << 16) | (rightOrValue & 0xFFFFL);
  }

  static long count(long node) {
    return node >>> 32;
  }

  static int left(long node) {
    return (short) (node >>> 16);
  }

  static int rightOrValue(long node) {
    return (short) node;
  }

  /** Sorts the root nodes, least popular first. */
  private static boolean lessThan(long v0, long v1) {
    long c0 = count(v0);
    long c1 = count(v1);
    if (c0 != c1) {
      return c0 < c1;
    }
    return rightOrValue(v0) > rightOrValue(v1);
  }

  /** Input size optimized Shell sort. */
  private static void sortHuffmanTreeItems(long[] items, int n) {
    if (n < 13) {
      // Insertion sort.
      for (int i = 1; i < n; ++i) {
        long tmp = items[i];
        int k = i;
        int j = i - 1;
        while (lessThan(tmp, items[j])) {
          items[k] = items[j];
          k = j;
          if (j-- == 0) {
            break;
          }
        }
        items[k] = tmp;
      }
    } else {
      // Shell sort.
      int g = n < 57 ? 2 : 0;
      for (; g < 6; ++g) {
        int gap = SHELL_GAPS[g];
        for (int i = gap; i < n; ++i) {
          int j = i;
          long tmp = items[i];
          for (; j >= gap && lessThan(tmp, items[j - gap]); j -= gap) {
            items[j] = items[j - gap];
          }
          items[j] = tmp;
        }
      }
    }
  }

  /** Returns true if the assignment of depths succeeded. */
  static boolean setDepth(int p0, long[] pool, byte[] depth, int depthOffset, int maxDepth,
    int[] stack) {
    int level = 0;
    int p = p0;
    stack[0] = -1;
    while (true) {
      if (left(pool[p]) >= 0) {
        level++;
        if (level > maxDepth) {
          return false;
        }
        stack[level] = rightOrValue(pool[p]);
        p = left(pool[p]);
        continue;
      } else {
        depth[depthOffset + rightOrValue(pool[p])] = (byte) level;
      }
      while (level >= 0 && stack[level] == -1) {
        level--;
      }
      if (level < 0) {
        return true;
      }
      p = stack[level];
      stack[level] = -1;
    }
  }

  /**
   * Creates a Huffman tree of at most {@code treeLimit} levels for the population counts in
   * {@code data[dataOffset, dataOffset + length)}, storing the code lengths in
   * {@code depth[depthOffset, depthOffset + length)}. Only the depths of symbols with a non-zero
   * count are written. {@code tree} must hold at least {@code 2 * length + 1} nodes.
   */
  static void createHuffmanTree(int[] data, int dataOffset, int length, int treeLimit, long[] tree,
    byte[] depth, int depthOffset, int[] stack) {
    for (long countLimit = 1;; countLimit *= 2) {
      int n = 0;
      for (int i = length; i != 0;) {
        --i;
        long d = data[dataOffset + i] & 0xFFFFFFFFL;
        if (d != 0) {
          long count = Math.max(d, countLimit);
          tree[n++] = node(count, -1, i);
        }
      }
      if (n == 1) {
        depth[depthOffset + rightOrValue(tree[0])] = 1; // Only one element.
        break;
      }
      sortHuffmanTreeItems(tree, n);
      // The nodes are:
      // [0, n): the sorted leaf nodes that we start with.
      // [n]: we add a sentinel here.
      // [n + 1, 2n): new parent nodes are added here, starting from (n+1). These are naturally in
      // ascending order.
      // [2n]: we add a sentinel at the end as well.
      // There will be (2n+1) elements at the end.
      tree[n] = SENTINEL;
      tree[n + 1] = SENTINEL;
      int i = 0; // Points to the next leaf node.
      int j = n + 1; // Points to the next non-leaf node.
      for (int k = n - 1; k != 0; --k) {
        int left;
        int right;
        if (count(tree[i]) <= count(tree[j])) {
          left = i;
          ++i;
        } else {
          left = j;
          ++j;
        }
        if (count(tree[i]) <= count(tree[j])) {
          right = i;
          ++i;
        } else {
          right = j;
          ++j;
        }
        // The sentinel node becomes the parent node.
        int jEnd = 2 * n - k;
        long total = (count(tree[left]) + count(tree[right])) & 0xFFFFFFFFL;
        tree[jEnd] = node(total, left, right);
        // Add back the last sentinel node.
        tree[jEnd + 1] = SENTINEL;
      }
      if (setDepth(2 * n - 1, tree, depth, depthOffset, treeLimit, stack)) {
        // We need to pack the Huffman tree in treeLimit bits. If this was not successful, add fake
        // entities to the lowest values and retry.
        break;
      }
    }
  }

  private static void reverse(byte[] v, int start, int end) {
    --end;
    while (start < end) {
      byte tmp = v[start];
      v[start] = v[end];
      v[end] = tmp;
      ++start;
      --end;
    }
  }

  /** Returns the new tree size. */
  private static int writeHuffmanTreeRepetitions(int previousValue, int value, int repetitions,
    int treeSize, byte[] tree, byte[] extraBitsData) {
    if (previousValue != value) {
      tree[treeSize] = (byte) value;
      extraBitsData[treeSize] = 0;
      ++treeSize;
      --repetitions;
    }
    if (repetitions == 7) {
      tree[treeSize] = (byte) value;
      extraBitsData[treeSize] = 0;
      ++treeSize;
      --repetitions;
    }
    if (repetitions < 3) {
      for (int i = 0; i < repetitions; ++i) {
        tree[treeSize] = (byte) value;
        extraBitsData[treeSize] = 0;
        ++treeSize;
      }
    } else {
      int start = treeSize;
      repetitions -= 3;
      while (true) {
        tree[treeSize] = (byte) REPEAT_PREVIOUS_CODE_LENGTH;
        extraBitsData[treeSize] = (byte) (repetitions & 0x3);
        ++treeSize;
        repetitions >>= 2;
        if (repetitions == 0) {
          break;
        }
        --repetitions;
      }
      reverse(tree, start, treeSize);
      reverse(extraBitsData, start, treeSize);
    }
    return treeSize;
  }

  /** Returns the new tree size. */
  private static int writeHuffmanTreeRepetitionsZeros(int repetitions, int treeSize, byte[] tree,
    byte[] extraBitsData) {
    if (repetitions == 11) {
      tree[treeSize] = 0;
      extraBitsData[treeSize] = 0;
      ++treeSize;
      --repetitions;
    }
    if (repetitions < 3) {
      for (int i = 0; i < repetitions; ++i) {
        tree[treeSize] = 0;
        extraBitsData[treeSize] = 0;
        ++treeSize;
      }
    } else {
      int start = treeSize;
      repetitions -= 3;
      while (true) {
        tree[treeSize] = (byte) REPEAT_ZERO_CODE_LENGTH;
        extraBitsData[treeSize] = (byte) (repetitions & 0x7);
        ++treeSize;
        repetitions >>= 3;
        if (repetitions == 0) {
          break;
        }
        --repetitions;
      }
      reverse(tree, start, treeSize);
      reverse(extraBitsData, start, treeSize);
    }
    return treeSize;
  }

  /**
   * Changes the population counts in a way that the consequent Huffman tree compression, especially
   * its RLE part, is more likely to compress this data more efficiently. {@code goodForRle} is
   * scratch of at least {@code length} entries.
   */
  static void optimizeHuffmanCountsForRle(int length, int[] counts, int offset, byte[] goodForRle) {
    int nonzeroCount = 0;
    final long streakLimit = 1240;
    for (int i = 0; i < length; i++) {
      if (counts[offset + i] != 0) {
        ++nonzeroCount;
      }
    }
    if (nonzeroCount < 16) {
      return;
    }
    while (length != 0 && counts[offset + length - 1] == 0) {
      --length;
    }
    if (length == 0) {
      return; // All zeros.
    }
    // Now counts[0..length - 1] does not have trailing zeros.
    {
      int nonzeros = 0;
      long smallestNonzero = 1 << 30;
      for (int i = 0; i < length; ++i) {
        long c = counts[offset + i] & 0xFFFFFFFFL;
        if (c != 0) {
          ++nonzeros;
          if (smallestNonzero > c) {
            smallestNonzero = c;
          }
        }
      }
      if (nonzeros < 5) {
        // Small histogram will model it well.
        return;
      }
      if (smallestNonzero < 4) {
        int zeros = length - nonzeros;
        if (zeros < 6) {
          for (int i = 1; i < length - 1; ++i) {
            if (
              counts[offset + i - 1] != 0 && counts[offset + i] == 0 && counts[offset + i + 1] != 0
            ) {
              counts[offset + i] = 1;
            }
          }
        }
      }
      if (nonzeros < 28) {
        return;
      }
    }
    // 2) Let's mark all population counts that already can be encoded with an RLE code.
    java.util.Arrays.fill(goodForRle, 0, length, (byte) 0);
    {
      // Let's not spoil any of the existing good RLE codes. Mark any seq of 0's that is longer as
      // 5 as a good_for_rle. Mark any seq of non-0's that is longer as 7 as a good_for_rle.
      int symbol = counts[offset];
      int step = 0;
      for (int i = 0; i <= length; ++i) {
        if (i == length || counts[offset + i] != symbol) {
          if ((symbol == 0 && step >= 5) || (symbol != 0 && step >= 7)) {
            for (int k = 0; k < step; ++k) {
              goodForRle[i - k - 1] = 1;
            }
          }
          step = 1;
          if (i != length) {
            symbol = counts[offset + i];
          }
        } else {
          ++step;
        }
      }
    }
    // 3) Let's replace those population counts that lead to more RLE codes. Math here is in 24.8
    // fixed point representation.
    long stride = 0;
    long limit = mul256(counts[offset] + counts[offset + 1] + counts[offset + 2]) / 3 + 420;
    long sum = 0;
    for (int i = 0; i <= length; ++i) {
      boolean endStride = i == length || goodForRle[i] != 0 || (i != 0 && goodForRle[i - 1] != 0);
      if (!endStride) {
        // (256 * counts[i] - limit + streak_limit) >= 2 * streak_limit, in unsigned arithmetic.
        long x = mul256(counts[offset + i]) - limit + streakLimit;
        endStride = x < 0 || x >= 2 * streakLimit;
      }
      if (endStride) {
        if (stride >= 4 || (stride >= 3 && sum == 0)) {
          // The stride must end, collapse what we have, if we have enough (4).
          long count = (sum + stride / 2) / stride;
          if (count == 0) {
            count = 1;
          }
          if (sum == 0) {
            // Don't make an all zeros stride to be upgraded to ones.
            count = 0;
          }
          for (int k = 0; k < stride; ++k) {
            // We don't want to change value at counts[i], that is already belonging to the next
            // stride. Thus - 1.
            counts[offset + i - k - 1] = (int) count;
          }
        }
        stride = 0;
        sum = 0;
        if (i < length - 2) {
          // All interesting strides have a count of at least 4, at least when non-zeros.
          limit =
            mul256(counts[offset + i] + counts[offset + i + 1] + counts[offset + i + 2]) / 3 + 420;
        } else if (i < length) {
          limit = mul256(counts[offset + i]);
        } else {
          limit = 0;
        }
      }
      ++stride;
      if (i != length) {
        sum += u32(counts[offset + i]);
        if (stride >= 4) {
          limit = (256 * sum + stride / 2) / stride;
        }
        if (stride == 4) {
          limit += 120;
        }
      }
    }
  }

  private static long u32(int v) {
    return v & 0xFFFFFFFFL;
  }

  /** Returns 256 * v in unsigned 32-bit arithmetic. */
  private static long mul256(int v) {
    return (v << 8) & 0xFFFFFFFFL;
  }

  /**
   * Decides over the use of run length codes for runs of zero and of non-zero code lengths. Returns
   * bit 0 set for non-zero runs and bit 1 set for zero runs.
   */
  private static int decideOverRleUse(byte[] depth, int depthOffset, int length) {
    int totalRepsZero = 0;
    int totalRepsNonZero = 0;
    int countRepsZero = 1;
    int countRepsNonZero = 1;
    for (int i = 0; i < length;) {
      int value = depth[depthOffset + i];
      int reps = 1;
      for (int k = i + 1; k < length && depth[depthOffset + k] == value; ++k) {
        ++reps;
      }
      if (reps >= 3 && value == 0) {
        totalRepsZero += reps;
        ++countRepsZero;
      }
      if (reps >= 4 && value != 0) {
        totalRepsNonZero += reps;
        ++countRepsNonZero;
      }
      i += reps;
    }
    int result = 0;
    if (totalRepsNonZero > countRepsNonZero * 2) {
      result |= 1;
    }
    if (totalRepsZero > countRepsZero * 2) {
      result |= 2;
    }
    return result;
  }

  /**
   * Writes a Huffman tree from bit depths into the bit stream representation of a Huffman tree.
   * Returns the tree size.
   */
  static int writeHuffmanTree(byte[] depth, int depthOffset, int length, byte[] tree,
    byte[] extraBitsData) {
    int treeSize = 0;
    int previousValue = INITIAL_REPEATED_CODE_LENGTH;
    boolean useRleForNonZero = false;
    boolean useRleForZero = false;
    // Throw away trailing zeros.
    int newLength = length;
    for (int i = 0; i < length; ++i) {
      if (depth[depthOffset + length - i - 1] == 0) {
        --newLength;
      } else {
        break;
      }
    }
    // First gather statistics on if it is a good idea to do RLE.
    if (length > 50) {
      // Find RLE coding for longer codes. Shorter codes seem not to benefit from RLE.
      int use = decideOverRleUse(depth, depthOffset, newLength);
      useRleForNonZero = (use & 1) != 0;
      useRleForZero = (use & 2) != 0;
    }
    // Actual RLE coding.
    for (int i = 0; i < newLength;) {
      int value = depth[depthOffset + i];
      int reps = 1;
      if ((value != 0 && useRleForNonZero) || (value == 0 && useRleForZero)) {
        for (int k = i + 1; k < newLength && depth[depthOffset + k] == value; ++k) {
          ++reps;
        }
      }
      if (value == 0) {
        treeSize = writeHuffmanTreeRepetitionsZeros(reps, treeSize, tree, extraBitsData);
      } else {
        treeSize =
          writeHuffmanTreeRepetitions(previousValue, value, reps, treeSize, tree, extraBitsData);
        previousValue = value;
      }
      i += reps;
    }
    return treeSize;
  }

  private static final int[] REVERSE_LUT = { 0x00, 0x08, 0x04, 0x0C, 0x02, 0x0A, 0x06, 0x0E, 0x01,
    0x09, 0x05, 0x0D, 0x03, 0x0B, 0x07, 0x0F };

  private static int reverseBits(int numBits, int bits) {
    int retval = REVERSE_LUT[bits & 0x0F];
    for (int i = 4; i < numBits; i += 4) {
      retval <<= 4;
      bits = (bits & 0xFFFF) >>> 4;
      retval |= REVERSE_LUT[bits & 0x0F];
    }
    retval >>>= ((0 - numBits) & 0x03);
    return retval & 0xFFFF;
  }

  /** 0..15 are values for bits. */
  private static final int MAX_HUFFMAN_BITS = 16;

  /** Gets the actual bit values for a tree of bit depths. */
  static void convertBitDepthsToSymbols(byte[] depth, int depthOffset, int len, short[] bits,
    int bitsOffset, int[] scratch) {
    // In Brotli, all bit depths are [1..15]; 0 bit depth means that the symbol does not exist.
    // scratch[0, 16) holds the code length counts, scratch[16, 32) the next codes.
    final int nextCode = MAX_HUFFMAN_BITS;
    java.util.Arrays.fill(scratch, 0, MAX_HUFFMAN_BITS, 0);
    int code = 0;
    for (int i = 0; i < len; ++i) {
      ++scratch[depth[depthOffset + i]];
    }
    scratch[0] = 0;
    scratch[nextCode] = 0;
    for (int i = 1; i < MAX_HUFFMAN_BITS; ++i) {
      code = (code + (scratch[i - 1] & 0xFFFF)) << 1;
      scratch[nextCode + i] = code & 0xFFFF;
    }
    for (int i = 0; i < len; ++i) {
      int d = depth[depthOffset + i];
      if (d != 0) {
        bits[bitsOffset + i] = (short) reverseBits(d, scratch[nextCode + d]++ & 0xFFFF);
      }
    }
  }
}
