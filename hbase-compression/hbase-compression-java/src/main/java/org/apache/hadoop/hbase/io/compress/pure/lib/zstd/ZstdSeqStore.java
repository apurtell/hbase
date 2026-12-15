/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This file is a Java port, made for Apache HBase, of part of the Zstandard
 * reference implementation, version 1.5.7 (SeqStore_t and ZSTD_MatchState_t in
 * lib/compress/zstd_compress_internal.h).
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_LL;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MAX_ML;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.MINMATCH;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.highbit32;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.llCode;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.mlCode;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The sequences and literals found in one block (SeqStore_t). Literal and match lengths above
 * 0xFFFF are recorded in the 0x10000-offset form of the reference, with at most one long length per
 * block.
 */
@InterfaceAudience.Private
final class ZstdSeqStore {
  static final int LLT_NONE = 0;
  static final int LLT_LITERAL_LENGTH = 1;
  static final int LLT_MATCH_LENGTH = 2;

  final int[] offBase;
  final int[] litLength;
  final int[] mlBase;
  final byte[] llCode;
  final byte[] mlCode;
  final byte[] ofCode;
  final byte[] lit;
  int nbSeq;
  int litSize;
  int longLengthType;
  int longLengthPos;

  ZstdSeqStore(int maxNbSeq, int maxNbLit) {
    offBase = new int[maxNbSeq];
    litLength = new int[maxNbSeq];
    mlBase = new int[maxNbSeq];
    llCode = new byte[maxNbSeq];
    mlCode = new byte[maxNbSeq];
    ofCode = new byte[maxNbSeq];
    lit = new byte[maxNbLit];
  }

  /**
   * ZSTD_deriveSeqStoreChunk, as a copy: makes this store hold the sequences [startIdx, endIdx) of
   * the store orig, and their literals, at the start of its arrays. When the chunk ends at the end
   * of orig, its literals run to the end of the literals of orig, so the last literals of a block
   * belong to its last chunk. This store must be as large as orig.
   */
  void copyChunkOf(ZstdSeqStore orig, int startIdx, int endIdx) {
    final int litStart = orig.countLiteralsBytes(0, startIdx);
    final int litEnd =
      endIdx == orig.nbSeq ? orig.litSize : litStart + orig.countLiteralsBytes(startIdx, endIdx);
    nbSeq = endIdx - startIdx;
    System.arraycopy(orig.offBase, startIdx, offBase, 0, nbSeq);
    System.arraycopy(orig.litLength, startIdx, litLength, 0, nbSeq);
    System.arraycopy(orig.mlBase, startIdx, mlBase, 0, nbSeq);
    litSize = litEnd - litStart;
    System.arraycopy(orig.lit, litStart, lit, 0, litSize);
    longLengthType = orig.longLengthType;
    longLengthPos = orig.longLengthPos;
    if (longLengthType != LLT_NONE) {
      // as in the reference, a long length at endIdx is kept, though it is past the chunk
      if (orig.longLengthPos < startIdx || orig.longLengthPos > endIdx) {
        longLengthType = LLT_NONE;
      } else {
        longLengthPos = orig.longLengthPos - startIdx;
      }
    }
  }

  /** ZSTD_countSeqStoreLiteralsBytes: the literals of the sequences [from, to) */
  int countLiteralsBytes(int from, int to) {
    long literalsBytes = 0;
    for (int i = from; i < to; i++) {
      literalsBytes += litLength[i];
      if (i == longLengthPos && longLengthType == LLT_LITERAL_LENGTH) {
        literalsBytes += 0x10000;
      }
    }
    return (int) literalsBytes;
  }

  /** ZSTD_countSeqStoreMatchBytes: the match bytes of the sequences [from, to) */
  int countMatchBytes(int from, int to) {
    long matchBytes = 0;
    for (int i = from; i < to; i++) {
      matchBytes += mlBase[i] + MINMATCH;
      if (i == longLengthPos && longLengthType == LLT_MATCH_LENGTH) {
        matchBytes += 0x10000;
      }
    }
    return (int) matchBytes;
  }

  /** ZSTD_resetSeqStore */
  void reset() {
    nbSeq = 0;
    litSize = 0;
    longLengthType = LLT_NONE;
  }

  /** ZSTD_storeSeq: copies litLength literals from src at literals, then records the sequence. */
  void storeSeq(int litLen, byte[] src, int literals, int offBaseValue, int matchLength) {
    System.arraycopy(src, literals, lit, litSize, litLen);
    litSize += litLen;
    storeSeqOnly(litLen, offBaseValue, matchLength);
  }

  /** ZSTD_storeSeqOnly */
  void storeSeqOnly(int litLen, int offBaseValue, int matchLength) {
    if (litLen > 0xFFFF) {
      longLengthType = LLT_LITERAL_LENGTH;
      longLengthPos = nbSeq;
    }
    litLength[nbSeq] = litLen & 0xFFFF;
    offBase[nbSeq] = offBaseValue;
    int ml = matchLength - MINMATCH;
    if (ml > 0xFFFF) {
      longLengthType = LLT_MATCH_LENGTH;
      longLengthPos = nbSeq;
    }
    mlBase[nbSeq] = ml & 0xFFFF;
    nbSeq++;
  }

  /** ZSTD_storeLastLiterals */
  void storeLastLiterals(byte[] src, int anchor, int lastLLSize) {
    System.arraycopy(src, anchor, lit, litSize, lastLLSize);
    litSize += lastLLSize;
  }

  /**
   * ZSTD_seqToCodes, counting the codes of each table as they are written: llCount, ofCount and
   * mlCount, of at least MAX_LL + 1, MAX_OFF + 1 and MAX_ML + 1 entries, are cleared and then hold
   * the number of times each code occurs.
   */
  void seqToCodes(int[] llCount, int[] ofCount, int[] mlCount) {
    Arrays.fill(llCount, 0, MAX_LL + 1, 0);
    Arrays.fill(ofCount, 0, ZstdCompressInternal.MAX_OFF + 1, 0);
    Arrays.fill(mlCount, 0, MAX_ML + 1, 0);
    final byte[] llc = llCode;
    final byte[] ofc = ofCode;
    final byte[] mlc = mlCode;
    final int n = nbSeq;
    for (int u = 0; u < n; u++) {
      int ll = llCode(litLength[u]);
      int of = highbit32(offBase[u]);
      int ml = mlCode(mlBase[u]);
      llc[u] = (byte) ll;
      ofc[u] = (byte) of;
      mlc[u] = (byte) ml;
      llCount[ll]++;
      ofCount[of]++;
      mlCount[ml]++;
    }
    if (longLengthType == LLT_LITERAL_LENGTH) {
      llCount[llc[longLengthPos]]--;
      llc[longLengthPos] = (byte) MAX_LL;
      llCount[MAX_LL]++;
    }
    if (longLengthType == LLT_MATCH_LENGTH) {
      mlCount[mlc[longLengthPos]]--;
      mlc[longLengthPos] = (byte) MAX_ML;
      mlCount[MAX_ML]++;
    }
  }

}
