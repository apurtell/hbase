/* Copyright 2010 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit 028fb5a23661f123017c060daa546b55cf4bde29 (v1.2.0),
   files c/enc/hash.h, c/enc/hash_base.h and c/enc/find_match_length.h.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.nio.ByteBuffer;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * A hash table over the data seen by the encoder, to find backward references to previous data, and
 * the search in the static dictionary common to all hashers.
 */
@InterfaceAudience.Private
abstract class Hasher {

  static final int HASH_MUL_32 = 0x1E35A7BD;
  static final long HASH_MUL_64 = 0x1FE35A7BD3579BD3L;

  static final long LITERAL_BYTE_SCORE = 135;
  static final long DISTANCE_BIT_PENALTY = 30;
  /** Score must be positive after applying maximal penalty. */
  static final long SCORE_BASE = DISTANCE_BIT_PENALTY * 8 * 8;
  /** Minimum score to accept a backward reference. */
  static final long MIN_SCORE = SCORE_BASE + 100;

  private static final int CUTOFF_TRANSFORMS_COUNT = 10;
  private static final long CUTOFF_TRANSFORMS = 0x071B520ADA2D3200L;

  /** The words of the static dictionary. */
  static final byte[] DICTIONARY_WORDS;

  static {
    ByteBuffer d = Dictionary.getData().duplicate();
    d.position(0);
    DICTIONARY_WORDS = new byte[d.remaining()];
    d.get(DICTIONARY_WORDS);
  }

  /** Result of a search for a backward reference. */
  static final class SearchResult {
    int len;
    long distance;
    long score;
    /** Copy length code minus copy length. */
    int lenCodeDelta;

    void copyFrom(SearchResult o) {
      len = o.len;
      distance = o.distance;
      score = o.score;
      lenCodeDelta = o.lenCodeDelta;
    }
  }

  private long dictNumLookups;
  private long dictNumMatches;

  /** Number of bytes hashed at a position. */
  abstract int hashTypeLength();

  /** Number of bytes after a position that must be present to store it. */
  abstract int storeLookahead();

  /**
   * Prepares the table for a new stream whose first input block of {@code inputSize} bytes is at
   * the start of {@code data}.
   */
  abstract void prepare(boolean oneShot, int inputSize, byte[] data);

  /** Stores position {@code ix}. */
  abstract void store(byte[] data, int mask, int ix);

  /** Prepares the distance cache before searches with it. */
  abstract void prepareDistanceCache(int[] distanceCache);

  /**
   * Finds the longest backward match of {@code data[curIx & mask]} up to {@code maxLength} bytes
   * and no further than {@code maxBackward}, then stores position curIx. Updates {@code out} only
   * if a better match is found.
   */
  abstract void findLongestMatch(byte[] data, int mask, int[] distanceCache, int curIx,
    int maxLength, int maxBackward, int dictionaryDistance, int maxDistance, SearchResult out);

  void storeRange(byte[] data, int mask, int ixStart, int ixEnd) {
    for (int i = ixStart; i < ixEnd; ++i) {
      store(data, mask, i);
    }
  }

  void stitchToPreviousBlock(int numBytes, int position, byte[] data, int mask) {
    if (numBytes >= hashTypeLength() - 1 && position >= 3) {
      // Prepare the hashes for three last bytes of the last write. These could not be calculated
      // before, since they require knowledge of both the previous and the current block.
      store(data, mask, position - 3);
      store(data, mask, position - 2);
      store(data, mask, position - 1);
    }
  }

  /** Resets the static dictionary statistics for a new stream. */
  void resetDictionaryStatistics() {
    dictNumLookups = 0;
    dictNumMatches = 0;
  }

  static int load32(byte[] b, int i) {
    return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8) | ((b[i + 2] & 0xFF) << 16)
      | ((b[i + 3] & 0xFF) << 24);
  }

  static long load64(byte[] b, int i) {
    return (load32(b, i) & 0xFFFFFFFFL) | ((long) load32(b, i + 4) << 32);
  }

  static int hash14(byte[] data, int i) {
    return (load32(data, i) * HASH_MUL_32) >>> (32 - 14);
  }

  /** Returns the length of the common prefix of s1[i1..] and s2[i2..], at most limit. */
  static int findMatchLengthWithLimit(byte[] s1, int i1, byte[] s2, int i2, int limit) {
    int matched = 0;
    while (matched + 8 <= limit) {
      long x = load64(s2, i2 + matched) ^ load64(s1, i1 + matched);
      if (x != 0) {
        return matched + (Long.numberOfTrailingZeros(x) >>> 3);
      }
      matched += 8;
    }
    while (matched < limit && s1[i1 + matched] == s2[i2 + matched]) {
      ++matched;
    }
    return matched;
  }

  static long backwardReferenceScore(int copyLength, long backwardReferenceOffset) {
    return SCORE_BASE + LITERAL_BYTE_SCORE * copyLength
      - DISTANCE_BIT_PENALTY * FastLog.log2FloorNonZero(backwardReferenceOffset);
  }

  static long backwardReferenceScoreUsingLastDistance(int copyLength) {
    return LITERAL_BYTE_SCORE * copyLength + SCORE_BASE + 15;
  }

  static long backwardReferencePenaltyUsingLastDistance(int distanceShortCode) {
    return 39 + ((0x1CA10 >> (distanceShortCode & 0xE)) & 0xE);
  }

  private static boolean testStaticDictionaryItem(int len, int wordIdx, byte[] data, int dataIx,
    int maxLength, long maxBackward, long maxDistance, SearchResult out) {
    if (len > maxLength) {
      return false;
    }
    int offset = Dictionary.offset(len) + len * wordIdx;
    int matchlen = findMatchLengthWithLimit(data, dataIx, DICTIONARY_WORDS, offset, len);
    if (matchlen + CUTOFF_TRANSFORMS_COUNT <= len || matchlen == 0) {
      return false;
    }
    int cut = len - matchlen;
    long transformId = (cut << 2) + ((CUTOFF_TRANSFORMS >>> (cut * 6)) & 0x3F);
    long backward = maxBackward + 1 + wordIdx + (transformId << Dictionary.sizeBits(len));
    if (backward > maxDistance) {
      return false;
    }
    long score = backwardReferenceScore(matchlen, backward);
    if (score < out.score) {
      return false;
    }
    out.len = matchlen;
    out.lenCodeDelta = len - matchlen;
    out.distance = backward;
    out.score = score;
    return true;
  }

  final void searchInStaticDictionary(byte[] data, int dataIx, int maxLength, long maxBackward,
    long maxDistance, SearchResult out) {
    if (dictNumMatches < (dictNumLookups >>> 7)) {
      return;
    }
    int key = hash14(data, dataIx) << 1;
    for (int i = 0; i < 2; ++i, ++key) {
      dictNumLookups++;
      int len = DictionaryHash.LENGTHS[key];
      if (len != 0) {
        boolean itemMatches = testStaticDictionaryItem(len, DictionaryHash.WORDS[key], data, dataIx,
          maxLength, maxBackward, maxDistance, out);
        if (itemMatches) {
          dictNumMatches++;
        }
      }
    }
  }
}
