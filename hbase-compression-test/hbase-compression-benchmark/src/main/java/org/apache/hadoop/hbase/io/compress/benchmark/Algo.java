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
package org.apache.hadoop.hbase.io.compress.benchmark;

import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdTuning;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The algorithm and level combinations the benchmarks measure. Zstandard is measured at its default
 * level, one negative level, one fast level and one high level, and at one level of each of the
 * greedy, lazy and lazy2 strategies and of one binary tree strategy as the reference parameter
 * table selects them for sources of up to 128 KiB, such as 64 KiB HFile blocks: levels 5 (greedy),
 * 6 (lazy), 7 (lazy2) and 16 (btultra). Smaller sources select other rows of the table, so at the
 * same levels WAL values and RPC cell blocks of a few KiB use lazy, lazy2 and lazy2 (and btultra2).
 * Brotli is measured at quality 1, at quality 5 and at HBase's default quality, 6.
 * <p>
 * The tuned entries apply {@link ZstdTuning} settings to a level of HBase's Java codec. They are
 * measured only when named. The Java codec writes the data that every implementation's
 * decompression benchmark reads, and the library-backed implementation compresses at the level
 * without the settings, which it does not have.
 */
@InterfaceAudience.Private
public enum Algo {
  SNAPPY(Compression.Algorithm.SNAPPY, 0),
  LZ4(Compression.Algorithm.LZ4, 0),
  LZO(Compression.Algorithm.LZO, 0),
  ZSTD_NEG5(Compression.Algorithm.ZSTD, -5),
  ZSTD_1(Compression.Algorithm.ZSTD, 1),
  ZSTD_3(Compression.Algorithm.ZSTD, 3),
  ZSTD_5(Compression.Algorithm.ZSTD, 5),
  ZSTD_6(Compression.Algorithm.ZSTD, 6),
  ZSTD_7(Compression.Algorithm.ZSTD, 7),
  ZSTD_9(Compression.Algorithm.ZSTD, 9),
  ZSTD_16(Compression.Algorithm.ZSTD, 16),
  BZIP2(Compression.Algorithm.BZIP2, 0),
  BROTLI_1(Compression.Algorithm.BROTLI, 1),
  BROTLI_5(Compression.Algorithm.BROTLI, 5),
  BROTLI_6(Compression.Algorithm.BROTLI, 6),
  /** Level 1 with uncompressed literals */
  ZSTD_1_RAW(1, 0, 1, 0),
  /** Level 1 with a minimum match length of 4 and uncompressed literals */
  ZSTD_1_M4_RAW(1, 4, 1, 0),
  /** Level 1 with a minimum match length of 7 and uncompressed literals */
  ZSTD_1_M7_RAW(1, 7, 1, 0),
  /** Level 2 with uncompressed literals */
  ZSTD_2_RAW(2, 0, 1, 0),
  /** Level 3 with uncompressed literals */
  ZSTD_3_RAW(3, 0, -1, 100),
  /** Level 1 with literals Huffman coded only when that makes them at least 12% smaller */
  ZSTD_1_LG12(1, 0, -1, 12),
  /** Level 1 with literals Huffman coded only when that makes them at least 14% smaller */
  ZSTD_1_LG14(1, 0, -1, 14),
  /** Level 1 with literals Huffman coded only when that makes them at least 16% smaller */
  ZSTD_1_LG16(1, 0, -1, 16),
  /** Level 1 with predefined sequence tables */
  ZSTD_1_PRE(1, 0, -1, 0, true),
  /** Level 1 with predefined sequence tables and uncompressed literals */
  ZSTD_1_PRE_RAW(1, 0, 1, 0, true),
  /** Level 3 with predefined sequence tables */
  ZSTD_3_PRE(3, 0, -1, 0, true),
  /** Level 1 with the settings of the 5% size budget */
  ZSTD_1_SB5(1, 5),
  /** Level 1 with the settings of the 10% size budget */
  ZSTD_1_SB10(1, 10),
  /** Level 3 with the settings of the 5% size budget */
  ZSTD_3_SB5(3, 5),
  /** Level 3 with the settings of the 10% size budget */
  ZSTD_3_SB10(3, 10),
  /** Level 5 with the settings of the 5% size budget */
  ZSTD_5_SB5(5, 5),
  /** Level 5 with the settings of the 10% size budget */
  ZSTD_5_SB10(5, 10),
  /** Level 7 with the settings of the 5% size budget */
  ZSTD_7_SB5(7, 5),
  /** Level 7 with the settings of the 10% size budget */
  ZSTD_7_SB10(7, 10);

