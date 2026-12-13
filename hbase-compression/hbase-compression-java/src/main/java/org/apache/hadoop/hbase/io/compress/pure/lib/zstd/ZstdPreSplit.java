/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (lib/compress/zstd_preSplit.c and
 * the block size choice of lib/compress/zstd_compress.c).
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

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The pre-block splitter (ZSTD_splitBlock): looks at a full 128 KiB block before compressing it and
 * proposes a smaller first block where the statistics of the data change, so that each block gets
 * entropy tables suited to its content. The faster strategies compare the byte histograms of the
 * beginning, middle and end of the block (ZSTD_splitBlock_fromBorders); the others compare
 * fingerprints of sampled two-byte hashes over consecutive 8 KiB chunks (ZSTD_splitBlock_byChunks),
 * with more samples and larger fingerprints for stronger strategies.
 * <p>
 * An instance holds the fingerprints and is reused from block to block; it is not thread safe.
 */
@InterfaceAudience.Private
final class ZstdPreSplit {

  private static final int THRESHOLD_PENALTY_RATE = 16;
  private static final int THRESHOLD_BASE = THRESHOLD_PENALTY_RATE - 2;
  private static final int THRESHOLD_PENALTY = 3;
  private static final int HASHLENGTH = 2;
  private static final int HASHLOG_MAX = 10;
  private static final int HASHTABLESIZE = 1 << HASHLOG_MAX;
  private static final int KNUTH = 0x9e3779b9;
  private static final int CHUNKSIZE = 8 << 10;
  private static final int SEGMENT_SIZE = 512;
  private static final int KB = 1024;

  /** sampling rate and hash log of each level of ZSTD_splitBlock_byChunks */
  private static final int[] SAMPLING_RATES = { 43, 11, 5, 1 };
  private static final int[] HASH_LOGS = { 8, 9, 10, 10 };

  /** split level of each strategy, from fast to btultra2 (ZSTD_optimalBlockSize) */
  private static final int[] SPLIT_LEVELS = { 0, 0, 1, 2, 2, 3, 3, 4, 4, 4 };

  /** A fingerprint: event counts per hash, and their total. */
  private static final class Fingerprint {
    final int[] events = new int[HASHTABLESIZE];
    long nbEvents;

    void clear() {
      Arrays.fill(events, 0);
      nbEvents = 0;
    }
  }

  private final Fingerprint pastEvents = new Fingerprint();
  private final Fingerprint newEvents = new Fingerprint();
  private final Fingerprint middleEvents = new Fingerprint();

  /**
   * ZSTD_optimalBlockSize with the default splitter level: the size of the next block of a frame,
   * given the remaining input at src[ip], the largest block size, the strategy, and the bytes saved
   * by the blocks written so far.
   */
  int optimalBlockSize(byte[] src, int ip, int remaining, int blockSizeMax, int strategy,
    long savings) {
    // only full blocks are split
    if (remaining < 128 * KB || blockSizeMax < 128 * KB) {
      return Math.min(remaining, blockSizeMax);
    }
    // incompressible data is not split: splitting needs verified savings, so the first full block
    // of a frame is never split
    if (savings < 3) {
      return 128 * KB;
    }
    return splitBlock(src, ip, blockSizeMax, SPLIT_LEVELS[strategy]);
  }

  /** ZSTD_splitBlock: level 0 compares borders, levels 1 to 4 compare chunks. */
  int splitBlock(byte[] src, int blockStart, int blockSize, int level) {
    if (level == 0) {
      return splitFromBorders(src, blockStart, blockSize);
    }
    return splitByChunks(src, blockStart, blockSize, level - 1);
  }

  private static int hash2(byte[] b, int p, int hashLog) {
    if (hashLog == 8) {
      return b[p] & 0xFF;
    }
    int v = (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8);
    return (v * KNUTH) >>> (32 - hashLog);
  }

