/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (lib/compress/fse_compress.c, hist.c,
 * huf_compress.c and lib/common/bitstream.h).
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
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.writeLE16;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Entropy coding primitives for the ported Zstandard compressor: the backward bit stream writer,
 * histograms, FSE table normalization, description and encoding tables, and Huffman table
 * construction, description and encoding. Formats follow RFC 8878; table construction and the
 * selection heuristics follow the reference implementation.
 */
@InterfaceAudience.Private
final class ZstdFseHuf {

  static final int FSE_MIN_TABLELOG = 5;
  static final int FSE_MAX_TABLELOG = 12;
  static final int FSE_DEFAULT_TABLELOG = 11;
  static final int HUF_TABLELOG_MAX = 12;
  static final int HUF_SYMBOLVALUE_MAX = 255;
  private static final int MAX_FSE_TABLELOG_FOR_HUFF_HEADER = 6;

  private ZstdFseHuf() {
  }

  // ------------------------------------------------------------------------------------------
  // Bit stream writer (BIT_CStream_t): bits are appended from the least significant end, and the
  // stream is closed with a single 1 bit so a reader can find its end.
  // ------------------------------------------------------------------------------------------

  static final class BitWriter {
    private byte[] out;
    private int start;
    private int limit;
    private int pos;
    private long container;
    private int bitCount;
    private boolean overflow;

    /** BIT_initCStream: starts a new stream at out[start], with capacity bytes of room. */
    BitWriter init(byte[] out, int start, int capacity) {
      this.out = out;
      this.start = start;
      this.limit = start + capacity;
      this.pos = start;
      this.container = 0;
      this.bitCount = 0;
      this.overflow = false;
      return this;
    }

    void addBits(long value, int nbBits) {
      if (nbBits == 0) {
        return;
      }
      if (bitCount + nbBits > 64) {
        flush();
      }
      container |= (value & ((1L << nbBits) - 1)) << bitCount;
      bitCount += nbBits;
    }

    void flush() {
      while (bitCount >= 8) {
        if (pos >= limit) {
          overflow = true;
          container >>>= 8;
          bitCount -= 8;
          continue;
        }
        out[pos++] = (byte) container;
        container >>>= 8;
        bitCount -= 8;
      }
    }

    /** BIT_closeCStream: returns the stream size, or 0 if it does not fit. */
    int close() {
      addBits(1, 1);
      flush();
      if (bitCount > 0) {
        if (pos >= limit) {
          return 0;
        }
        out[pos++] = (byte) container;
        container = 0;
        bitCount = 0;
      }
      if (overflow) {
        return 0;
      }
      return pos - start;
    }
  }

  // ------------------------------------------------------------------------------------------
  // Histograms (hist.c)
  // ------------------------------------------------------------------------------------------

  /** HIST_count_simple over bytes: fills count, returns the largest count. maxSymbol[0] in/out. */
  static int histCount(int[] count, int[] maxSymbolValue, byte[] src, int off, int len) {
    int max = maxSymbolValue[0];
    Arrays.fill(count, 0, max + 1, 0);
    if (len == 0) {
      maxSymbolValue[0] = 0;
      return 0;
    }
    for (int i = off; i < off + len; i++) {
      count[src[i] & 0xFF]++;
    }
    while (count[max] == 0) {
      max--;
    }
    maxSymbolValue[0] = max;
    int largest = 0;
    for (int s = 0; s <= max; s++) {
      largest = Math.max(largest, count[s]);
    }
    return largest;
  }

  // ------------------------------------------------------------------------------------------
  // FSE
  // ------------------------------------------------------------------------------------------

  /** An FSE compression table (FSE_CTable). */
  static final class FseCTable {
    int tableLog;
    int maxSymbolValue;
    short[] norm = new short[ZstdCompressInternal.MAX_SEQ + 1];
    char[] stateTable = new char[1 << FSE_MAX_TABLELOG];
    int[] deltaNbBits = new int[HUF_SYMBOLVALUE_MAX + 1];
    int[] deltaFindState = new int[HUF_SYMBOLVALUE_MAX + 1];
    boolean rle;

