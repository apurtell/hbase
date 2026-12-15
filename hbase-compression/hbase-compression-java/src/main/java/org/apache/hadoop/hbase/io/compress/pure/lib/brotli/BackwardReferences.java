/* Copyright 2013 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit 028fb5a23661f123017c060daa546b55cf4bde29 (v1.2.0),
   files c/enc/backward_references.c and c/enc/backward_references_inc.h.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * Finds backward references with a hasher and lazy matching, and emits them as commands.
 */
@InterfaceAudience.Private
final class BackwardReferences {

  private static final int WINDOW_GAP = 16;
  /** Largest distance that can be expressed, with no postfix bits and no direct codes. */
  static final int MAX_DISTANCE = 0x3FFFFFC;
  private static final long COST_DIFF_LAZY = 175;
  /** Literal spree length after which lookups become sparse, for qualities below 9. */
  private static final int RANDOM_HEURISTICS_WINDOW_SIZE = 64;

  private final Hasher.SearchResult sr = new Hasher.SearchResult();
  private final Hasher.SearchResult sr2 = new Hasher.SearchResult();

  /** Insert length carried to the next call. */
  int lastInsertLen;
  /** Number of commands written by the last call. */
  int numCommandsAdded;
  /** Number of literals counted by the last call. */
  int numLiteralsAdded;

  static int maxBackwardLimit(int lgwin) {
    return (1 << lgwin) - WINDOW_GAP;
  }

  /** Returns the distance code of a distance, using the short codes of the distance cache. */
  static long computeDistanceCode(long distance, long maxDistance, int[] distCache) {
    if (distance <= maxDistance) {
      long distancePlus3 = distance + 3;
      long offset0 = distancePlus3 - distCache[0];
      long offset1 = distancePlus3 - distCache[1];
      if (distance == distCache[0]) {
        return 0;
      } else if (distance == distCache[1]) {
        return 1;
      } else if (offset0 >= 0 && offset0 < 7) {
        return (0x9750468 >> (4 * offset0)) & 0xF;
      } else if (offset1 >= 0 && offset1 < 7) {
        return (0xFDB1ACE >> (4 * offset1)) & 0xF;
      } else if (distance == distCache[2]) {
        return 2;
      } else if (distance == distCache[3]) {
        return 3;
      }
    }
    return distance + Commands.NUM_DISTANCE_SHORT_CODES - 1;
  }

