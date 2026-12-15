/* Copyright 2010 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit 028fb5a23661f123017c060daa546b55cf4bde29 (v1.2.0),
   file c/enc/hash_longest_match64_simd_inc.h (hasher H68).
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * A (forgetful) hash table to the data seen by the encoder: 2^15 buckets of a hash of 5 bytes
 * computed with 64-bit arithmetic, each a ring buffer of the most recent positions with that hash,
 * and an 8-bit tag of further hash bits per position for quick rejection of candidates.
 */
@InterfaceAudience.Private
final class HashLongestMatch64 extends Hasher {

  private static final int BUCKET_BITS = 15;
  private static final int TAG_HASH_BITS = 8;
  private static final int TAG_HASH_MASK = (1 << TAG_HASH_BITS) - 1;

  private final int blockSize;
  private final long hashMul;
  private final int blockMask;
  private final int blockBits;
  private final int numLastDistancesToCheck;
  /**
   * 65535 minus the number of entries stored in each bucket, wrapping at 16 bits. Entries are
   * stored at decreasing indexes, so the newest entry is at index {@code (num + 1) & blockMask}.
   */
  private final char[] num;
  /** Tags of the entries in the buckets. */
  private final byte[] tags;
  /** Buckets of blockSize positions each. */
  private final int[] buckets;

  HashLongestMatch64(int blockBits, int numLastDistancesToCheck) {
    this.hashMul = HASH_MUL_64 << (64 - 5 * 8);
    this.blockBits = blockBits;
    this.blockSize = 1 << blockBits;
    this.blockMask = blockSize - 1;
    this.numLastDistancesToCheck = numLastDistancesToCheck;
    this.num = new char[1 << BUCKET_BITS];
    this.tags = new byte[(1 << BUCKET_BITS) << blockBits];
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

  /** Returns the bucket key in the high bits and the tag in the low TAG_HASH_BITS bits. */
  private int hashBytes(byte[] data, int i) {
    return (int) ((load64(data, i) * hashMul) >>> (64 - BUCKET_BITS - TAG_HASH_BITS));
  }

  @Override
  void prepare(boolean oneShot, int inputSize, byte[] data) {
    // Partial preparation is 100 times slower (per socket).
    int partialPrepareThreshold = (1 << BUCKET_BITS) >> 6;
    if (oneShot && inputSize <= partialPrepareThreshold) {
      for (int i = 0; i < inputSize; ++i) {
        num[hashBytes(data, i) >>> TAG_HASH_BITS] = 65535;
      }
    } else {
      Arrays.fill(num, (char) 65535);
    }
  }

  @Override
  void store(byte[] data, int mask, int ix) {
    final int hash = hashBytes(data, ix & mask);
    final int key = hash >>> TAG_HASH_BITS;
    final int minorIx = num[key] & blockMask;
    final int offset = minorIx + (key << blockBits);
    --num[key];
    buckets[offset] = ix;
    tags[offset] = (byte) hash;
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
    final int hash = hashBytes(data, curIxMasked);
    final int key = hash >>> TAG_HASH_BITS;
    final int bucket = key << blockBits;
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
      final byte tag = (byte) (hash & TAG_HASH_MASK);
      final int first4 = load32(data, curIxMasked);
      final int maxLengthM4 = maxLength - 4;
      final int n0 = num[key];
      final int head = (n0 + 1) & blockMask;
      // Only the slots written so far hold entries.
      final int stored = (65535 - n0) & 0xFFFF;
      final int count = blockSize > stored ? stored : blockSize;
      for (int k = 0; k < count; ++k) {
        final int rbIndex = (head + k) & blockMask;
        if (tags[bucket + rbIndex] != tag) {
          continue;
        }
        int prevIx = buckets[bucket + rbIndex];
        final int backward = curIx - prevIx;
        if (backward > maxBackward) {
          break;
        }
        prevIx &= mask;
        if (curIxMasked + bestLen > mask) {
          break;
        }
        if (
          prevIx + bestLen > mask
            || load32(data, curIxMasked + bestLen - 3) != load32(data, prevIx + bestLen - 3)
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
      buckets[bucket + (n0 & blockMask)] = curIx;
      tags[bucket + (n0 & blockMask)] = tag;
      num[key] = (char) (n0 - 1);
    }
    if (minScore == out.score) {
      searchInStaticDictionary(data, curIxMasked, maxLength, dictionaryDistance, maxDistance, out);
    }
  }
}
