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
package org.apache.hadoop.hbase.io.compress.pure;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.luben.zstd.Zstd;
import java.util.Arrays;
import java.util.zip.CRC32;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.pure.ZstdLevelTestInputs.InputClass;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameOptions;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdTuning;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The size budget settings of levels 1 to 7 write frames that zstd-jni and the Java decompressor
 * read back to the input, the same frames each time, at most 1% more than 5% or 10% larger than the
 * level's own on one variant of each benchmark input class. The frames are pinned by the CRC-32 of
 * all of them together, so a change to what the settings write fails here.
 */
@Tag(SmallTests.TAG)
public class TestZstdSizeBudget {

  private static final int[] BUDGETS = { 5, 10 };

  /** CRC-32 of the frames of levels 1 to 7 for each budget, over all input classes in order. */
  private static final long[][] PINNED = {
    { 0xD1BF5395L, 0x78BE28F4L, 0x78BE28F4L, 0x576F375DL, 0x8B50592EL, 0x4709F2E7L, 0x4709F2E7L },
    { 0xD1BF5395L, 0xD1BF5395L, 0xF264D094L, 0xF264D094L, 0x78BE28F4L, 0x78BE28F4L, 0x78BE28F4L } };

  private static byte[] compress(ZstdLevelCompressor c, byte[] in) {
    byte[] out = new byte[c.maxCompressedLength(in.length)];
    return Arrays.copyOf(out, c.compress(in, 0, in.length, out, 0, out.length));
  }

  @Test
  public void testBudgets() {
    ZstdDecompressor d = new ZstdDecompressor();
    StringBuilder crcs = new StringBuilder();
    boolean pinnedMatch = true;
    for (int b = 0; b < BUDGETS.length; b++) {
      for (int level = 1; level <= 7; level++) {
        ZstdTuning t = ZstdTuning.forSizeBudget(level, BUDGETS[b]);
        ZstdLevelCompressor c = new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, t);
        ZstdLevelCompressor ref = new ZstdLevelCompressor(level);
        CRC32 crc = new CRC32();
        for (InputClass ic : InputClass.values()) {
          String id = "level " + level + " budget " + BUDGETS[b] + " " + ic;
          byte[] in = ZstdLevelTestInputs.get(ic).getData();
          byte[] frame = compress(c, in);
          assertArrayEquals(in, Zstd.decompress(frame, in.length), id + ": zstd-jni");
          byte[] back = new byte[in.length];
          assertEquals(in.length, d.decompress(frame, 0, frame.length, back, 0, back.length), id);
          assertArrayEquals(in, back, id + ": Java");
          assertArrayEquals(frame, compress(c, in), id + ": reused");
          assertArrayEquals(frame,
            compress(new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, t), in),
            id + ": new");
          long refLength = compress(ref, in).length;
          // the budget holds for each benchmark input in total, and within 1% more on each variant
          assertTrue(frame.length * 100L <= refLength * (100 + BUDGETS[b] + 1),
            id + ": " + frame.length + " against " + refLength);
          crc.update(frame, 0, frame.length);
        }
        crcs.append(String.format("0x%08XL, ", crc.getValue()));
        pinnedMatch &= crc.getValue() == PINNED[b][level - 1];
      }
      crcs.append("/ ");
    }
    assertTrue(pinnedMatch, "frames changed: " + crcs);
  }

  @Test
  public void testSettings() {
    for (int level = -7; level <= 22; level++) {
      assertSame(ZstdTuning.DEFAULT, ZstdTuning.forSizeBudget(level, 0));
    }
    assertSame(ZstdTuning.DEFAULT, ZstdTuning.forSizeBudget(8, 5));
    assertSame(ZstdTuning.DEFAULT, ZstdTuning.forSizeBudget(-1, 10));
    assertThrows(IllegalArgumentException.class, () -> ZstdTuning.forSizeBudget(1, 7));
    assertThrows(IllegalArgumentException.class, () -> ZstdTuning.DEFAULT.withParametersLevel(23));
    assertEquals(ZstdTuning.of(7, -1, 0).withParametersLevel(2), ZstdTuning.forSizeBudget(3, 10));
  }

  @Test
  public void testCodecConfiguration() {
    Configuration conf = new Configuration();
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 3);
    conf.setInt(ZstdCodec.ZSTD_SIZE_BUDGET_KEY, 10);
    conf.setInt(ZstdCodec.ZSTD_MIN_MATCH_KEY, 4);
    assertEquals(ZstdTuning.forSizeBudget(3, 10), ZstdCodec.getTuning(conf));
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 0);
    assertEquals(ZstdTuning.forSizeBudget(3, 10), ZstdCodec.getTuning(conf));
    conf.setInt(ZstdCodec.ZSTD_SIZE_BUDGET_KEY, 0);
    assertEquals(ZstdTuning.of(4, -1, 0), ZstdCodec.getTuning(conf));
    conf.setInt(ZstdCodec.ZSTD_SIZE_BUDGET_KEY, 3);
    assertThrows(IllegalArgumentException.class, () -> ZstdCodec.getTuning(conf));
  }
}
