/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * Settings that change what the level compressor writes, for a different balance of speed and
 * compressed size than the level's own. Every setting writes valid Zstandard frames, which any
 * decoder reads, and output depends only on the input, the level and these settings.
 * <ul>
 * <li>A minimum match length replaces the level's, as the reference implementation's minMatch
 * parameter does: longer minimum matches give fewer, longer sequences.</li>
 * <li>A target length replaces the level's, as the reference implementation's targetLength
 * parameter does. With the fast strategy (levels 1 and 2 on inputs of up to 128 KiB, and the
 * negative levels) a target length above 0 leaves literals uncompressed.</li>
 * <li>A minimum literals gain, in percent, keeps the literals of a block uncompressed unless their
 * Huffman coding makes them at least that much smaller, as estimated from the code lengths before
 * the literals are encoded and checked again after; 0 keeps the level's own rule, and 100 never
 * compresses literals.</li>
 * <li>Predefined sequence tables encode the literal lengths, offsets and match lengths of every
 * block with the distributions the format predefines, so a block carries no table descriptions and
 * its decoder builds no tables. The offset distribution covers offset codes up to 28, offsets below
 * 2^28; a block with a larger offset chooses its offset table as the level does.</li>
 * </ul>
 * With only the first two settings the output is that of the reference implementation with the same
 * parameters. {@link #DEFAULT} changes nothing.
 */
@InterfaceAudience.Private
public final class ZstdTuning {

  /** The level's own parameters. */
  public static final ZstdTuning DEFAULT = new ZstdTuning(0, -1, 0, false);

  /** The smallest and largest minimum match lengths of the reference implementation. */
  public static final int MIN_MATCH_MIN = 3;
  public static final int MIN_MATCH_MAX = 7;

  private final int minMatch;
  private final int targetLength;
  private final int literalsMinGain;
  private final boolean predefinedSequences;

  private ZstdTuning(int minMatch, int targetLength, int literalsMinGain,
    boolean predefinedSequences) {
    this.minMatch = minMatch;
    this.targetLength = targetLength;
    this.literalsMinGain = literalsMinGain;
    this.predefinedSequences = predefinedSequences;
  }

  /** As {@link #of(int, int, int, boolean)}, with the sequence tables the level chooses. */
  public static ZstdTuning of(int minMatch, int targetLength, int literalsMinGain) {
    return of(minMatch, targetLength, literalsMinGain, false);
  }

  /**
   * @param minMatch            the minimum match length, in [3, 7], or 0 for the level's
   * @param targetLength        the target length, in [0, 131072], or -1 for the level's
   * @param literalsMinGain     the least gain of Huffman coded literals, in percent, in [0, 100]
   * @param predefinedSequences whether sequences are encoded with the predefined distributions
   * @throws IllegalArgumentException if a setting is out of its range
   */
  public static ZstdTuning of(int minMatch, int targetLength, int literalsMinGain,
    boolean predefinedSequences) {
    if (minMatch != 0 && (minMatch < MIN_MATCH_MIN || minMatch > MIN_MATCH_MAX)) {
      throw new IllegalArgumentException("Illegal minimum match length " + minMatch);
    }
    if (targetLength < -1 || targetLength > ZstdCParams.ZSTD_TARGETLENGTH_MAX) {
      throw new IllegalArgumentException("Illegal target length " + targetLength);
    }
    if (literalsMinGain < 0 || literalsMinGain > 100) {
      throw new IllegalArgumentException("Illegal literals gain " + literalsMinGain);
    }
    if (minMatch == 0 && targetLength == -1 && literalsMinGain == 0 && !predefinedSequences) {
      return DEFAULT;
    }
    return new ZstdTuning(minMatch, targetLength, literalsMinGain, predefinedSequences);
  }

  public int getMinMatch() {
    return minMatch;
  }

  public int getTargetLength() {
    return targetLength;
  }

  public int getLiteralsMinGain() {
    return literalsMinGain;
  }

  public boolean isPredefinedSequences() {
    return predefinedSequences;
  }

  /** The level's parameters with these settings applied. */
  ZstdCParams apply(ZstdCParams cp) {
    if (this == DEFAULT) {
      return cp;
    }
    return new ZstdCParams(cp.windowLog, cp.chainLog, cp.hashLog, cp.searchLog,
      minMatch != 0 ? minMatch : cp.minMatch, targetLength >= 0 ? targetLength : cp.targetLength,
      cp.strategy, literalsMinGain, predefinedSequences);
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof ZstdTuning)) {
      return false;
    }
    ZstdTuning t = (ZstdTuning) o;
    return minMatch == t.minMatch && targetLength == t.targetLength
      && literalsMinGain == t.literalsMinGain && predefinedSequences == t.predefinedSequences;
  }

  @Override
  public int hashCode() {
    return ((minMatch * 31 + targetLength) * 31 + literalsMinGain) * 2
      + (predefinedSequences ? 1 : 0);
  }

  @Override
  public String toString() {
    return "ZstdTuning[minMatch=" + minMatch + ", targetLength=" + targetLength
      + ", literalsMinGain=" + literalsMinGain + ", predefinedSequences=" + predefinedSequences
      + "]";
  }
}
