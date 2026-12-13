/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (the Huffman tree construction of
 * lib/compress/huf_compress.c).
 * The reference implementation is dual licensed under the BSD license and the
 * GPLv2; this port is derived from it under the terms of the BSD license:
 *
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 *  * Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 *  * Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 *  * Neither the name Facebook, nor Meta, nor the names of its contributors may
 *    be used to endorse or promote products derived from this software without
 *    specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
 * ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.highbit32;

import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFseHuf.HufCTable;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Huffman table construction (HUF_buildCTable_wksp): symbols sorted by decreasing count with the
 * bucket sort of HUF_sort, an unlimited height tree built by HUF_buildTree, code lengths limited by
 * HUF_setMaxHeight, and canonical code values assigned by HUF_buildCTableFromTree. Given the same
 * histogram it produces the same code lengths as the reference, and so the same table description
 * and literals.
 * <p>
 * The node table (nodeElt[]) is kept as parallel arrays. Index 0 is the barrier entry of the
 * reference (huffNode0); node i of the reference is at index i + 1. An instance holds the work
 * space and is reused from block to block; it is not thread safe.
 */
@InterfaceAudience.Private
final class ZstdHufTreeBuilder {

  private static final int HUF_SYMBOLVALUE_MAX = ZstdFseHuf.HUF_SYMBOLVALUE_MAX;
  private static final int HUF_TABLELOG_MAX = ZstdFseHuf.HUF_TABLELOG_MAX;
  private static final int STARTNODE = HUF_SYMBOLVALUE_MAX + 1;
  private static final int NODE_TABLE_SIZE = 2 * (HUF_SYMBOLVALUE_MAX + 1);

  private static final int RANK_POSITION_TABLE_SIZE = 192;
  private static final int RANK_POSITION_MAX_COUNT_LOG = 32;
  private static final int RANK_POSITION_LOG_BUCKETS_BEGIN =
    (RANK_POSITION_TABLE_SIZE - 1) - RANK_POSITION_MAX_COUNT_LOG - 1;
  private static final int RANK_POSITION_DISTINCT_COUNT_CUTOFF =
    RANK_POSITION_LOG_BUCKETS_BEGIN + highbit32(RANK_POSITION_LOG_BUCKETS_BEGIN);
  private static final int INSERTION_SORT_THRESHOLD = 8;
  private static final int NO_SYMBOL = 0xF0F0F0F0;

  // nodeElt fields; counts are unsigned 32-bit values, held in longs
  private final long[] count = new long[NODE_TABLE_SIZE + 1];
  private final int[] parent = new int[NODE_TABLE_SIZE + 1];
  private final int[] symbol = new int[NODE_TABLE_SIZE + 1];
  private final int[] nbBits = new int[NODE_TABLE_SIZE + 1];

  private final int[] rankBase = new int[RANK_POSITION_TABLE_SIZE];
  private final int[] rankCurr = new int[RANK_POSITION_TABLE_SIZE];
  private final int[] rankLast = new int[HUF_TABLELOG_MAX + 2];
  private final int[] nbPerRank = new int[HUF_TABLELOG_MAX + 1];
  private final int[] valPerRank = new int[HUF_TABLELOG_MAX + 1];

  /**
   * HUF_buildCTable_wksp: builds into ct the Huffman table for the histogram, with codes no longer
   * than maxNbBits. At least two symbols must have a non-zero count. Returns the longest code
   * length.
   */
  int build(HufCTable ct, int[] histogram, int maxSymbolValue, int maxNbBits) {
    Arrays.fill(count, 0);
    Arrays.fill(parent, 0);
    Arrays.fill(symbol, 0);
    Arrays.fill(nbBits, 0);
    sort(histogram, maxSymbolValue);
    int nonNullRank = buildTree(maxSymbolValue);
    maxNbBits = setMaxHeight(nonNullRank, maxNbBits);
    if (maxNbBits > HUF_TABLELOG_MAX) {
      throw new IllegalStateException("Huffman code longer than " + HUF_TABLELOG_MAX + " bits");
    }
    buildCTableFromTree(ct, nonNullRank, maxSymbolValue, maxNbBits);
    return maxNbBits;
  }

  /** HUF_getIndex */
  private static int getIndex(long c) {
    return (c < RANK_POSITION_DISTINCT_COUNT_CUTOFF)
      ? (int) c
      : (63 - Long.numberOfLeadingZeros(c)) + RANK_POSITION_LOG_BUCKETS_BEGIN;
  }