  /**
   * Creates backward references for {@code data[position, position + numBytes)}, appending commands
   * from index {@code firstCommand}. The insert length carried in is {@link #lastInsertLen}; on
   * return it is the insert length carried out.
   */
  void createBackwardReferences(int numBytes, int position, byte[] data, int mask, int lgwin,
    Hasher hasher, int[] distCache, int[] commands, int firstCommand) {
    final int maxBackwardLimit = maxBackwardLimit(lgwin);
    final int hashTypeLength = hasher.hashTypeLength();
    final int storeLookahead = hasher.storeLookahead();
    int insertLength = lastInsertLen;
    final int posEnd = position + numBytes;
    final int storeEnd =
      numBytes >= storeLookahead ? position + numBytes - storeLookahead + 1 : position;
    // For speed up heuristics for random data.
    long applyRandomHeuristics = position + RANDOM_HEURISTICS_WINDOW_SIZE;
    int numCommands = firstCommand;
    int numLiterals = 0;
    hasher.prepareDistanceCache(distCache);
    while (position + hashTypeLength < posEnd) {
      int maxLength = posEnd - position;
      int maxDistance = Math.min(position, maxBackwardLimit);
      int dictionaryStart = Math.min(position, maxBackwardLimit);
      sr.len = 0;
      sr.lenCodeDelta = 0;
      sr.distance = 0;
      sr.score = Hasher.MIN_SCORE;
      hasher.findLongestMatch(data, mask, distCache, position, maxLength, maxDistance,
        dictionaryStart, MAX_DISTANCE, sr);
      if (sr.score > Hasher.MIN_SCORE) {
        // Found a match. Let's look for something even better ahead.
        int delayedBackwardReferencesInRow = 0;
        --maxLength;
        for (;; --maxLength) {
          sr2.len = 0;
          sr2.lenCodeDelta = 0;
          sr2.distance = 0;
          sr2.score = Hasher.MIN_SCORE;
          maxDistance = Math.min(position + 1, maxBackwardLimit);
          dictionaryStart = Math.min(position + 1, maxBackwardLimit);
          hasher.findLongestMatch(data, mask, distCache, position + 1, maxLength, maxDistance,
            dictionaryStart, MAX_DISTANCE, sr2);
          if (sr2.score >= sr.score + COST_DIFF_LAZY) {
            // Ok, let's just write one byte for now and start a match from the next byte.
            ++position;
            ++insertLength;
            sr.copyFrom(sr2);
            if (++delayedBackwardReferencesInRow < 4 && position + hashTypeLength < posEnd) {
              continue;
            }
          }
          break;
        }
        applyRandomHeuristics = position + 2L * sr.len + RANDOM_HEURISTICS_WINDOW_SIZE;
        dictionaryStart = Math.min(position, maxBackwardLimit);
        {
          // The first 16 codes are special short-codes, and the minimum offset is 1.
          long distanceCode = computeDistanceCode(sr.distance, dictionaryStart, distCache);
          if ((sr.distance <= dictionaryStart) && distanceCode > 0) {
            distCache[3] = distCache[2];
            distCache[2] = distCache[1];
            distCache[1] = distCache[0];
            distCache[0] = (int) sr.distance;
            hasher.prepareDistanceCache(distCache);
          }
          Commands.initCommand(commands, numCommands++, 0, 0, insertLength, sr.len, sr.lenCodeDelta,
            distanceCode);
        }
        numLiterals += insertLength;
        insertLength = 0;
        // Put the hash keys into the table, if there are enough bytes left. Depending on the
        // hasher implementation, it can push all positions in the given range or only a subset
        // of them. Avoid hash poisoning with RLE data.
        {
          int rangeStart = position + 2;
          int rangeEnd = Math.min(position + sr.len, storeEnd);
          if (sr.distance < (sr.len >>> 2)) {
            rangeStart = (int) Math.min(rangeEnd,
              Math.max(rangeStart, position + sr.len - (sr.distance << 2)));
          }
          hasher.storeRange(data, mask, rangeStart, rangeEnd);
        }
        position += sr.len;
      } else {
        ++insertLength;
        ++position;
        // If we have not seen matches for a long time, we can skip some match lookups.
        // Unsuccessful match lookups are very very expensive and this kind of a heuristic speeds
        // up compression quite a lot.
        if (position > applyRandomHeuristics) {
          // Going through uncompressible data, jump.
          if (position > applyRandomHeuristics + 4L * RANDOM_HEURISTICS_WINDOW_SIZE) {
            // It is quite a long time since we saw a copy, so we assume that this data is not
            // compressible, and store hashes less often. Hashes of non compressible data are less
            // likely to turn out to be useful in the future, too, so we store less of them to not
            // to flood out the hash table of good compressible data.
            final int margin = Math.max(storeLookahead - 1, 4);
            int posJump = Math.min(position + 16, posEnd - margin);
            for (; position < posJump; position += 4) {
              hasher.store(data, mask, position);
              insertLength += 4;
            }
          } else {
            final int margin = Math.max(storeLookahead - 1, 2);
            int posJump = Math.min(position + 8, posEnd - margin);
            for (; position < posJump; position += 2) {
              hasher.store(data, mask, position);
              insertLength += 2;
            }
          }
        }
      }
    }
    insertLength += posEnd - position;
    lastInsertLen = insertLength;
    numCommandsAdded = numCommands - firstCommand;
    numLiteralsAdded = numLiterals;
  }
}
