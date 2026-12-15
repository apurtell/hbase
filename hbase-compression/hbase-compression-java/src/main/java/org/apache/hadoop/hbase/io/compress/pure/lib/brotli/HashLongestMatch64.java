/* Copyright 2010 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit ed738e842d2fbdf2d6459e39267a633c4a9b2f5d (v1.1.0),
   file c/enc/hash_longest_match64_inc.h (hasher H6).
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * A (forgetful) hash table to the data seen by the encoder, as {@link HashLongestMatch} but with a
 * hash of 5 bytes computed with 64-bit arithmetic, and 2^15 buckets.
 */
@InterfaceAudience.Private
final class HashLongestMatch64 extends Hasher {

  private static final int BUCKET_BITS = 15;

  private final int blockSize;
  private final long hashMul;
  private final int blockMask;
  private final int blockBits;
  private final int numLastDistancesToCheck;
  /** Number of entries in each bucket, wrapping at 16 bits. */
  private final char[] num;
  /** Buckets of blockSize positions each. */
  private final int[] buckets;

  HashLongestMatch64(int blockBits, int numLastDistancesToCheck) {
    this.hashMul = HASH_MUL_64 << (64 - 5 * 8);
    this.blockBits = blockBits;
    this.blockSize = 1 << blockBits;
    this.blockMask = blockSize - 1;
    this.numLastDistancesToCheck = numLastDistancesToCheck;
    this.num = new char[1 << BUCKET_BITS];
    this.buckets = new int[(1 << BUCKET_BITS) << blockBits];
  }

  @Override
  int hashTypeLength() {
    return 8;
  }

  @Override
  int storeLookahead() {
    return 8;
  }

  private int hashBytes(byte[] data, int i) {
    return (int) ((load64(data, i) * hashMul) >>> (64 - BUCKET_BITS));
  }

  @Override
  void prepare(boolean oneShot, int inputSize, byte[] data) {
    // Partial preparation is 100 times slower (per socket).
    int partialPrepareThreshold = (1 << BUCKET_BITS) >> 6;
    if (oneShot && inputSize <= partialPrepareThreshold) {
      for (int i = 0; i < inputSize; ++i) {
        num[hashBytes(data, i)] = 0;
      }
    } else {
      Arrays.fill(num, (char) 0);
    }
  }

  @Override
  void store(byte[] data, int mask, int ix) {
    int key = hashBytes(data, ix & mask);
    int minorIx = num[key] & blockMask;
    int offset = minorIx + (key << blockBits);
    ++num[key];
    buckets[offset] = ix;
  }

  @Override
  void prepareDistanceCache(int[] distanceCache) {
    // Only the last four distances are checked.
  }

  @Override
  void findLongestMatch(byte[] data, int mask, int[] distanceCache, int curIx, int maxLength,
    int maxBackward, int dictionaryDistance, int maxDistance, SearchResult out) {
    final int curIxMasked = curIx & mask;
    // Don't accept a short copy from far away.
    final long minScore = out.score;
    long bestScore = out.score;
    int bestLen = out.len;
    out.len = 0;
    out.lenCodeDelta = 0;
    // Try last distance first.
    for (int i = 0; i < numLastDistancesToCheck; ++i) {
      final int backward = distanceCache[i];
      if (backward <= 0 || backward > curIx) {
        continue;
      }
      if (backward > maxBackward) {
        continue;
      }
      int prevIx = (curIx - backward) & mask;
      if (
        curIxMasked + bestLen > mask || prevIx + bestLen > mask
          || data[curIxMasked + bestLen] != data[prevIx + bestLen]
      ) {
        continue;
      }
      int len = findMatchLengthWithLimit(data, prevIx, data, curIxMasked, maxLength);
      if (len >= 3 || (len == 2 && i < 2)) {
        // Comparing for >= 2 does not change the semantics, but just saves for a few unnecessary
        // binary logarithms in backward reference score, since we are not interested in such
        // short matches.
        long score = backwardReferenceScoreUsingLastDistance(len);
        if (bestScore < score) {
          if (i != 0) {
            score -= backwardReferencePenaltyUsingLastDistance(i);
          }
          if (bestScore < score) {
            bestScore = score;
            bestLen = len;
            out.len = bestLen;
            out.distance = backward;
            out.score = bestScore;
          }
        }
      }
    }
    {
      final int key = hashBytes(data, curIxMasked);
      final int bucket = key << blockBits;
      final int n = num[key];
      final int down = (n > blockSize) ? (n - blockSize) : 0;
      final int first4 = load32(data, curIxMasked);
      final int maxLengthM4 = maxLength - 4;
      for (int i = n; i > down;) {
        int prevIx = buckets[bucket + (--i & blockMask)];
        final int backward = curIx - prevIx;
        if (backward > maxBackward) {
          break;
        }
        prevIx &= mask;
        if (
          curIxMasked + bestLen > mask || prevIx + bestLen > mask
            || data[curIxMasked + bestLen] != data[prevIx + bestLen]
        ) {
          continue;
        }
        if (first4 != load32(data, prevIx)) {
          continue;
        }
        int len =
          findMatchLengthWithLimit(data, prevIx + 4, data, curIxMasked + 4, maxLengthM4) + 4;
        long score = backwardReferenceScore(len, backward);
        if (bestScore < score) {
          bestScore = score;
          bestLen = len;
          out.len = bestLen;
          out.distance = backward;
          out.score = bestScore;
        }
      }
      buckets[bucket + (n & blockMask)] = curIx;
      num[key] = (char) (n + 1);
    }
    if (minScore == out.score) {
      searchInStaticDictionary(data, curIxMasked, maxLength, dictionaryDistance, maxDistance, out);
    }
  }
}