  private void swapNodes(int a, int b) {
    long c = count[a];
    count[a] = count[b];
    count[b] = c;
    int t = parent[a];
    parent[a] = parent[b];
    parent[b] = t;
    t = symbol[a];
    symbol[a] = symbol[b];
    symbol[b] = t;
    t = nbBits[a];
    nbBits[a] = nbBits[b];
    nbBits[b] = t;
  }

  /** HUF_insertionSort: by descending count, over table indexes [low, high] */
  private void insertionSort(int low, int high) {
    for (int i = low + 1; i <= high; i++) {
      long keyCount = count[i];
      int keyParent = parent[i];
      int keySymbol = symbol[i];
      int keyNbBits = nbBits[i];
      int j = i - 1;
      while (j >= low && count[j] < keyCount) {
        count[j + 1] = count[j];
        parent[j + 1] = parent[j];
        symbol[j + 1] = symbol[j];
        nbBits[j + 1] = nbBits[j];
        j--;
      }
      count[j + 1] = keyCount;
      parent[j + 1] = keyParent;
      symbol[j + 1] = keySymbol;
      nbBits[j + 1] = keyNbBits;
    }
  }

  /** HUF_quickSortPartition */
  private int quickSortPartition(int low, int high) {
    long pivot = count[high];
    int i = low - 1;
    for (int j = low; j < high; j++) {
      if (count[j] > pivot) {
        i++;
        swapNodes(i, j);
      }
    }
    swapNodes(i + 1, high);
    return i + 1;
  }

  /** HUF_simpleQuickSort, by descending count, over table indexes [low, high] */
  private void simpleQuickSort(int low, int high) {
    if (high - low < INSERTION_SORT_THRESHOLD) {
      insertionSort(low, high);
      return;
    }
    while (low < high) {
      int idx = quickSortPartition(low, high);
      if (idx - low < high - idx) {
        simpleQuickSort(low, idx - 1);
        low = idx + 1;
      } else {
        simpleQuickSort(idx + 1, high);
        high = idx - 1;
      }
    }
  }

  /** HUF_sort: the symbols [0, maxSymbolValue] by decreasing count, into nodes 0 to maxSymbol */
  private void sort(int[] histogram, int maxSymbolValue) {
    int maxSymbolValue1 = maxSymbolValue + 1;
    Arrays.fill(rankBase, 0);
    Arrays.fill(rankCurr, 0);
    for (int n = 0; n < maxSymbolValue1; n++) {
      rankBase[getIndex(histogram[n] & 0xFFFFFFFFL)]++;
    }
    for (int n = RANK_POSITION_TABLE_SIZE - 1; n > 0; n--) {
      rankBase[n - 1] += rankBase[n];
      rankCurr[n - 1] = rankBase[n - 1];
    }
    for (int n = 0; n < maxSymbolValue1; n++) {
      long c = histogram[n] & 0xFFFFFFFFL;
      int r = getIndex(c) + 1;
      int pos = rankCurr[r]++;
      count[pos + 1] = c;
      symbol[pos + 1] = n;
    }
    for (int n = RANK_POSITION_DISTINCT_COUNT_CUTOFF; n < RANK_POSITION_TABLE_SIZE - 1; n++) {
      int bucketSize = rankCurr[n] - rankBase[n];
      int bucketStart = rankBase[n] + 1;
      if (bucketSize > 1) {
        simpleQuickSort(bucketStart, bucketStart + bucketSize - 1);
      }
    }
  }

  /** HUF_buildTree: returns the reference index of the last node with a non-zero count */
  private int buildTree(int maxSymbolValue) {
    // h(i) is the table index of reference node i
    int nodeNb = STARTNODE;
    int nonNullRank = maxSymbolValue;
    while (count[nonNullRank + 1] == 0) {
      nonNullRank--;
    }
    int lowS = nonNullRank;
    int nodeRoot = nodeNb + lowS - 1;
    int lowN = nodeNb;
    count[nodeNb + 1] = count[lowS + 1] + count[lowS];
    parent[lowS + 1] = nodeNb;
    parent[lowS] = nodeNb;
    nodeNb++;
    lowS -= 2;
    for (int n = nodeNb; n <= nodeRoot; n++) {
      count[n + 1] = 1L << 30;
    }
    // barrier entry, before node 0
    count[0] = 1L << 31;

    while (nodeNb <= nodeRoot) {
      int n1 = (count[lowS + 1] < count[lowN + 1]) ? lowS-- : lowN++;
      int n2 = (count[lowS + 1] < count[lowN + 1]) ? lowS-- : lowN++;
      count[nodeNb + 1] = count[n1 + 1] + count[n2 + 1];
      parent[n1 + 1] = nodeNb;
      parent[n2 + 1] = nodeNb;
      nodeNb++;
    }

    nbBits[nodeRoot + 1] = 0;
    for (int n = nodeRoot - 1; n >= STARTNODE; n--) {
      nbBits[n + 1] = nbBits[parent[n + 1] + 1] + 1;
    }
    for (int n = 0; n <= nonNullRank; n++) {
      nbBits[n + 1] = nbBits[parent[n + 1] + 1] + 1;
    }
    return nonNullRank;
  }

