/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (lib/compress/zstd_opt.c).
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.LL_BITS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_LL;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_ML;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_OFF;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MINMATCH;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ML_BITS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_BLOCKSIZE_MAX;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.ZSTD_REP_NUM;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.highbit32;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.llCode;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.mlCode;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.updateRep;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The optimal parser used by the btopt, btultra and btultra2 strategies
 * (ZSTD_compressBlock_opt_generic, noDict), with its price model: symbol statistics gathered from
 * the input and from previously emitted sequences, turned into approximate bit costs. optLevel 0 is
 * btopt (whole bit costs, early aborts); optLevel 2 is btultra and btultra2 (fractional bit costs,
 * no early aborts). btultra2 additionally seeds the statistics of the first block with a discarded
 * first pass over it.
 */
@InterfaceAudience.Private
final class ZstdOptParser {

  static final int ZSTD_OPT_NUM = 1 << 12;
  static final int ZSTD_OPT_SIZE = ZSTD_OPT_NUM + 3;

  private static final int ZSTD_LITFREQ_ADD = 2;
  private static final int ZSTD_MAX_PRICE = 1 << 30;
  private static final int ZSTD_PREDEF_THRESHOLD = 8;
  private static final int BITCOST_ACCURACY = 8;
  private static final int BITCOST_MULTIPLIER = 1 << BITCOST_ACCURACY;
  private static final int MAX_LIT = 255;

  private static final int ZOP_DYNAMIC = 0;
  private static final int ZOP_PREDEF = 1;

  private static final int[] BASE_LL_FREQS = { 4, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
    1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1 };
  private static final int[] BASE_OFC_FREQS = { 6, 2, 1, 1, 2, 3, 4, 4, 4, 3, 2, 1, 1, 1, 1, 1, 1,
    1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1 };

  private ZstdOptParser() {
  }

  /** optState_t: statistics and work tables of the optimal parser, kept for a whole frame. */
  static final class OptState {
    final int[] litFreq = new int[MAX_LIT + 1];
    final int[] litLengthFreq = new int[MAX_LL + 1];
    final int[] matchLengthFreq = new int[MAX_ML + 1];
    final int[] offCodeFreq = new int[MAX_OFF + 1];
    int litSum;
    int litLengthSum;
    int matchLengthSum;
    int offCodeSum;
    int litSumBasePrice;
    int litLengthSumBasePrice;
    int matchLengthSumBasePrice;
    int offCodeSumBasePrice;
    int priceType;

    // priceTable (ZSTD_optimal_t[]), as parallel arrays
    final int[] price = new int[ZSTD_OPT_SIZE];
    final int[] off = new int[ZSTD_OPT_SIZE];
    final int[] mlen = new int[ZSTD_OPT_SIZE];
    final int[] litlen = new int[ZSTD_OPT_SIZE];
    final int[] rep0 = new int[ZSTD_OPT_SIZE];
    final int[] rep1 = new int[ZSTD_OPT_SIZE];
    final int[] rep2 = new int[ZSTD_OPT_SIZE];

    // matchTable (ZSTD_match_t[])
    final int[] matchOff = new int[ZSTD_OPT_SIZE];
    final int[] matchLen = new int[ZSTD_OPT_SIZE];
    /** in/out maximum symbol value of the literal histogram */
    final int[] maxSymbol = new int[1];

    void copy(int dst, int src) {
      price[dst] = price[src];
      off[dst] = off[src];
      mlen[dst] = mlen[src];
      litlen[dst] = litlen[src];
      rep0[dst] = rep0[src];
      rep1[dst] = rep1[src];
      rep2[dst] = rep2[src];
    }
  }

  // ---- price model ----

  private static int bitWeight(int stat) {
    return highbit32(stat + 1) * BITCOST_MULTIPLIER;
  }

  private static int fracWeight(int rawStat) {
    int stat = rawStat + 1;
    int hb = highbit32(stat);
    int bWeight = hb * BITCOST_MULTIPLIER;
    int fWeight = (stat << BITCOST_ACCURACY) >>> hb;
    return bWeight + fWeight;
  }