    void copyFrom(FseCTable o) {
      tableLog = o.tableLog;
      maxSymbolValue = o.maxSymbolValue;
      rle = o.rle;
      System.arraycopy(o.norm, 0, norm, 0, norm.length);
      System.arraycopy(o.stateTable, 0, stateTable, 0, 1 << o.tableLog);
      System.arraycopy(o.deltaNbBits, 0, deltaNbBits, 0, o.maxSymbolValue + 1);
      System.arraycopy(o.deltaFindState, 0, deltaFindState, 0, o.maxSymbolValue + 1);
    }
  }

  /** An FSE encoder state (FSE_CState_t). */
  static final class FseCState {
    long value;
    FseCTable table;

    /** FSE_initCState2: initialize the state with the first symbol to encode. */
    void init(FseCTable ct, int symbol) {
      table = ct;
      int nbBitsOut = (ct.deltaNbBits[symbol] + (1 << 15)) >>> 16;
      int v = (nbBitsOut << 16) - ct.deltaNbBits[symbol];
      value = ct.stateTable[(v >>> nbBitsOut) + ct.deltaFindState[symbol]];
    }

    /** FSE_encodeSymbol */
    void encode(BitWriter bitC, int symbol) {
      int nbBitsOut = (int) ((value + table.deltaNbBits[symbol]) >>> 16);
      bitC.addBits(value, nbBitsOut);
      value = table.stateTable[(int) (value >>> nbBitsOut) + table.deltaFindState[symbol]];
    }

    /** FSE_flushCState */
    void flush(BitWriter bitC) {
      bitC.addBits(value, table.tableLog);
      bitC.flush();
    }
  }

  /** FSE_buildCTable_wksp */
  static void fseBuildCTable(FseCTable ct, short[] normalizedCounter, int maxSymbolValue,
    int tableLog, ZstdEntropyWorkspace ws) {
    int tableSize = 1 << tableLog;
    int tableMask = tableSize - 1;
    int step = (tableSize >>> 1) + (tableSize >>> 3) + 3;
    int maxSV1 = maxSymbolValue + 1;
    int[] cumul = ws.cumul;
    int[] tableSymbol = ws.tableSymbol;
    int highThreshold = tableSize - 1;

    ct.tableLog = tableLog;
    ct.maxSymbolValue = maxSymbolValue;
    ct.rle = false;
    Arrays.fill(ct.norm, (short) 0);
    System.arraycopy(normalizedCounter, 0, ct.norm, 0, maxSV1);

    cumul[0] = 0;
    for (int u = 1; u <= maxSV1; u++) {
      if (normalizedCounter[u - 1] == -1) {
        cumul[u] = cumul[u - 1] + 1;
        tableSymbol[highThreshold--] = u - 1;
      } else {
        cumul[u] = cumul[u - 1] + normalizedCounter[u - 1];
      }
    }
    cumul[maxSV1] = tableSize + 1;

    // spread symbols
    int position = 0;
    for (int symbol = 0; symbol < maxSV1; symbol++) {
      int freq = normalizedCounter[symbol];
      for (int n = 0; n < freq; n++) {
        tableSymbol[position] = symbol;
        position = (position + step) & tableMask;
        while (position > highThreshold) {
          position = (position + step) & tableMask;
        }
      }
    }

    // state table, sorted by symbol
    for (int u = 0; u < tableSize; u++) {
      int s = tableSymbol[u];
      ct.stateTable[cumul[s]++] = (char) (tableSize + u);
    }

    // symbol transformation table
    int total = 0;
    for (int s = 0; s <= maxSymbolValue; s++) {
      int nc = normalizedCounter[s];
      if (nc == 0) {
        ct.deltaNbBits[s] = ((tableLog + 1) << 16) - (1 << tableLog);
        ct.deltaFindState[s] = 0;
      } else if (nc == -1 || nc == 1) {
        ct.deltaNbBits[s] = (tableLog << 16) - (1 << tableLog);
        ct.deltaFindState[s] = total - 1;
        total++;
      } else {
        int maxBitsOut = tableLog - highbit32(nc - 1);
        int minStatePlus = nc << maxBitsOut;
        ct.deltaNbBits[s] = (maxBitsOut << 16) - minStatePlus;
        ct.deltaFindState[s] = total - nc;
        total += nc;
      }
    }
  }