  /** recordFingerprint_generic */
  private static void recordFingerprint(Fingerprint fp, byte[] src, int off, int srcSize,
    int samplingRate, int hashLog) {
    Arrays.fill(fp.events, 0, 1 << hashLog, 0);
    fp.nbEvents = 0;
    int limit = srcSize - HASHLENGTH + 1;
    for (int n = 0; n < limit; n += samplingRate) {
      fp.events[hash2(src, off + n, hashLog)]++;
    }
    fp.nbEvents += limit / samplingRate;
  }

  private static long fpDistance(Fingerprint fp1, Fingerprint fp2, int hashLog) {
    long distance = 0;
    for (int n = 0; n < (1 << hashLog); n++) {
      distance +=
        Math.abs((long) fp1.events[n] * fp2.nbEvents - (long) fp2.events[n] * fp1.nbEvents);
    }
    return distance;
  }

  /** true if newfp differs enough from ref */
  private static boolean compareFingerprints(Fingerprint ref, Fingerprint newfp, int penalty,
    int hashLog) {
    long p50 = ref.nbEvents * newfp.nbEvents;
    long deviation = fpDistance(ref, newfp, hashLog);
    long threshold = p50 * (THRESHOLD_BASE + penalty) / THRESHOLD_PENALTY_RATE;
    return deviation >= threshold;
  }

  private static void mergeEvents(Fingerprint acc, Fingerprint newfp) {
    for (int n = 0; n < HASHTABLESIZE; n++) {
      acc.events[n] += newfp.events[n];
    }
    acc.nbEvents += newfp.nbEvents;
  }

  /** ZSTD_splitBlock_byChunks */
  private int splitByChunks(byte[] src, int blockStart, int blockSize, int level) {
    final int samplingRate = SAMPLING_RATES[level];
    final int hashLog = HASH_LOGS[level];
    int penalty = THRESHOLD_PENALTY;
    pastEvents.clear();
    newEvents.clear();
    recordFingerprint(pastEvents, src, blockStart, CHUNKSIZE, samplingRate, hashLog);
    for (int pos = CHUNKSIZE; pos <= blockSize - CHUNKSIZE; pos += CHUNKSIZE) {
      recordFingerprint(newEvents, src, blockStart + pos, CHUNKSIZE, samplingRate, hashLog);
      if (compareFingerprints(pastEvents, newEvents, penalty, hashLog)) {
        return pos;
      }
      mergeEvents(pastEvents, newEvents);
      if (penalty > 0) {
        penalty--;
      }
    }
    return blockSize;
  }

  /** HIST_add */
  private static void histAdd(int[] count, byte[] src, int off, int len) {
    for (int i = off; i < off + len; i++) {
      count[src[i] & 0xFF]++;
    }
  }

  /** ZSTD_splitBlock_fromBorders */
  private int splitFromBorders(byte[] src, int blockStart, int blockSize) {
    pastEvents.clear();
    newEvents.clear();
    middleEvents.clear();
    histAdd(pastEvents.events, src, blockStart, SEGMENT_SIZE);
    histAdd(newEvents.events, src, blockStart + blockSize - SEGMENT_SIZE, SEGMENT_SIZE);
    pastEvents.nbEvents = SEGMENT_SIZE;
    newEvents.nbEvents = SEGMENT_SIZE;
    if (!compareFingerprints(pastEvents, newEvents, 0, 8)) {
      return blockSize;
    }
    histAdd(middleEvents.events, src, blockStart + blockSize / 2 - SEGMENT_SIZE / 2, SEGMENT_SIZE);
    middleEvents.nbEvents = SEGMENT_SIZE;
    long distFromBegin = fpDistance(pastEvents, middleEvents, 8);
    long distFromEnd = fpDistance(newEvents, middleEvents, 8);
    long minDistance = SEGMENT_SIZE * SEGMENT_SIZE / 3;
    if (Math.abs(distFromBegin - distFromEnd) < minDistance) {
      return 64 * KB;
    }
    return (distFromBegin > distFromEnd) ? 32 * KB : 96 * KB;
  }
}
