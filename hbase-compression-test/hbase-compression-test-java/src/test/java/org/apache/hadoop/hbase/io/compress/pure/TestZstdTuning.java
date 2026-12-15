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
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.util.ZstdVersion;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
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
 * The level compressor with {@link ZstdTuning} settings writes frames that zstd-jni and the Java
 * decompressor read back to the input, the same frames each time. With a minimum match length or a
 * target length only, the frames are those zstd-jni writes with the same parameters. A literals
 * gain of 0 writes the level's own frames, and a gain of 100 leaves all literals uncompressed, as a
 * target length above 0 does with the fast strategy and as the negative levels do. With predefined
 * sequence tables every block that has sequences encodes them with the predefined distributions.
 * The codec reads the settings from its configuration.
 * <p>
 * The throughput settings of levels 3 to 7 write frames that zstd-jni and the Java decompressor
 * read back to the input, the same frames each time, at most a few percent larger than the level's
 * own on one variant of each benchmark input class. The frames are pinned by the CRC-32 of all of
 * them together, so a change to what the settings write fails here. Unless configured otherwise the
 * codec uses the throughput settings, and with the reference tuning writes the frames of zstd-jni
 * at the same level.
 */
@Tag(SmallTests.TAG)
public class TestZstdTuning {

  private static final int[] LEVELS = { -1, 1, 2, 3, 5 };
  /** minimum match, target length, literals gain, predefined sequence tables (1) */
  private static final int[][] SETTINGS = { { 0, 1, 0, 0 }, { 4, 1, 0, 0 }, { 5, 1, 0, 0 },
    { 7, 1, 0, 0 }, { 7, -1, 0, 0 }, { 4, -1, 0, 0 }, { 0, -1, 15, 0 }, { 0, -1, 100, 0 },
    { 7, 1, 30, 0 }, { 0, -1, 0, 1 }, { 0, 1, 0, 1 }, { 4, -1, 15, 1 } };

  private static ZstdTuning tuning(int[] s) {
    return ZstdTuning.of(s[0], s[1], s[2], s[3] == 1);
  }

  private static Map<String, byte[]> inputs() {
    Map<String, byte[]> inputs = new LinkedHashMap<>();
    inputs.put("empty", new byte[0]);
    inputs.put("one-byte", new byte[] { 'x' });
    for (InputClass c : InputClass.values()) {
      inputs.put(c.name(), ZstdLevelTestInputs.get(c).getData());
    }
    return inputs;
  }

  private static byte[] compress(ZstdLevelCompressor c, byte[] in) {
    byte[] out = new byte[c.maxCompressedLength(in.length)];
    return Arrays.copyOf(out, c.compress(in, 0, in.length, out, 0, out.length));
  }