  private static int weight(int stat, int optLevel) {
    return optLevel != 0 ? fracWeight(stat) : bitWeight(stat);
  }

  private static void setBasePrices(OptState o, int optLevel) {
    o.litSumBasePrice = weight(o.litSum, optLevel);
    o.litLengthSumBasePrice = weight(o.litLengthSum, optLevel);
    o.matchLengthSumBasePrice = weight(o.matchLengthSum, optLevel);
    o.offCodeSumBasePrice = weight(o.offCodeSum, optLevel);
  }

  private static int sum(int[] table, int nbElts) {
    int total = 0;
    for (int n = 0; n < nbElts; n++) {
      total += table[n];
    }
    return total;
  }

  private static int downscaleStats(int[] table, int lastEltIndex, int shift, boolean base1) {
    int s;
    int total = 0;
    for (s = 0; s < lastEltIndex + 1; s++) {
      int base = base1 ? 1 : (table[s] > 0 ? 1 : 0);
      int newStat = base + (table[s] >>> shift);
      total += newStat;
      table[s] = newStat;
    }
    return total;
  }

  private static int scaleStats(int[] table, int lastEltIndex, int logTarget) {
    int prevsum = sum(table, lastEltIndex + 1);
    int factor = prevsum >>> logTarget;
    if (factor <= 1) {
      return prevsum;
    }
    return downscaleStats(table, lastEltIndex, highbit32(factor), true);
  }

  /**
   * ZSTD_rescaleFreqs. Without dictionary the previous block's entropy tables are never valid on
   * the first block of a frame, so the statistics of a first block always come from the input and
   * the base distributions.
   */
  private static void rescaleFreqs(OptState o, byte[] src, int srcOff, int srcSize, int optLevel) {
    o.priceType = ZOP_DYNAMIC;
    if (o.litLengthSum == 0) {
      if (srcSize <= ZSTD_PREDEF_THRESHOLD) {
        o.priceType = ZOP_PREDEF;
      }
      {
        int[] lit = o.maxSymbol;
        lit[0] = MAX_LIT;
        ZstdFseHuf.histCount(o.litFreq, lit, src, srcOff, srcSize);
        o.litSum = downscaleStats(o.litFreq, MAX_LIT, 8, false);
      }
      System.arraycopy(BASE_LL_FREQS, 0, o.litLengthFreq, 0, MAX_LL + 1);
      o.litLengthSum = sum(BASE_LL_FREQS, MAX_LL + 1);
      Arrays.fill(o.matchLengthFreq, 1);
      o.matchLengthSum = MAX_ML + 1;
      System.arraycopy(BASE_OFC_FREQS, 0, o.offCodeFreq, 0, MAX_OFF + 1);
      o.offCodeSum = sum(BASE_OFC_FREQS, MAX_OFF + 1);
    } else {
      o.litSum = scaleStats(o.litFreq, MAX_LIT, 12);
      o.litLengthSum = scaleStats(o.litLengthFreq, MAX_LL, 11);
      o.matchLengthSum = scaleStats(o.matchLengthFreq, MAX_ML, 11);
      o.offCodeSum = scaleStats(o.offCodeFreq, MAX_OFF, 11);
    }
    setBasePrices(o, optLevel);
  }

  /** ZSTD_rawLiteralsCost */
  private static int rawLiteralsCost(byte[] b, int literals, int litLength, OptState o,
    int optLevel) {
    if (litLength == 0) {
      return 0;
    }
    if (o.priceType == ZOP_PREDEF) {
      return (litLength * 6) * BITCOST_MULTIPLIER;
    }
    int price = o.litSumBasePrice * litLength;
    int litPriceMax = o.litSumBasePrice - BITCOST_MULTIPLIER;
    for (int u = 0; u < litLength; u++) {
      int litPrice = weight(o.litFreq[b[literals + u] & 0xFF], optLevel);
      if (Integer.compareUnsigned(litPrice, litPriceMax) > 0) {
        litPrice = litPriceMax;
      }
      price -= litPrice;
    }
    return price;
  }