  /** FSE_buildCTable_rle */
  static void fseBuildCTableRle(FseCTable ct, int symbolValue) {
    ct.tableLog = 0;
    ct.maxSymbolValue = symbolValue;
    ct.rle = true;
    Arrays.fill(ct.norm, (short) 0);
    ct.norm[symbolValue] = 1;
    ct.stateTable[0] = 0;
    ct.stateTable[1] = 0;
    Arrays.fill(ct.deltaNbBits, 0, symbolValue + 1, 0);
    Arrays.fill(ct.deltaFindState, 0, symbolValue + 1, 0);
  }

  private static int fseMinTableLog(int srcSize, int maxSymbolValue) {
    int minBitsSrc = highbit32(srcSize) + 1;
    int minBitsSymbols = highbit32(maxSymbolValue) + 2;
    return Math.min(minBitsSrc, minBitsSymbols);
  }

  /** FSE_optimalTableLog_internal */
  static int fseOptimalTableLog(int maxTableLog, int srcSize, int maxSymbolValue, int minus) {
    int maxBitsSrc = highbit32(srcSize - 1) - minus;
    int tableLog = maxTableLog;
    int minBits = fseMinTableLog(srcSize, maxSymbolValue);
    if (tableLog == 0) {
      tableLog = FSE_DEFAULT_TABLELOG;
    }
    if (maxBitsSrc < tableLog) {
      tableLog = maxBitsSrc;
    }
    if (minBits > tableLog) {
      tableLog = minBits;
    }
    if (tableLog < FSE_MIN_TABLELOG) {
      tableLog = FSE_MIN_TABLELOG;
    }
    if (tableLog > FSE_MAX_TABLELOG) {
      tableLog = FSE_MAX_TABLELOG;
    }
    return tableLog;
  }

  static int fseOptimalTableLog(int maxTableLog, int srcSize, int maxSymbolValue) {
    return fseOptimalTableLog(maxTableLog, srcSize, maxSymbolValue, 2);
  }

  // thresholds, in units of 2^-20, above which a small probability is rounded up
  private static final long[] RTB_TABLE =
    { 0, 473195, 504333, 520860, 550000, 700000, 750000, 830000 };

  /**
   * FSE_normalizeCount: scales count[0..maxSymbolValue], whose sum is total, to a distribution
   * summing to 1 << tableLog. Symbols with a count at or below total >> tableLog get the low
   * probability marker -1 when useLowProbCount is set, else 1.
   */
  static void fseNormalizeCount(short[] norm, int tableLog, int[] count, int total,
    int maxSymbolValue, boolean useLowProbCount) {
    short lowProbCount = (short) (useLowProbCount ? -1 : 1);
    int scale = 62 - tableLog;
    long step = Long.divideUnsigned(1L << 62, total);
    long vStep = 1L << (scale - 20);
    int stillToDistribute = 1 << tableLog;
    int largest = 0;
    short largestP = 0;
    int lowThreshold = total >>> tableLog;

    for (int s = 0; s <= maxSymbolValue; s++) {
      if (count[s] == total) {
        // single symbol: handled as RLE by the callers
        norm[s] = (short) (1 << tableLog);
        return;
      }
      if (count[s] == 0) {
        norm[s] = 0;
        continue;
      }
      if (count[s] <= lowThreshold) {
        norm[s] = lowProbCount;
        stillToDistribute--;
      } else {
        long scaled = count[s] * step;
        short proba = (short) (scaled >>> scale);
        if (proba < 8) {
          long restToBeat = vStep * RTB_TABLE[proba];
          if (scaled - ((long) proba << scale) > restToBeat) {
            proba++;
          }
        }
        if (proba > largestP) {
          largestP = proba;
          largest = s;
        }
        norm[s] = proba;
        stillToDistribute -= proba;
      }
    }
    if (-stillToDistribute >= (norm[largest] >> 1)) {
      normalizeFallback(norm, tableLog, count, total, maxSymbolValue, lowProbCount);
    } else {
      norm[largest] += (short) stillToDistribute;
    }
  }

