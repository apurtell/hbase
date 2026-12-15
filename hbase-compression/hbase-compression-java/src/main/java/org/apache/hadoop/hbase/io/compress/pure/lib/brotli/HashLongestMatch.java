/* Copyright 2010 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit 028fb5a23661f123017c060daa546b55cf4bde29 (v1.2.0),
   files c/enc/hash_longest_match_inc.h and c/enc/hash_longest_match_simd_inc.h (hashers H5
   and H58).
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * A (forgetful) hash table to the data seen by the encoder: a hash map of fixed size to a ring
 * buffer of fixed size per bucket, holding the most recent positions of a 4-byte hash key. It finds
 * the same matches as the reference hasher H58, which rejects candidates early with tags of further
 * hash bits of the same four bytes.
 */
@InterfaceAudience.Private
final class HashLongestMatch extends Hasher {

  private final int bucketSize;
  private final int blockSize;
  private final int hashShift;
  private final int blockMask;
  private final int blockBits;
  private final int numLastDistancesToCheck;
  /** Number of entries in each bucket, wrapping at 16 bits. */
  private final char[] num;
  /** Buckets of blockSize positions each. */
  private final int[] buckets;

  HashLongestMatch(int bucketBits, int blockBits, int numLastDistancesToCheck) {
    this.hashShift = 32 - bucketBits;
    this.bucketSize = 1 << bucketBits;
    this.blockBits = blockBits;
    this.blockSize = 1 << blockBits;
    this.blockMask = blockSize - 1;
    this.numLastDistancesToCheck = numLastDistancesToCheck;
    this.num = new char[bucketSize];
    this.buckets = new int[bucketSize << blockBits];
  }

  @Override
  int hashTypeLength() {
    return 4;
  }

  @Override
  int storeLookahead() {
    return 4;
  }

  private int hashBytes(byte[] data, int i) {
    return (load32(data, i) * HASH_MUL_32) >>> hashShift;
  }

  @Override
  void prepare(boolean oneShot, int inputSize, byte[] data) {
    // Partial preparation is 100 times slower (per socket).
    int partialPrepareThreshold = bucketSize >> 6;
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
    buckets[offset] = ix;
    ++num[key];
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
      if (curIxMasked + bestLen > mask) {
        break;
      }
      if (prevIx + bestLen > mask || data[curIxMasked + bestLen] != data[prevIx + bestLen]) {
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
    // We require matches of len >4, so increase bestLen to 3, so we can compare 4 bytes all the
    // time.
    if (bestLen < 3) {
      bestLen = 3;
    }
    {
      final int key = hashBytes(data, curIxMasked);
      final int bucket = key << blockBits;
      final int n = num[key];
      final int down = (n > blockSize) ? (n - blockSize) : 0;
      for (int i = n; i > down;) {
        int prevIx = buckets[bucket + (--i & blockMask)];
        final int backward = curIx - prevIx;
        if (backward > maxBackward) {
          break;
        }
        prevIx &= mask;
        if (curIxMasked + bestLen > mask) {
          break;
        }
        // Compare 4 bytes ending at bestLen + 1.
        if (
          prevIx + bestLen > mask
            || load32(data, curIxMasked + bestLen - 3) != load32(data, prevIx + bestLen - 3)
        ) {
          continue;
        }
        int len = findMatchLengthWithLimit(data, prevIx, data, curIxMasked, maxLength);
        if (len >= 4) {
          // Comparing for >= 3 does not change the semantics, but just saves for a few
          // unnecessary binary logarithms in backward reference score, since we are not
          // interested in such short matches.
          long score = backwardReferenceScore(len, backward);
          if (bestScore < score) {
            bestScore = score;
            bestLen = len;
            out.len = bestLen;
            out.distance = backward;
            out.score = bestScore;
          }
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