  /** ZSTD_litLengthPrice */
  private static int litLengthPrice(int litLength, OptState o, int optLevel) {
    if (o.priceType == ZOP_PREDEF) {
      return weight(litLength, optLevel);
    }
    if (litLength == ZSTD_BLOCKSIZE_MAX) {
      return BITCOST_MULTIPLIER + litLengthPrice(ZSTD_BLOCKSIZE_MAX - 1, o, optLevel);
    }
    int llc = llCode(litLength);
    return (LL_BITS[llc] * BITCOST_MULTIPLIER) + o.litLengthSumBasePrice
      - weight(o.litLengthFreq[llc], optLevel);
  }

  /** ZSTD_getMatchPrice */
  private static int getMatchPrice(int offBase, int matchLength, OptState o, int optLevel) {
    int price;
    int offCode = highbit32(offBase);
    int mlBase = matchLength - MINMATCH;
    if (o.priceType == ZOP_PREDEF) {
      return weight(mlBase, optLevel) + ((16 + offCode) * BITCOST_MULTIPLIER);
    }
    price = (offCode * BITCOST_MULTIPLIER)
      + (o.offCodeSumBasePrice - weight(o.offCodeFreq[offCode], optLevel));
    if (optLevel < 2 && offCode >= 20) {
      price += (offCode - 19) * 2 * BITCOST_MULTIPLIER;
    }
    int mlc = mlCode(mlBase);
    price += (ML_BITS[mlc] * BITCOST_MULTIPLIER)
      + (o.matchLengthSumBasePrice - weight(o.matchLengthFreq[mlc], optLevel));
    price += BITCOST_MULTIPLIER / 5;
    return price;
  }

  /** ZSTD_updateStats */
  private static void updateStats(OptState o, int litLength, byte[] b, int literals, int offBase,
    int matchLength) {
    for (int u = 0; u < litLength; u++) {
      o.litFreq[b[literals + u] & 0xFF] += ZSTD_LITFREQ_ADD;
    }
    o.litSum += litLength * ZSTD_LITFREQ_ADD;
    o.litLengthFreq[llCode(litLength)]++;
    o.litLengthSum++;
    o.offCodeFreq[highbit32(offBase)]++;
    o.offCodeSum++;
    o.matchLengthFreq[mlCode(matchLength - MINMATCH)]++;
    o.matchLengthSum++;
  }

  // ---- parser ----

  private static int litPrice(byte[] b, int p, OptState o, int optLevel) {
    return rawLiteralsCost(b, p, 1, o, optLevel);
  }

  private static int llPrice(int ll, OptState o, int optLevel) {
    return litLengthPrice(ll, o, optLevel);
  }

  private static int llIncPrice(int ll, OptState o, int optLevel) {
    return llPrice(ll, o, optLevel) - llPrice(ll - 1, o, optLevel);
  }

  /** ZSTD_newRep into the given three-element array */
  private static void newRep(int[] out, int r0, int r1, int r2, int offBase, boolean ll0) {
    out[0] = r0;
    out[1] = r1;
    out[2] = r2;
    updateRep(out, offBase, ll0 ? 1 : 0);
  }