  /**
   * Secondary normalization, used when the proportional scaling above would take too much from the
   * most probable symbol: the small symbols get the minimum, and the rest of the table is shared by
   * the others in proportion to their counts.
   */
  private static void normalizeFallback(short[] norm, int tableLog, int[] count, int total,
    int maxSymbolValue, short lowProbCount) {
    final short notYetAssigned = -2;
    int distributed = 0;
    int lowThreshold = total >>> tableLog;
    int lowOne = (int) (((long) total * 3) >>> (tableLog + 1));
    long remainingTotal = total;
    for (int s = 0; s <= maxSymbolValue; s++) {
      if (count[s] == 0) {
        norm[s] = 0;
      } else if (count[s] <= lowThreshold) {
        norm[s] = lowProbCount;
        distributed++;
        remainingTotal -= count[s];
      } else if (count[s] <= lowOne) {
        norm[s] = 1;
        distributed++;
        remainingTotal -= count[s];
      } else {
        norm[s] = notYetAssigned;
      }
    }
    int toDistribute = (1 << tableLog) - distributed;
    if (toDistribute == 0) {
      return;
    }
    if (remainingTotal / toDistribute > lowOne) {
      lowOne = (int) ((remainingTotal * 3) / (toDistribute * 2L));
      for (int s = 0; s <= maxSymbolValue; s++) {
        if (norm[s] == notYetAssigned && count[s] <= lowOne) {
          norm[s] = 1;
          distributed++;
          remainingTotal -= count[s];
        }
      }
      toDistribute = (1 << tableLog) - distributed;
    }
    if (distributed == maxSymbolValue + 1) {
      int maxV = 0;
      int maxC = 0;
      for (int s = 0; s <= maxSymbolValue; s++) {
        if (count[s] > maxC) {
          maxV = s;
          maxC = count[s];
        }
      }
      norm[maxV] += (short) toDistribute;
      return;
    }
    if (remainingTotal == 0) {
      for (int s = 0; toDistribute > 0; s = (s + 1) % (maxSymbolValue + 1)) {
        if (norm[s] > 0) {
          toDistribute--;
          norm[s]++;
        }
      }
      return;
    }
    int vStepLog = 62 - tableLog;
    long mid = (1L << (vStepLog - 1)) - 1;
    long rStep = Long.divideUnsigned(((1L << vStepLog) * toDistribute) + mid, remainingTotal);
    long tmpTotal = mid;
    for (int s = 0; s <= maxSymbolValue; s++) {
      if (norm[s] == notYetAssigned) {
        long end = tmpTotal + (count[s] * rStep);
        int sStart = (int) (tmpTotal >>> vStepLog);
        int sEnd = (int) (end >>> vStepLog);
        norm[s] = (short) Math.max(1, sEnd - sStart);
        tmpTotal = end;
      }
    }
  }

  /** FSE_writeNCount: writes the table description, returns its size, or -1 if it does not fit. */
  static int fseWriteNCount(byte[] out, int start, int capacity, short[] normalizedCounter,
    int maxSymbolValue, int tableLog) {
    int oend = start + capacity;
    int op = start;
    int tableSize = 1 << tableLog;
    long bitStream = 0;
    int bitCount = 0;
    int symbol = 0;
    int alphabetSize = maxSymbolValue + 1;
    boolean previousIs0 = false;

    bitStream += (long) (tableLog - FSE_MIN_TABLELOG) << bitCount;
    bitCount += 4;
    int remaining = tableSize + 1;
    int threshold = tableSize;
    int nbBits = tableLog + 1;

    while (symbol < alphabetSize && remaining > 1) {
      if (previousIs0) {
        int startSym = symbol;
        while (symbol < alphabetSize && normalizedCounter[symbol] == 0) {
          symbol++;
        }
        if (symbol == alphabetSize) {
          break;
        }
        while (symbol >= startSym + 24) {
          startSym += 24;
          bitStream += 0xFFFFL << bitCount;
          if (op + 2 > oend) {
            return -1;
          }
          out[op] = (byte) bitStream;
          out[op + 1] = (byte) (bitStream >>> 8);
          op += 2;
          bitStream >>>= 16;
        }
        while (symbol >= startSym + 3) {
          startSym += 3;
          bitStream += 3L << bitCount;
          bitCount += 2;
        }
        bitStream += (long) (symbol - startSym) << bitCount;
        bitCount += 2;
        if (bitCount > 16) {
          if (op + 2 > oend) {
            return -1;
          }
          out[op] = (byte) bitStream;
          out[op + 1] = (byte) (bitStream >>> 8);
          op += 2;
          bitStream >>>= 16;
          bitCount -= 16;
        }
      }
      int count = normalizedCounter[symbol++];
      int max = (2 * threshold - 1) - remaining;
      remaining -= count < 0 ? -count : count;
      count++;
      if (count >= threshold) {
        count += max;
      }
      bitStream += (long) count << bitCount;
      bitCount += nbBits;
      bitCount -= (count < max) ? 1 : 0;
      previousIs0 = (count == 1);
      if (remaining < 1) {
        throw new IllegalStateException("Invalid normalized distribution");
      }
      while (remaining < threshold) {
        nbBits--;
        threshold >>= 1;
      }
      if (bitCount > 16) {
        if (op + 2 > oend) {
          return -1;
        }
        out[op] = (byte) bitStream;
        out[op + 1] = (byte) (bitStream >>> 8);
        op += 2;
        bitStream >>>= 16;
        bitCount -= 16;
      }
    }
    if (remaining != 1) {
      throw new IllegalStateException("Invalid normalized distribution");
    }
    if (op + 2 > oend) {
      return -1;
    }
    out[op] = (byte) bitStream;
    out[op + 1] = (byte) (bitStream >>> 8);
    op += (bitCount + 7) / 8;
    return op - start;
  }

