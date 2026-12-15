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
 * target length above 0 does with the fast strategy and as the negative levels do. The codec reads
 * the settings from its configuration.
 */
@Tag(SmallTests.TAG)
public class TestZstdTuning {

  private static final int[] LEVELS = { -1, 1, 2, 3, 5 };
  private static final int[][] SETTINGS = { { 0, 1, 0 }, { 4, 1, 0 }, { 5, 1, 0 }, { 7, 1, 0 },
    { 7, -1, 0 }, { 4, -1, 0 }, { 0, -1, 15 }, { 0, -1, 100 }, { 7, 1, 30 } };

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
        ZstdTuning t = ZstdTuning.of(s[0], s[1], s[2]);
        ZstdLevelCompressor c = new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, t);
        for (Map.Entry<String, byte[]> e : inputs().entrySet()) {
          String id = "level " + level + " " + t + " " + e.getKey();
          byte[] in = e.getValue();
          byte[] frame = compress(c, in);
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
        if (s[2] != 0) {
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

  @Test
  public void testSettings() {
    assertSame(ZstdTuning.DEFAULT, ZstdTuning.of(0, -1, 0));
    assertEquals(ZstdTuning.of(7, 1, 0), ZstdTuning.of(7, 1, 0));
    for (int[] bad : new int[][] { { 2, -1, 0 }, { 8, -1, 0 }, { -1, -1, 0 }, { 0, -2, 0 },
      { 0, 131073, 0 }, { 0, -1, -1 }, { 0, -1, 101 } }) {
      assertThrows(IllegalArgumentException.class, () -> ZstdTuning.of(bad[0], bad[1], bad[2]),
        Arrays.toString(bad));
    }
  }

  @Test
  public void testCodecConfiguration() {
    Configuration conf = new Configuration();
    assertSame(ZstdTuning.DEFAULT, ZstdCodec.getTuning(conf));
    conf.setInt(ZstdCodec.ZSTD_MIN_MATCH_KEY, 7);
    conf.setInt(ZstdCodec.ZSTD_TARGET_LENGTH_KEY, 1);
    conf.setInt(ZstdCodec.ZSTD_LITERALS_MIN_GAIN_KEY, 20);
    assertEquals(ZstdTuning.of(7, 1, 20), ZstdCodec.getTuning(conf));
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
}
