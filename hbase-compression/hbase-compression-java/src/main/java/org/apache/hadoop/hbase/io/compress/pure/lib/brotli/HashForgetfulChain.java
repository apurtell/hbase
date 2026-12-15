/* Copyright 2016 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit 028fb5a23661f123017c060daa546b55cf4bde29 (v1.2.0),
   file c/enc/hash_forgetful_chain_inc.h (hasher H40).
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * A hash table of chains of positions with the same 4-byte hash key, linked through a bank of 2^16
 * slots that is reused as it wraps, so that old chain links are forgotten. Used for windows of up
 * to 2^16 bytes.
 */
@InterfaceAudience.Private
final class HashForgetfulChain extends Hasher {

  private static final int BUCKET_BITS = 15;
  private static final int BUCKET_SIZE = 1 << BUCKET_BITS;
  private static final int BANK_SIZE = 1 << 16;
  private static final int NUM_LAST_DISTANCES_TO_CHECK = 4;
  /** Addresses that chains never reach, so that new chains end after their first node. */
  private static final int EMPTY_ADDR = 0xCCCCCCCC;

  private final int maxHops;
  private final int[] addr = new int[BUCKET_SIZE];
  private final char[] head = new char[BUCKET_SIZE];
  /** Truncated hash used for quick rejection of "distance cache" candidates. */
  private final byte[] tinyHash = new byte[65536];
  private final char[] slotDelta = new char[BANK_SIZE];
  private final char[] slotNext = new char[BANK_SIZE];
  private int freeSlotIdx;

  HashForgetfulChain(int quality) {
    this.maxHops = (quality > 6 ? 7 : 8) << (quality - 4);
  }

  @Override
  int hashTypeLength() {
    return 4;
  }

  @Override
  int storeLookahead() {
    return 4;
  }

  private static int hashBytes(byte[] data, int i) {
    return (load32(data, i) * HASH_MUL_32) >>> (32 - BUCKET_BITS);
  }

  @Override
  void prepare(boolean oneShot, int inputSize, byte[] data) {
    // Partial preparation is 100 times slower (per socket).
    int partialPrepareThreshold = BUCKET_SIZE >> 6;
    if (oneShot && inputSize <= partialPrepareThreshold) {
      for (int i = 0; i < inputSize; ++i) {
        int bucket = hashBytes(data, i);
        addr[bucket] = EMPTY_ADDR;
        head[bucket] = 0xCCCC;
      }
    } else {
      Arrays.fill(addr, EMPTY_ADDR);
      Arrays.fill(head, (char) 0);
    }
    Arrays.fill(tinyHash, (byte) 0);
    freeSlotIdx = 0;
  }

  @Override
  void store(byte[] data, int mask, int ix) {
    int key = hashBytes(data, ix & mask);
    int idx = freeSlotIdx++ & (BANK_SIZE - 1);
    long delta = ix - (addr[key] & 0xFFFFFFFFL);
    tinyHash[ix & 0xFFFF] = (byte) key;
    if (delta < 0 || delta > 0xFFFF) {
      delta = 0xFFFF;
    }
    slotDelta[idx] = (char) delta;
    slotNext[idx] = head[key];
    addr[key] = ix;
    head[key] = (char) idx;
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
    final int key = hashBytes(data, curIxMasked);
    final byte tiny = (byte) key;
    out.len = 0;
    out.lenCodeDelta = 0;
    // Try last distance first.
    for (int i = 0; i < NUM_LAST_DISTANCES_TO_CHECK; ++i) {
      final int backward = distanceCache[i];
      int prevIx = curIx - backward;
      // For distance code 0 we want to consider 2-byte matches.
      if (i > 0 && tinyHash[prevIx & 0xFFFF] != tiny) {
        continue;
      }
      if (backward <= 0 || backward > curIx || backward > maxBackward) {
        continue;
      }
      prevIx &= mask;
      int len = findMatchLengthWithLimit(data, prevIx, data, curIxMasked, maxLength);
      if (len >= 2) {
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
      long backward = 0;
      int hops = maxHops;
      long delta = curIx - (addr[key] & 0xFFFFFFFFL);
      int slot = head[key];
      while (hops-- > 0) {
        int last = slot;
        backward += delta;
        if (backward < 0 || backward > maxBackward) {
          break;
        }
        int prevIx = (int) (curIx - backward) & mask;
        slot = slotNext[last];
        delta = slotDelta[last];
        // Compare 4 bytes ending at bestLen + 1.
        if (
          curIxMasked + bestLen > mask || prevIx + bestLen > mask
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
      store(data, mask, curIx);
    }
    if (out.score == minScore) {
      searchInStaticDictionary(data, curIxMasked, maxLength, dictionaryDistance, maxDistance, out);
    }
  }
}