  /** FSE_NCOUNTBOUND sized scratch, for cost estimates. */
  static final int FSE_NCOUNTBOUND = 512;

  /**
   * FSE_compress_usingCTable: encodes src with two interleaved states, as the Huffman weight
   * decoder expects. Returns the size, or 0 if not compressible or not enough room.
   */
  static int fseCompressUsingCTable(byte[] out, int start, int capacity, byte[] src, int srcOff,
    int srcSize, FseCTable ct, ZstdEntropyWorkspace ws) {
    if (srcSize <= 2) {
      return 0;
    }
    BitWriter bitC = ws.bitWriter.init(out, start, capacity);
    FseCState state1 = ws.state1;
    FseCState state2 = ws.state2;
    int ip = srcOff + srcSize;
    if ((srcSize & 1) != 0) {
      state1.init(ct, src[--ip] & 0xFF);
      state2.init(ct, src[--ip] & 0xFF);
      state1.encode(bitC, src[--ip] & 0xFF);
    } else {
      state2.init(ct, src[--ip] & 0xFF);
      state1.init(ct, src[--ip] & 0xFF);
    }
    while (ip > srcOff) {
      state2.encode(bitC, src[--ip] & 0xFF);
      state1.encode(bitC, src[--ip] & 0xFF);
    }
    state2.flush(bitC);
    state1.flush(bitC);
    return bitC.close();
  }

  // ------------------------------------------------------------------------------------------
  // Huffman
  // ------------------------------------------------------------------------------------------

  /** A Huffman compression table (HUF_CElt[]): code length and code value per symbol. */
  static final class HufCTable {
    int tableLog;
    int maxSymbolValue;
    final int[] nbBits = new int[HUF_SYMBOLVALUE_MAX + 1];
    final int[] value = new int[HUF_SYMBOLVALUE_MAX + 1];

    void copyFrom(HufCTable o) {
      tableLog = o.tableLog;
      maxSymbolValue = o.maxSymbolValue;
      System.arraycopy(o.nbBits, 0, nbBits, 0, nbBits.length);
      System.arraycopy(o.value, 0, value, 0, value.length);
    }
  }