  /** HUF_setMaxHeight, over reference node indexes (table index = node + 1) */
  private int setMaxHeight(int lastNonNull, int targetNbBits) {
    final int largestBits = nbBits[lastNonNull + 1];
    if (largestBits <= targetNbBits) {
      return largestBits;
    }
    int totalCost = 0;
    final int baseCost = 1 << (largestBits - targetNbBits);
    int n = lastNonNull;
    while (nbBits[n + 1] > targetNbBits) {
      totalCost += baseCost - (1 << (largestBits - nbBits[n + 1]));
      nbBits[n + 1] = targetNbBits;
      n--;
    }
    while (nbBits[n + 1] == targetNbBits) {
      --n;
    }
    totalCost >>= (largestBits - targetNbBits);

    Arrays.fill(rankLast, NO_SYMBOL);
    {
      int currentNbBits = targetNbBits;
      for (int pos = n; pos >= 0; pos--) {
        if (nbBits[pos + 1] >= currentNbBits) {
          continue;
        }
        currentNbBits = nbBits[pos + 1];
        rankLast[targetNbBits - currentNbBits] = pos;
      }
    }

    while (totalCost > 0) {
      int nBitsToDecrease = highbit32(totalCost) + 1;
      for (; nBitsToDecrease > 1; nBitsToDecrease--) {
        int highPos = rankLast[nBitsToDecrease];
        int lowPos = rankLast[nBitsToDecrease - 1];
        if (highPos == NO_SYMBOL) {
          continue;
        }
        if (lowPos == NO_SYMBOL) {
          break;
        }
        long highTotal = count[highPos + 1];
        long lowTotal = 2 * count[lowPos + 1];
        if (highTotal <= lowTotal) {
          break;
        }
      }
      while (nBitsToDecrease <= HUF_TABLELOG_MAX && rankLast[nBitsToDecrease] == NO_SYMBOL) {
        nBitsToDecrease++;
      }
      totalCost -= 1 << (nBitsToDecrease - 1);
      nbBits[rankLast[nBitsToDecrease] + 1]++;
      if (rankLast[nBitsToDecrease - 1] == NO_SYMBOL) {
        rankLast[nBitsToDecrease - 1] = rankLast[nBitsToDecrease];
      }
      if (rankLast[nBitsToDecrease] == 0) {
        rankLast[nBitsToDecrease] = NO_SYMBOL;
      } else {
        rankLast[nBitsToDecrease]--;
        if (nbBits[rankLast[nBitsToDecrease] + 1] != targetNbBits - nBitsToDecrease) {
          rankLast[nBitsToDecrease] = NO_SYMBOL;
        }
      }
    }

    while (totalCost < 0) {
      if (rankLast[1] == NO_SYMBOL) {
        while (nbBits[n + 1] == targetNbBits) {
          n--;
        }
        nbBits[n + 2]--;
        rankLast[1] = n + 1;
        totalCost++;
        continue;
      }
      nbBits[rankLast[1] + 2]--;
      rankLast[1]++;
      totalCost++;
    }
    return targetNbBits;
  }

  /** HUF_buildCTableFromTree */
  private void buildCTableFromTree(HufCTable ct, int nonNullRank, int maxSymbolValue,
    int maxNbBits) {
    int alphabetSize = maxSymbolValue + 1;
    Arrays.fill(nbPerRank, 0);
    Arrays.fill(valPerRank, 0);
    for (int n = 0; n <= nonNullRank; n++) {
      nbPerRank[nbBits[n + 1]]++;
    }
    int min = 0;
    for (int n = maxNbBits; n > 0; n--) {
      valPerRank[n] = min;
      min += nbPerRank[n];
      min >>>= 1;
    }
    for (int n = 0; n < alphabetSize; n++) {
      ct.nbBits[symbol[n + 1]] = nbBits[n + 1];
    }
    for (int n = 0; n < alphabetSize; n++) {
      ct.value[n] = valPerRank[ct.nbBits[n]]++;
    }
    Arrays.fill(ct.nbBits, alphabetSize, ct.nbBits.length, 0);
    Arrays.fill(ct.value, alphabetSize, ct.value.length, 0);
    ct.tableLog = maxNbBits;
    ct.maxSymbolValue = maxSymbolValue;
  }
}