  /** The level HBase's and Hadoop's Zstandard codecs use when none is configured. */
  public static final int ZSTD_DEFAULT_LEVEL = 3;

  private final Compression.Algorithm algorithm;
  private final int level;
  private final ZstdTuning tuning;
  private final int sizeBudget;

  Algo(Compression.Algorithm algorithm, int level) {
    this.algorithm = algorithm;
    this.level = level;
    this.tuning = ZstdTuning.DEFAULT;
    this.sizeBudget = 0;
  }

  Algo(int level, int sizeBudget) {
    this.algorithm = Compression.Algorithm.ZSTD;
    this.level = level;
    this.tuning = ZstdTuning.forSizeBudget(level, sizeBudget);
    this.sizeBudget = sizeBudget;
  }

  Algo(int level, int minMatch, int targetLength, int literalsMinGain) {
    this(level, minMatch, targetLength, literalsMinGain, false);
  }

  Algo(int level, int minMatch, int targetLength, int literalsMinGain,
    boolean predefinedSequences) {
    this.algorithm = Compression.Algorithm.ZSTD;
    this.level = level;
    this.tuning = ZstdTuning.of(minMatch, targetLength, literalsMinGain, predefinedSequences);
    this.sizeBudget = 0;
  }

  /** The size budget, in percent, whose settings the entry uses, or 0. */
  public int getSizeBudget() {
    return sizeBudget;
  }

  /** The settings the Java Zstandard codec applies to the level. */
  public ZstdTuning getTuning() {
    return tuning;
  }

  /** Whether the entry applies settings to a level, and is measured only when named. */
  public boolean isTuned() {
    return tuning != ZstdTuning.DEFAULT;
  }

  public Compression.Algorithm getAlgorithm() {
    return algorithm;
  }

  /** The compression level, or 0 for algorithms without levels. */
  public int getLevel() {
    return level;
  }

  public boolean isZstd() {
    return algorithm == Compression.Algorithm.ZSTD;
  }

  public boolean isBrotli() {
    return algorithm == Compression.Algorithm.BROTLI;
  }

  /** Whether there is a library-backed codec for the algorithm. */
  public boolean hasJniImpl() {
    return this != LZO && this != BZIP2;
  }

  /**
   * The implementation whose output the decompression benchmarks read: the library-backed codec
   * where there is one, so that every decoder of an algorithm reads identical bytes. Otherwise, and
   * for the tuned entries, HBase's Java codec, which works through every HBase path without native
   * code.
   */
  public Impl getReferenceImpl() {
    return hasJniImpl() && !isTuned() ? Impl.JNI : Impl.JAVA;
  }

  /**
   * System property naming the implementation whose output the decompression benchmarks read
   * instead of {@link #getReferenceImpl()}, for example {@code JAVA} to measure the decoding of
   * blocks written by HBase's Java codec. Setup still checks every direction against the reference
   * implementation.
   */
  public static final String WRITER_PROPERTY = "hbase.compress.benchmark.writer";

  /** The implementation that writes the data decompressed, see {@link #WRITER_PROPERTY}. */
  public Impl getWriterImpl() {
    String writer = System.getProperty(WRITER_PROPERTY, "").trim();
    return writer.isEmpty() ? getReferenceImpl() : Impl.valueOf(writer);
  }
}