  /**
   * HUF_buildCTable_wksp: builds a complete prefix code for the symbols with a non-zero count, with
   * no code longer than maxNbBits, and assigns the canonical code values zstd decoders expect.
   * Returns the longest code length.
   */
  static int hufBuildCTable(HufCTable ct, int[] count, int maxSymbolValue, int maxNbBits) {
    int n = 0;
    int[] syms = new int[maxSymbolValue + 1];
    for (int s = 0; s <= maxSymbolValue; s++) {
      if (count[s] != 0) {
        syms[n++] = s;
      }
    }
    int[] lens = new int[maxSymbolValue + 1];
    Integer[] order = new Integer[n];
    for (int i = 0; i < n; i++) {
      order[i] = syms[i];
    }
    // ascending count, ties by descending symbol value, so rarer symbols come first
    Arrays.sort(order,
      (a, b) -> count[a] != count[b] ? Integer.compare(count[a], count[b]) : Integer.compare(b, a));

    // Huffman depths with the two-queue method
    long[] weight = new long[2 * n];
    int[] parent = new int[2 * n];
    for (int i = 0; i < n; i++) {
      weight[i] = count[order[i]];
    }
    int leafNext = 0;
    int nodeNext = n;
    int nodeEnd = n;
    while (nodeEnd < 2 * n - 1) {
      int[] picks = new int[2];
      for (int k = 0; k < 2; k++) {
        if (leafNext < n && (nodeNext >= nodeEnd || weight[leafNext] <= weight[nodeNext])) {
          picks[k] = leafNext++;
        } else {
          picks[k] = nodeNext++;
        }
      }
      weight[nodeEnd] = weight[picks[0]] + weight[picks[1]];
      parent[picks[0]] = nodeEnd;
      parent[picks[1]] = nodeEnd;
      nodeEnd++;
    }
    int root = 2 * n - 2;
    int[] depth = new int[2 * n];
    depth[root] = 0;
    for (int i = root - 1; i >= 0; i--) {
      depth[i] = depth[parent[i]] + 1;
    }
    for (int i = 0; i < n; i++) {
      lens[order[i]] = Math.max(1, depth[i]);
    }

    // limit code lengths to maxNbBits, keeping the code complete
    long target = 1L << maxNbBits;
    long kraft = 0;
    for (int i = 0; i < n; i++) {
      int s = order[i];
      if (lens[s] > maxNbBits) {
        lens[s] = maxNbBits;
      }
      kraft += 1L << (maxNbBits - lens[s]);
    }
    // too much: lengthen the rarest codes that are shorter than the limit
    while (kraft > target) {
      for (int i = 0; i < n && kraft > target; i++) {
        int s = order[i];
        if (lens[s] < maxNbBits) {
          lens[s]++;
          kraft -= 1L << (maxNbBits - lens[s]);
        }
      }
    }
    // not enough: shorten the most frequent codes while the code stays within the budget
    while (kraft < target) {
      long deficit = target - kraft;
      boolean changed = false;
      for (int i = n - 1; i >= 0; i--) {
        int s = order[i];
        if (lens[s] > 1 && (1L << (maxNbBits - lens[s])) <= deficit) {
          kraft += 1L << (maxNbBits - lens[s]);
          lens[s]--;
          changed = true;
          break;
        }
      }
      if (!changed) {
        throw new IllegalStateException("Cannot complete Huffman code");
      }
    }

    int maxBits = 0;
    for (int s = 0; s <= maxSymbolValue; s++) {
      maxBits = Math.max(maxBits, lens[s]);
    }
    // canonical values: per length, a starting value; then symbol order within a length
    int[] nbPerRank = new int[HUF_TABLELOG_MAX + 2];
    int[] valPerRank = new int[HUF_TABLELOG_MAX + 2];
    for (int s = 0; s <= maxSymbolValue; s++) {
      nbPerRank[lens[s]]++;
    }
    int min = 0;
    for (int b = maxBits; b > 0; b--) {
      valPerRank[b] = min;
      min += nbPerRank[b];
      min >>>= 1;
    }
    Arrays.fill(ct.nbBits, 0);
    Arrays.fill(ct.value, 0);
    for (int s = 0; s <= maxSymbolValue; s++) {
      ct.nbBits[s] = lens[s];
      if (lens[s] > 0) {
        ct.value[s] = valPerRank[lens[s]]++;
      }
    }
    ct.tableLog = maxBits;
    ct.maxSymbolValue = maxSymbolValue;
    return maxBits;
  }

  /** HUF_estimateCompressedSize */
  static int hufEstimateCompressedSize(HufCTable ct, int[] count, int maxSymbolValue) {
    long nbBits = 0;
    for (int s = 0; s <= maxSymbolValue; s++) {
      nbBits += (long) ct.nbBits[s] * count[s];
    }
    return (int) (nbBits >>> 3);
  }