  /** ZSTD_compressBlock_opt_generic (noDict) */
  @SuppressWarnings("checkstyle:MethodLength")
  static int compressBlockOptGeneric(ZstdMatchState ms, ZstdSeqStore seqStore, int[] rep,
    int istart, int srcSize, int optLevel) {
    final OptState o = ms.opt;
    final byte[] b = ms.src;
    int ip = istart;
    int anchor = istart;
    final int iend = istart + srcSize;
    final int ilimit = iend - 8;
    final int prefixStart = ms.base + ms.dictLimit;
    final ZstdCParams cParams = ms.cParams;
    final int sufficientLen = Math.min(cParams.targetLength, ZSTD_OPT_NUM - 1);
    final int minMatch = (cParams.minMatch == 3) ? 3 : 4;
    final int mls = Math.max(3, Math.min(cParams.minMatch, 6));
    final int[] nextToUpdate3 = ms.nextToUpdate3;
    nextToUpdate3[0] = ms.nextToUpdate;
    final int[] matchOff = o.matchOff;
    final int[] matchLen = o.matchLen;
    final int[] curRep = ms.curRep;
    final int[] reps = ms.newReps;

    // lastStretch (ZSTD_optimal_t)
    int lsMlen = 0;
    int lsOff = 0;
    int lsLitlen = 0;
    int lsRep0 = 0;
    int lsRep1 = 0;
    int lsRep2 = 0;

    rescaleFreqs(o, b, istart, srcSize, optLevel);
    ip += (ip == prefixStart) ? 1 : 0;

    while (ip < ilimit) {
      int cur;
      int lastPos = 0;
      boolean shortestPath = false;

      // find first match
      {
        int litlen = ip - anchor;
        int ll0 = litlen == 0 ? 1 : 0;
        int nbMatches = ZstdLazyMatchFinders.btGetAllMatches(matchOff, matchLen, ms, nextToUpdate3,
          ip, iend, rep, ll0, minMatch, mls);
        if (nbMatches == 0) {
          ip++;
          continue;
        }
        o.mlen[0] = 0;
        o.litlen[0] = litlen;
        o.price[0] = llPrice(litlen, o, optLevel);
        o.rep0[0] = rep[0];
        o.rep1[0] = rep[1];
        o.rep2[0] = rep[2];

        int maxML = matchLen[nbMatches - 1];
        int maxOffBase = matchOff[nbMatches - 1];
        if (maxML > sufficientLen) {
          lsLitlen = 0;
          lsMlen = maxML;
          lsOff = maxOffBase;
          cur = 0;
          lastPos = maxML;
          shortestPath = true;
        } else {
          int pos;
          for (pos = 1; pos < minMatch; pos++) {
            o.price[pos] = ZSTD_MAX_PRICE;
            o.mlen[pos] = 0;
            o.litlen[pos] = litlen + pos;
          }
          for (int matchNb = 0; matchNb < nbMatches; matchNb++) {
            int offBase = matchOff[matchNb];
            int end = matchLen[matchNb];
            for (; pos <= end; pos++) {
              int matchPrice = getMatchPrice(offBase, pos, o, optLevel);
              int sequencePrice = o.price[0] + matchPrice;
              o.mlen[pos] = pos;
              o.off[pos] = offBase;
              o.litlen[pos] = 0;
              o.price[pos] = sequencePrice + llPrice(0, o, optLevel);
            }
          }
          lastPos = pos - 1;
          o.price[pos] = ZSTD_MAX_PRICE;
          cur = 0;
        }
      }

      if (!shortestPath) {
        // check further positions
        for (cur = 1; cur <= lastPos; cur++) {
          int inr = ip + cur;
          {
            int litlen = o.litlen[cur - 1] + 1;
            int price = o.price[cur - 1] + litPrice(b, ip + cur - 1, o, optLevel)
              + llIncPrice(litlen, o, optLevel);
            if (price <= o.price[cur]) {
              // prevMatch = opt[cur], saved before being overwritten
              int pmPrice = o.price[cur];
              int pmOff = o.off[cur];
              int pmMlen = o.mlen[cur];
              int pmLitlen = o.litlen[cur];
              o.copy(cur, cur - 1);
              o.litlen[cur] = litlen;
              o.price[cur] = price;
              if (
                optLevel >= 1 && pmLitlen == 0 && llIncPrice(1, o, optLevel) < 0 && ip + cur < iend
              ) {
                int with1literal =
                  pmPrice + litPrice(b, ip + cur, o, optLevel) + llIncPrice(1, o, optLevel);
                int withMoreLiterals =
                  price + litPrice(b, ip + cur, o, optLevel) + llIncPrice(litlen + 1, o, optLevel);
                if (with1literal < withMoreLiterals && with1literal < o.price[cur + 1]) {
                  int prev = cur - pmMlen;
                  newRep(reps, o.rep0[prev], o.rep1[prev], o.rep2[prev], pmOff,
                    o.litlen[prev] == 0);
                  o.mlen[cur + 1] = pmMlen;
                  o.off[cur + 1] = pmOff;
                  o.rep0[cur + 1] = reps[0];
                  o.rep1[cur + 1] = reps[1];
                  o.rep2[cur + 1] = reps[2];
                  o.litlen[cur + 1] = 1;
                  o.price[cur + 1] = with1literal;
                  if (lastPos < cur + 1) {
                    lastPos = cur + 1;
                  }
                }
              }
            }
          }

          // offset history is updated now that the match at cur is confirmed
          if (o.litlen[cur] == 0) {
            int prev = cur - o.mlen[cur];
            newRep(reps, o.rep0[prev], o.rep1[prev], o.rep2[prev], o.off[cur], o.litlen[prev] == 0);
            o.rep0[cur] = reps[0];
            o.rep1[cur] = reps[1];
            o.rep2[cur] = reps[2];
          }

          // last match must start at a minimum distance of 8 from oend
          if (inr > ilimit) {
            continue;
          }
          if (cur == lastPos) {
            break;
          }
          if (optLevel == 0 && o.price[cur + 1] <= o.price[cur] + (BITCOST_MULTIPLIER / 2)) {
            continue;
          }

          {
            int ll0 = o.litlen[cur] == 0 ? 1 : 0;
            int previousPrice = o.price[cur];
            int basePrice = previousPrice + llPrice(0, o, optLevel);
            curRep[0] = o.rep0[cur];
            curRep[1] = o.rep1[cur];
            curRep[2] = o.rep2[cur];
            int nbMatches = ZstdLazyMatchFinders.btGetAllMatches(matchOff, matchLen, ms,
              nextToUpdate3, inr, iend, curRep, ll0, minMatch, mls);
            if (nbMatches == 0) {
              continue;
            }
            {
              int longestML = matchLen[nbMatches - 1];
              if (
                longestML > sufficientLen || cur + longestML >= ZSTD_OPT_NUM
                  || ip + cur + longestML >= iend
              ) {
                lsMlen = longestML;
                lsOff = matchOff[nbMatches - 1];
                lsLitlen = 0;
                lastPos = cur + longestML;
                shortestPath = true;
                break;
              }
            }
            for (int matchNb = 0; matchNb < nbMatches; matchNb++) {
              int offset = matchOff[matchNb];
              int lastML = matchLen[matchNb];
              int startML = (matchNb > 0) ? matchLen[matchNb - 1] + 1 : minMatch;
              for (int ml = lastML; ml >= startML; ml--) {
                int pos = cur + ml;
                int price = basePrice + getMatchPrice(offset, ml, o, optLevel);
                if (pos > lastPos || price < o.price[pos]) {
                  while (lastPos < pos) {
                    lastPos++;
                    o.price[lastPos] = ZSTD_MAX_PRICE;
                    o.litlen[lastPos] = 1;
                  }
                  o.mlen[pos] = ml;
                  o.off[pos] = offset;
                  o.litlen[pos] = 0;
                  o.price[pos] = price;
                } else {
                  if (optLevel == 0) {
                    break;
                  }
                }
              }
            }
          }
          o.price[lastPos + 1] = ZSTD_MAX_PRICE;
        }

        if (!shortestPath) {
          lsMlen = o.mlen[lastPos];
          lsOff = o.off[lastPos];
          lsLitlen = o.litlen[lastPos];
          lsRep0 = o.rep0[lastPos];
          lsRep1 = o.rep1[lastPos];
          lsRep2 = o.rep2[lastPos];
          cur = lastPos - lsMlen;
        }
      }

      // _shortestPath
      if (lsMlen == 0) {
        // no solution: all matches have been converted into literals
        ip += lastPos;
        continue;
      }

      if (lsLitlen == 0) {
        newRep(reps, o.rep0[cur], o.rep1[cur], o.rep2[cur], lsOff, o.litlen[cur] == 0);
        rep[0] = reps[0];
        rep[1] = reps[1];
        rep[2] = reps[2];
      } else {
        rep[0] = lsRep0;
        rep[1] = lsRep1;
        rep[2] = lsRep2;
        cur -= lsLitlen;
      }

      {
        final int storeEnd = cur + 2;
        int storeStart;
        int stretchPos = cur;

        // The reference prepares a separate trailing literals entry when lastStretch ends with
        // literals, then unconditionally replaces it with lastStretch; trailing literals are
        // left to the next iteration. Only the effective assignment is kept here.
        setStretch(o, storeEnd, lsMlen, lsOff, lsLitlen, lsRep0, lsRep1, lsRep2);
        storeStart = storeEnd;
        while (true) {
          int nsMlen = o.mlen[stretchPos];
          int nsLitlen = o.litlen[stretchPos];
          o.litlen[storeStart] = nsLitlen;
          if (nsMlen == 0) {
            break;
          }
          storeStart--;
          o.copy(storeStart, stretchPos);
          stretchPos -= nsLitlen + nsMlen;
        }

        for (int storePos = storeStart; storePos <= storeEnd; storePos++) {
          int llen = o.litlen[storePos];
          int mlen = o.mlen[storePos];
          int offBase = o.off[storePos];
          int advance = llen + mlen;
          if (mlen == 0) {
            ip = anchor + llen;
            continue;
          }
          updateStats(o, llen, b, anchor, offBase, mlen);
          seqStore.storeSeq(llen, b, anchor, offBase, mlen);
          anchor += advance;
          ip = anchor;
        }
        setBasePrices(o, optLevel);
      }
    }
    return iend - anchor;
  }