  @Test
  public void testValidAndDeterministic() {
    ZstdDecompressor d = new ZstdDecompressor();
    for (int level : LEVELS) {
      for (int[] s : SETTINGS) {
        ZstdTuning t = tuning(s);
        ZstdLevelCompressor c = new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, t);
        for (Map.Entry<String, byte[]> e : inputs().entrySet()) {
          String id = "level " + level + " " + t + " " + e.getKey();
          byte[] in = e.getValue();
          byte[] frame = compress(c, in);
          if (t.isPredefinedSequences()) {
            assertPredefinedSequences(frame, id);
          }
          assertArrayEquals(in, Zstd.decompress(frame, in.length), id + ": zstd-jni");
          byte[] back = new byte[in.length];
          assertEquals(in.length, d.decompress(frame, 0, frame.length, back, 0, back.length), id);
          assertArrayEquals(in, back, id + ": Java");
          assertArrayEquals(frame, compress(c, in), id + ": reused");
          assertArrayEquals(frame,
            compress(new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, t), in),
            id + ": new");
        }
      }
    }
  }

  @Test
  public void testSameAsReferenceWithTheSameParameters() {
    boolean sameVersion = ZstdVersion.VERSION.startsWith("1.5.7");
    for (int level : LEVELS) {
      for (int[] s : SETTINGS) {
        if (s[2] != 0 || s[3] != 0) {
          continue;
        }
        ZstdTuning t = ZstdTuning.of(s[0], s[1], 0);
        ZstdLevelCompressor c = new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, t);
        for (Map.Entry<String, byte[]> e : inputs().entrySet()) {
          String id = "level " + level + " " + t + " " + e.getKey();
          byte[] in = e.getValue();
          try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
            ctx.setLevel(level);
            ctx.setChecksum(true);
            if (s[0] != 0) {
              ctx.setMinMatch(s[0]);
            }
            if (s[1] >= 0) {
              ctx.setTargetLength(s[1]);
            }
            byte[] ref = ctx.compress(in);
            byte[] frame = compress(c, in);
            if (sameVersion) {
              assertArrayEquals(ref, frame, id);
            } else {
              assertTrue(frame.length <= ref.length * 102L / 100 + 16, id);
            }
          }
        }
      }
    }
  }

  @Test
  public void testLiteralsGain() {
    for (int level : LEVELS) {
      ZstdLevelCompressor plain = new ZstdLevelCompressor(level);
      ZstdLevelCompressor none =
        new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, ZstdTuning.of(0, -1, 0));
      ZstdLevelCompressor raw =
        new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, ZstdTuning.of(0, -1, 100));
      // with the fast strategy a target length of 1 searches as a target length of 0 does
      ZstdLevelCompressor rawByTargetLength =
        new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, ZstdTuning.of(0, 1, 0));
      long plainTotal = 0;
      long rawTotal = 0;
      for (Map.Entry<String, byte[]> e : inputs().entrySet()) {
        byte[] in = e.getValue();
        String id = "level " + level + " " + e.getKey();
        byte[] p = compress(plain, in);
        byte[] r = compress(raw, in);
        assertArrayEquals(p, compress(none, in), id);
        if (level <= 1) {
          assertArrayEquals(compress(rawByTargetLength, in), r, id);
        }
        plainTotal += p.length;
        rawTotal += r.length;
      }
      if (level < 0) {
        // the negative levels leave literals uncompressed already
        assertEquals(plainTotal, rawTotal, "level " + level);
      } else {
        assertTrue(rawTotal > plainTotal, "level " + level);
      }
    }
  }

  /**
   * Asserts that every compressed block of the frame that has sequences encodes the literal
   * lengths, offsets and match lengths with the predefined distributions: compression mode zero for
   * all three in the symbol compression modes byte of its sequences section.
   */
  private static void assertPredefinedSequences(byte[] f, String id) {
    int p = 4;
    int fhd = f[p++] & 0xFF;
    boolean singleSegment = (fhd & 0x20) != 0;
    int[] dictIdSizes = { 0, 1, 2, 4 };
    int fcsFlag = fhd >>> 6;
    int fcsSize = fcsFlag == 0 ? (singleSegment ? 1 : 0) : 1 << fcsFlag;
    p += (singleSegment ? 0 : 1) + dictIdSizes[fhd & 3] + fcsSize;
    boolean last;
    int blocks = 0;
    do {
      int header = (f[p] & 0xFF) | (f[p + 1] & 0xFF) << 8 | (f[p + 2] & 0xFF) << 16;
      p += 3;
      last = (header & 1) != 0;
      int type = (header >>> 1) & 3;
      int size = header >>> 3;
      if (type == 1) {
        size = 1;
      } else if (type == 2) {
        int q = p;
        int b0 = f[q] & 0xFF;
        int litType = b0 & 3;
        int sizeFormat = (b0 >>> 2) & 3;
        if (litType < 2) {
          int lhSize = (sizeFormat & 1) == 0 ? 1 : sizeFormat == 1 ? 2 : 3;
          int regen =
            (b0 | (f[q + 1] & 0xFF) << 8 | (f[q + 2] & 0xFF) << 16) >>> (lhSize == 1 ? 3 : 4)
              & ((1 << (lhSize * 8 - (lhSize == 1 ? 3 : 4))) - 1);
          q += lhSize + (litType == 0 ? regen : 1);
        } else {
          int lhSize = sizeFormat < 2 ? 3 : sizeFormat == 2 ? 4 : 5;
          int bits = sizeFormat < 2 ? 10 : sizeFormat == 2 ? 14 : 18;
          long h = 0;
          for (int i = 0; i < lhSize; i++) {
            h |= (long) (f[q + i] & 0xFF) << (8 * i);
          }
          int compressed = (int) (h >>> (4 + bits)) & ((1 << bits) - 1);
          q += lhSize + compressed;
        }
        int nb = f[q++] & 0xFF;
        if (nb != 0) {
          q += nb < 128 ? 0 : nb < 255 ? 1 : 2;
          assertEquals(0, (f[q] & 0xFF) >>> 2, id + ": block " + blocks);
        }
      }
      p += size;
      blocks++;
    } while (!last);
  }

  @Test
  public void testSettings() {
    assertSame(ZstdTuning.REFERENCE, ZstdTuning.of(0, -1, 0));
    assertSame(ZstdTuning.REFERENCE, ZstdTuning.of(0, -1, 0, false));
    assertEquals(ZstdTuning.of(7, 1, 0), ZstdTuning.of(7, 1, 0));
    assertEquals(ZstdTuning.of(0, -1, 0, true), ZstdTuning.of(0, -1, 0, true));
    assertTrue(!ZstdTuning.of(0, -1, 0, true).equals(ZstdTuning.REFERENCE));
    for (int[] bad : new int[][] { { 2, -1, 0 }, { 8, -1, 0 }, { -1, -1, 0 }, { 0, -2, 0 },
      { 0, 131073, 0 }, { 0, -1, -1 }, { 0, -1, 101 } }) {
      assertThrows(IllegalArgumentException.class, () -> ZstdTuning.of(bad[0], bad[1], bad[2]),
        Arrays.toString(bad));
    }
  }

  @Test
  public void testCodecConfiguration() {
    Configuration conf = new Configuration();
    // the tuning settings apply only with the reference parameters
    conf.set(ZstdCodec.ZSTD_TUNING_KEY, ZstdCodec.ZSTD_TUNING_REFERENCE);
    assertSame(ZstdTuning.REFERENCE, ZstdCodec.getTuning(conf));
    conf.setInt(ZstdCodec.ZSTD_MIN_MATCH_KEY, 7);
    conf.setInt(ZstdCodec.ZSTD_TARGET_LENGTH_KEY, 1);
    conf.setInt(ZstdCodec.ZSTD_LITERALS_MIN_GAIN_KEY, 20);
    assertEquals(ZstdTuning.of(7, 1, 20), ZstdCodec.getTuning(conf));
    conf.setBoolean(ZstdCodec.ZSTD_PREDEFINED_SEQUENCES_KEY, true);
    assertEquals(ZstdTuning.of(7, 1, 20, true), ZstdCodec.getTuning(conf));
    conf.setBoolean(ZstdCodec.ZSTD_PREDEFINED_SEQUENCES_KEY, false);
    ZstdCodec codec = new ZstdCodec();
    codec.setConf(conf);
    ZstdCodec.HadoopZstdCompressor c = (ZstdCodec.HadoopZstdCompressor) codec.createCompressor();
    assertEquals(ZstdTuning.of(7, 1, 20), ((ZstdLevelCompressor) c.compressor).getTuning());
    Configuration other = new Configuration(conf);
    other.setInt(ZstdCodec.ZSTD_MIN_MATCH_KEY, 0);
    c.reinit(other);
    assertEquals(ZstdTuning.of(0, 1, 20), ((ZstdLevelCompressor) c.compressor).getTuning());
    conf.setInt(ZstdCodec.ZSTD_MIN_MATCH_KEY, 9);
    assertThrows(IllegalArgumentException.class, () -> ZstdCodec.getTuning(conf));
  }

  /** CRC-32 of the throughput frames of levels 3 to 7, over all input classes in order. */
  private static final long[] THROUGHPUT_PINNED =
    { 0x78BE28F4L, 0x576F375DL, 0x8B50592EL, 0x4709F2E7L, 0x4709F2E7L };

  @Test
  public void testThroughput() {
    ZstdDecompressor d = new ZstdDecompressor();
    StringBuilder crcs = new StringBuilder();
    boolean pinnedMatch = true;
    for (int level = ZstdTuning.THROUGHPUT_LEVEL_MIN; level
        <= ZstdTuning.THROUGHPUT_LEVEL_MAX; level++) {
      ZstdTuning t = ZstdTuning.throughput(level);
      ZstdLevelCompressor c = new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, t);
      ZstdLevelCompressor ref = new ZstdLevelCompressor(level);
      CRC32 crc = new CRC32();
      for (InputClass ic : InputClass.values()) {
        String id = "level " + level + " throughput " + ic;
        byte[] in = ZstdLevelTestInputs.get(ic).getData();
        byte[] frame = compress(c, in);
        assertArrayEquals(in, Zstd.decompress(frame, in.length), id + ": zstd-jni");
        byte[] back = new byte[in.length];
        assertEquals(in.length, d.decompress(frame, 0, frame.length, back, 0, back.length), id);
        assertArrayEquals(in, back, id + ": Java");
        assertArrayEquals(frame, compress(c, in), id + ": reused");
        assertArrayEquals(frame,
          compress(new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, t), in), id + ": new");
        long refLength = compress(ref, in).length;
        // a few percent larger on each benchmark input in total, at most 6% on a single variant
        assertTrue(frame.length * 100L <= refLength * 106,
          id + ": " + frame.length + " against " + refLength);
        crc.update(frame, 0, frame.length);
      }
      crcs.append(String.format("0x%08XL, ", crc.getValue()));
      pinnedMatch &= crc.getValue() == THROUGHPUT_PINNED[level - ZstdTuning.THROUGHPUT_LEVEL_MIN];
    }
    assertTrue(pinnedMatch, "frames changed: " + crcs);
  }

  @Test
  public void testThroughputSettings() {
    for (int level = -7; level <= 22; level++) {
      boolean has =
        level >= ZstdTuning.THROUGHPUT_LEVEL_MIN && level <= ZstdTuning.THROUGHPUT_LEVEL_MAX;
      assertEquals(!has, ZstdTuning.throughput(level) == ZstdTuning.REFERENCE, "level " + level);
    }
    assertThrows(IllegalArgumentException.class,
      () -> ZstdTuning.REFERENCE.withParametersLevel(23));
    assertEquals(ZstdTuning.of(6, -1, 0).withParametersLevel(2), ZstdTuning.throughput(3));
    assertEquals(ZstdTuning.of(4, -1, 0).withParametersLevel(3), ZstdTuning.throughput(7));
  }

  @Test
  public void testCodecDefault() {
    Configuration conf = new Configuration();
    for (int level = -7; level <= 22; level++) {
      conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, level);
      ZstdTuning expected = ZstdTuning.throughput(level == 0 ? 3 : level);
      assertEquals(expected, ZstdCodec.getTuning(conf), "level " + level);
      ZstdCodec codec = new ZstdCodec();
      codec.setConf(conf);
      ZstdCodec.HadoopZstdCompressor c = (ZstdCodec.HadoopZstdCompressor) codec.createCompressor();
      assertEquals(expected, ((ZstdLevelCompressor) c.compressor).getTuning(), "level " + level);
    }
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 1);
    assertSame(ZstdTuning.REFERENCE, ZstdCodec.getTuning(conf));
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 0);
    assertEquals(ZstdTuning.throughput(3), ZstdCodec.getTuning(conf));
    for (String v : new String[] { "throughput", " THROUGHPUT " }) {
      conf.set(ZstdCodec.ZSTD_TUNING_KEY, v);
      assertEquals(ZstdTuning.throughput(3), ZstdCodec.getTuning(conf), v);
    }
    // the reference tuning applies the other tuning keys; throughput ignores them
    conf.setInt(ZstdCodec.ZSTD_MIN_MATCH_KEY, 4);
    assertEquals(ZstdTuning.throughput(3), ZstdCodec.getTuning(conf));
    conf.set(ZstdCodec.ZSTD_TUNING_KEY, "reference");
    assertEquals(ZstdTuning.of(4, -1, 0), ZstdCodec.getTuning(conf));
    conf.unset(ZstdCodec.ZSTD_MIN_MATCH_KEY);
    assertSame(ZstdTuning.REFERENCE, ZstdCodec.getTuning(conf));
    conf.set(ZstdCodec.ZSTD_TUNING_KEY, "fast");
    assertThrows(IllegalArgumentException.class, () -> ZstdCodec.getTuning(conf));
  }

  @Test
  public void testReferenceSameAsZstdJni() {
    boolean sameVersion = ZstdVersion.VERSION.startsWith("1.5.7");
    Configuration conf = new Configuration();
    conf.set(ZstdCodec.ZSTD_TUNING_KEY, ZstdCodec.ZSTD_TUNING_REFERENCE);
    for (int level = 1; level <= 7; level++) {
      conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, level);
      ZstdTuning t = ZstdCodec.getTuning(conf);
      assertSame(ZstdTuning.REFERENCE, t, "level " + level);
      ZstdLevelCompressor c = new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, t);
      for (InputClass ic : InputClass.values()) {
        String id = "level " + level + " " + ic;
        byte[] in = ZstdLevelTestInputs.get(ic).getData();
        byte[] frame = compress(c, in);
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
          ctx.setLevel(level);
          ctx.setChecksum(true);
          byte[] ref = ctx.compress(in);
          if (sameVersion) {
            assertArrayEquals(ref, frame, id);
          } else {
            assertTrue(frame.length <= ref.length * 102L / 100 + 16, id);
          }
        }
      }
    }
  }
}
