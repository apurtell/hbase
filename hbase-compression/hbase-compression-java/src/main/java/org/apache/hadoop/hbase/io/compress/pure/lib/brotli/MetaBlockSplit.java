/* Copyright 2015 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit 028fb5a23661f123017c060daa546b55cf4bde29 (v1.2.0),
   files c/enc/metablock.h, c/enc/block_splitter.h and c/enc/histogram.h.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The block splits, context maps and histograms of one meta-block. The arrays are kept and reused
 * from one meta-block to the next.
 */
@InterfaceAudience.Private
final class MetaBlockSplit {

  static final int NUM_LITERAL_SYMBOLS = 256;
  static final int NUM_COMMAND_SYMBOLS = 704;
  /** Distance alphabet size with no postfix bits and no direct codes. */
  static final int NUM_DISTANCE_SYMBOLS = 64;

  /** Block split of one block category (literal, command or distance). */
  static final class BlockSplit {
    /** Amount of distinct types. */
    int numTypes;
    /** Amount of values in types and lengths. */
    int numBlocks;
    byte[] types = new byte[0];
    int[] lengths = new int[0];

    void reset() {
      numTypes = 0;
      numBlocks = 0;
    }

    void ensureCapacity(int n) {
      if (types.length < n) {
        types = Arrays.copyOf(types, Math.max(n, types.length + (types.length >> 1)));
      }
      if (lengths.length < n) {
        lengths = Arrays.copyOf(lengths, Math.max(n, lengths.length + (lengths.length >> 1)));
      }
    }
  }

  final BlockSplit literalSplit = new BlockSplit();
  final BlockSplit commandSplit = new BlockSplit();
  final BlockSplit distanceSplit = new BlockSplit();
  int[] literalContextMap = new int[0];
  int literalContextMapSize;
  int[] distanceContextMap = new int[0];
  int distanceContextMapSize;
  /** Literal histograms, {@link #NUM_LITERAL_SYMBOLS} entries each. */
  int[] literalHistograms = new int[0];
  int literalHistogramsSize;
  /** Command histograms, {@link #NUM_COMMAND_SYMBOLS} entries each. */
  int[] commandHistograms = new int[0];
  int commandHistogramsSize;
  /** Distance histograms, {@link #NUM_DISTANCE_SYMBOLS} entries each. */
  int[] distanceHistograms = new int[0];
  int distanceHistogramsSize;

  void reset() {
    literalSplit.reset();
    commandSplit.reset();
    distanceSplit.reset();
    literalContextMapSize = 0;
    distanceContextMapSize = 0;
    literalHistogramsSize = 0;
    commandHistogramsSize = 0;
    distanceHistogramsSize = 0;
  }

  static int[] ensure(int[] a, int n) {
    if (a.length < n) {
      return new int[Math.max(n, a.length + (a.length >> 1))];
    }
    return a;
  }
}