  private static void setStretch(OptState o, int i, int mlen, int off, int litlen, int r0, int r1,
    int r2) {
    o.mlen[i] = mlen;
    o.off[i] = off;
    o.litlen[i] = litlen;
    o.rep0[i] = r0;
    o.rep1[i] = r1;
    o.rep2[i] = r2;
  }

  /** ZSTD_compressBlock_btopt */
  static int compressBlockBtOpt(ZstdMatchState ms, ZstdSeqStore seqStore, int[] rep, int istart,
    int srcSize) {
    return compressBlockOptGeneric(ms, seqStore, rep, istart, srcSize, 0);
  }

  /** ZSTD_compressBlock_btultra */
  static int compressBlockBtUltra(ZstdMatchState ms, ZstdSeqStore seqStore, int[] rep, int istart,
    int srcSize) {
    return compressBlockOptGeneric(ms, seqStore, rep, istart, srcSize, 2);
  }

  /** ZSTD_compressBlock_btultra2 */
  static int compressBlockBtUltra2(ZstdMatchState ms, ZstdSeqStore seqStore, int[] rep, int istart,
    int srcSize) {
    int curr = istart - ms.base;
    if (
      ms.opt.litLengthSum == 0 && seqStore.nbSeq == 0 && ms.dictLimit == ms.lowLimit
        && curr == ms.dictLimit && srcSize > ZSTD_PREDEF_THRESHOLD
    ) {
      initStatsUltra(ms, seqStore, rep, istart, srcSize);
    }
    return compressBlockOptGeneric(ms, seqStore, rep, istart, srcSize, 2);
  }

  /**
   * ZSTD_initStats_ultra: a first pass over the first block, only to seed the statistics; its
   * sequences are dropped and the window is moved past it so that it is not referenced.
   */
  private static void initStatsUltra(ZstdMatchState ms, ZstdSeqStore seqStore, int[] rep,
    int istart, int srcSize) {
    int[] tmpRep = ms.tmpRep;
    System.arraycopy(rep, 0, tmpRep, 0, ZSTD_REP_NUM);
    compressBlockOptGeneric(ms, seqStore, tmpRep, istart, srcSize, 2);
    seqStore.reset();
    ms.base -= srcSize;
    ms.dictLimit += srcSize;
    ms.lowLimit = ms.dictLimit;
    ms.nextToUpdate = ms.dictLimit;
  }
}