  /** HUF_validateCTable */
  static boolean hufValidateCTable(HufCTable ct, int[] count, int maxSymbolValue) {
    if (ct.maxSymbolValue < maxSymbolValue) {
      return false;
    }
    for (int s = 0; s <= maxSymbolValue; s++) {
      if (count[s] != 0 && ct.nbBits[s] == 0) {
        return false;
      }
    }
    return true;
  }

  /**
   * HUF_writeCTable_wksp: writes the tree description (weights, FSE compressed when that is
   * smaller, else 4 bits each). Returns its size, or -1 if it cannot be written.
   */
  static int hufWriteCTable(byte[] out, int start, int capacity, HufCTable ct, int maxSymbolValue,
    int huffLog, ZstdEntropyWorkspace ws) {
    byte[] huffWeight = ws.huffWeight;
    for (int n = 0; n < maxSymbolValue; n++) {
      int nb = ct.nbBits[n];
      huffWeight[n] = (byte) (nb == 0 ? 0 : huffLog + 1 - nb);
    }
    if (capacity < 1) {
      return -1;
    }
    int hSize = hufCompressWeights(out, start + 1, capacity - 1, huffWeight, maxSymbolValue, ws);
    if (hSize > 1 && hSize < maxSymbolValue / 2) {
      out[start] = (byte) hSize;
      return hSize + 1;
    }
    if (maxSymbolValue > (256 - 128)) {
      return -1;
    }
    if (((maxSymbolValue + 1) / 2) + 1 > capacity) {
      return -1;
    }
    out[start] = (byte) (128 + (maxSymbolValue - 1));
    huffWeight[maxSymbolValue] = 0;
    for (int n = 0; n < maxSymbolValue; n += 2) {
      out[start + (n / 2) + 1] = (byte) ((huffWeight[n] << 4) + huffWeight[n + 1]);
    }
    return ((maxSymbolValue + 1) / 2) + 1;
  }

  /** HUF_compressWeights: FSE compression of the weights; 0 or 1 mean not usable. */
  private static int hufCompressWeights(byte[] out, int start, int capacity, byte[] weights,
    int wtSize, ZstdEntropyWorkspace ws) {
    if (wtSize <= 1) {
      return 0;
    }
    int[] count = ws.weightCount;
    int[] maxSymbolValue = ws.maxSymbol;
    maxSymbolValue[0] = HUF_TABLELOG_MAX;
    int maxCount = histCount(count, maxSymbolValue, weights, 0, wtSize);
    if (maxCount == wtSize) {
      return 1;
    }
    if (maxCount == 1) {
      return 0;
    }
    int tableLog = fseOptimalTableLog(MAX_FSE_TABLELOG_FOR_HUFF_HEADER, wtSize, maxSymbolValue[0]);
    short[] norm = ws.norm;
    fseNormalizeCount(norm, tableLog, count, wtSize, maxSymbolValue[0], false);
    int op = start;
    int hSize = fseWriteNCount(out, op, capacity, norm, maxSymbolValue[0], tableLog);
    if (hSize < 0) {
      return 0;
    }
    op += hSize;
    FseCTable ct = ws.weightCTable;
    fseBuildCTable(ct, norm, maxSymbolValue[0], tableLog, ws);
    int cSize = fseCompressUsingCTable(out, op, start + capacity - op, weights, 0, wtSize, ct, ws);
    if (cSize == 0) {
      return 0;
    }
    op += cSize;
    return op - start;
  }

