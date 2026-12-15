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
 * <li>A parameters level makes the compressor use the parameters of that level in place of its own,
 * before the other settings are applied.</li>
 * </ul>
 * {@link #forSizeBudget(int, int)} gives, for a level and a size budget of 5% or 10%, settings
 * whose output is at most that much larger than the level's own on the benchmark inputs, chosen for
 * compression speed. With only the first two settings the output is that of the reference
 * implementation with the same parameters. {@link #DEFAULT} changes nothing.
 */
@InterfaceAudience.Private
public final class ZstdTuning {

  /** The level's own parameters. */
  public static final ZstdTuning DEFAULT = new ZstdTuning(0, -1, 0, false);

  /** The smallest and largest minimum match lengths of the reference implementation. */
  public static final int MIN_MATCH_MIN = 3;
  public static final int MIN_MATCH_MAX = 7;

  /** The range of parameters levels. */
  public static final int PARAMETERS_LEVEL_MIN = -7;
  public static final int PARAMETERS_LEVEL_MAX = 22;

  private final int minMatch;
  private final int targetLength;
  private final int literalsMinGain;
  private final boolean predefinedSequences;
  private final int parametersLevel;

  private ZstdTuning(int minMatch, int targetLength, int literalsMinGain,
    boolean predefinedSequences) {
    this(minMatch, targetLength, literalsMinGain, predefinedSequences, 0);
  }

  private ZstdTuning(int minMatch, int targetLength, int literalsMinGain,
    boolean predefinedSequences, int parametersLevel) {
    this.parametersLevel = parametersLevel;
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

  /**
   * The settings of each size budget for levels 1 to 7: parameters level and minimum match length.
   * Measured on the benchmark inputs (HFile blocks with and without FAST_DIFF, WAL values, RPC cell
   * blocks, incompressible and repetitive data), each is the fastest compressing setting found
   * whose output is at most 5% or 10% larger than the level's own on each input in total, and at
   * most 1% more than that on each of its variants.
   */
  private static final int[][] BUDGET_5 =
    { { 1, 7 }, { 2, 6 }, { 2, 6 }, { 2, 5 }, { 3, 0 }, { 3, 4 }, { 3, 4 } };
  private static final int[][] BUDGET_10 =
    { { 1, 7 }, { 1, 7 }, { 2, 7 }, { 2, 7 }, { 2, 6 }, { 2, 6 }, { 2, 6 } };

  /**
   * Settings for a compressor at the given level whose output is at most the given percentage
   * larger than the level's own on the benchmark inputs, and which compress faster. With a budget
   * of 0, and for levels without settings of their own (below 1 and above 7), the result is
   * {@link #DEFAULT}.
   * @param level   the compressor's level
   * @param percent the size budget: 0, 5 or 10
   * @throws IllegalArgumentException if the budget is not 0, 5 or 10
   */
  public static ZstdTuning forSizeBudget(int level, int percent) {
    int[][] table;
    switch (percent) {
      case 0:
        return DEFAULT;
      case 5:
        table = BUDGET_5;
        break;
      case 10:
        table = BUDGET_10;
        break;
      default:
        throw new IllegalArgumentException("Illegal size budget " + percent);
    }
    if (level < 1 || level > table.length) {
      return DEFAULT;
    }
    int[] t = table[level - 1];
    return of(t[1], -1, 0).withParametersLevel(t[0] == level ? 0 : t[0]);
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

  /** The level whose parameters the compressor uses, or 0 for the compressor's own level. */
  public int getParametersLevel() {
    return parametersLevel;
  }

  /**
   * These settings with the parameters of the given level used in place of the compressor's own.
   * @param level a level in [-7, 22], or 0 for the compressor's own
   * @throws IllegalArgumentException if the level is out of range
   */
  public ZstdTuning withParametersLevel(int level) {
    if (level < PARAMETERS_LEVEL_MIN || level > PARAMETERS_LEVEL_MAX) {
      throw new IllegalArgumentException("Illegal parameters level " + level);
    }
    if (
      level == 0 && minMatch == 0 && targetLength == -1 && literalsMinGain == 0
        && !predefinedSequences
    ) {
      return DEFAULT;
    }
    return new ZstdTuning(minMatch, targetLength, literalsMinGain, predefinedSequences, level);
  }

  /** The level whose parameters a compressor at the given level uses. */
  int parametersLevel(int level) {
    return parametersLevel != 0 ? parametersLevel : level;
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
      && literalsMinGain == t.literalsMinGain && predefinedSequences == t.predefinedSequences
      && parametersLevel == t.parametersLevel;
  }

  @Override
  public int hashCode() {
    return (((minMatch * 31 + targetLength) * 31 + literalsMinGain) * 2
      + (predefinedSequences ? 1 : 0)) * 31 + parametersLevel;
  }

  @Override
  public String toString() {
    return "ZstdTuning[minMatch=" + minMatch + ", targetLength=" + targetLength
      + ", literalsMinGain=" + literalsMinGain + ", predefinedSequences=" + predefinedSequences
      + ", parametersLevel=" + parametersLevel + "]";
  }
}