  /**
   * HUF_compress1X_usingCTable: returns the size, or 0 if it does not fit. The bit stream state is
   * kept in local variables, as {@link BitWriter} would keep it, so that it stays in registers in
   * this loop, which runs once per literal.
   */
  static int hufCompress1X(byte[] out, int start, int capacity, byte[] src, int srcOff, int srcSize,
    HufCTable ct, ZstdEntropyWorkspace ws) {
    if (capacity < 8) {
      return 0;
    }
    final int[] values = ct.value;
    final int[] lengths = ct.nbBits;
    final int limit = start + capacity;
    int pos = start;
    long container = 0;
    int bitCount = 0;
    boolean overflow = false;
    for (int i = srcOff + srcSize - 1; i >= srcOff; i--) {
      int s = src[i] & 0xFF;
      int nbBits = lengths[s];
      if (nbBits == 0) {
        continue;
      }
      if (bitCount + nbBits > 64) {
        while (bitCount >= 8) {
          if (pos < limit) {
            out[pos++] = (byte) container;
          } else {
            overflow = true;
          }
          container >>>= 8;
          bitCount -= 8;
        }
      }
      container |= (values[s] & ((1L << nbBits) - 1)) << bitCount;
      bitCount += nbBits;
    }
    // the end mark, then BIT_closeCStream
    if (bitCount + 1 > 64) {
      while (bitCount >= 8) {
        if (pos < limit) {
          out[pos++] = (byte) container;
        } else {
          overflow = true;
        }
        container >>>= 8;
        bitCount -= 8;
      }
    }
    container |= 1L << bitCount;
    bitCount++;
    while (bitCount >= 8) {
      if (pos < limit) {
        out[pos++] = (byte) container;
      } else {
        overflow = true;
      }
      container >>>= 8;
      bitCount -= 8;
    }
    if (bitCount > 0) {
      if (pos >= limit) {
        return 0;
      }
      out[pos++] = (byte) container;
    }
    return overflow ? 0 : pos - start;
  }

  /** HUF_compress4X_usingCTable: returns the size, or 0 if not compressible here. */
  static int hufCompress4X(byte[] out, int start, int capacity, byte[] src, int srcOff, int srcSize,
    HufCTable ct, ZstdEntropyWorkspace ws) {
    int segmentSize = (srcSize + 3) / 4;
    int ip = srcOff;
    int iend = srcOff + srcSize;
    int oend = start + capacity;
    if (capacity < 6 + 1 + 1 + 1 + 8) {
      return 0;
    }
    if (srcSize < 12) {
      return 0;
    }
    int op = start + 6;
    for (int i = 0; i < 4; i++) {
      int len = (i < 3) ? segmentSize : iend - ip;
      int cSize = hufCompress1X(out, op, oend - op, src, ip, len, ct, ws);
      if (cSize == 0 || cSize > 65535) {
        return 0;
      }
      if (i < 3) {
        writeLE16(out, start + 2 * i, cSize);
      }
      op += cSize;
      ip += len;
    }
    return op - start;
  }

  /** HUF_cardinality */
  static int hufCardinality(int[] count, int maxSymbolValue) {
    int cardinality = 0;
    for (int i = 0; i < maxSymbolValue + 1; i++) {
      if (count[i] != 0) {
        cardinality++;
      }
    }
    return cardinality;
  }

  /** HUF_minTableLog */
  static int hufMinTableLog(int symbolCardinality) {
    return highbit32(symbolCardinality) + 1;
  }

  /**
   * HUF_optimalTableLog: with optimalDepth (btultra and stronger), tries each table log from the
   * minimum up and keeps the one giving the smallest estimated size including the description.
   */
  static int hufOptimalTableLog(int maxTableLog, int srcSize, int maxSymbolValue, int[] count,
    boolean optimalDepth, ZstdEntropyWorkspace ws) {
    if (!optimalDepth) {
      return fseOptimalTableLog(maxTableLog, srcSize, maxSymbolValue, 1);
    }
    byte[] dst = ws.hufTrialOut;
    HufCTable table = ws.hufTrial;
    int symbolCardinality = hufCardinality(count, maxSymbolValue);
    int minTableLog = hufMinTableLog(symbolCardinality);
    long optSize = Long.MAX_VALUE - 1;
    int optLog = maxTableLog;
    for (int optLogGuess = minTableLog; optLogGuess <= maxTableLog; optLogGuess++) {
      int maxBits = hufBuildCTable(table, count, maxSymbolValue, optLogGuess);
      if (maxBits < optLogGuess && optLogGuess > minTableLog) {
        break;
      }
      int hSize = hufWriteCTable(dst, 0, dst.length, table, maxSymbolValue, maxBits, ws);
      if (hSize < 0) {
        continue;
      }
      long newSize = hufEstimateCompressedSize(table, count, maxSymbolValue) + (long) hSize;
      if (newSize > optSize + 1) {
        break;
      }
      if (newSize < optSize) {
        optSize = newSize;
        optLog = optLogGuess;
      }
    }
    return optLog;
  }
}
