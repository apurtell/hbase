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
import static org.junit.jupiter.api.Assertions.fail;

import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.ZstdLevelTestInputs.Input;
import org.apache.hadoop.hbase.io.compress.pure.ZstdLevelTestInputs.InputClass;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameOptions;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdTuning;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Compressing a record into every output length shorter than its compressed size, at an offset
 * inside a larger array, either fails with IllegalArgumentException or writes the same bytes as
 * with enough room, and never writes outside the given output range. The level compressor is
 * checked at every level from 1 to 22 and at the negative levels down to -7, and with tuning
 * settings at levels -1, 1 and 3.
 */
@Tag(MediumTests.TAG)
public class TestZstdCompressorOutputRange {

  private static final int SLACK = 24;
  private static final byte CANARY = (byte) 0xA5;

  private static void checkAllLengths(Compressor compressor, String name) {
    for (InputClass c : new InputClass[] { InputClass.WAL_VALUES, InputClass.RPC_CELL_BLOCK }) {
      Input input = ZstdLevelTestInputs.get(c);
      byte[] data = input.getData();
      int[] bounds = input.getBoundaries();
      for (int r = 0; r + 1 < bounds.length; r++) {
        int off = bounds[r];
        int len = bounds[r + 1] - off;
        byte[] full = new byte[compressor.maxCompressedLength(len)];
        int expectedLength = compressor.compress(data, off, len, full, 0, full.length);
        byte[] expected = Arrays.copyOf(full, expectedLength);
        for (int room = 0; room < expectedLength; room++) {
          String what = name + " " + c + " record " + r + " room " + room;
          byte[] out = new byte[SLACK + room + SLACK];
          Arrays.fill(out, CANARY);
          try {
            int n = compressor.compress(data, off, len, out, SLACK, room);
            assertEquals(expectedLength, n, what);
            assertArrayEquals(expected, Arrays.copyOfRange(out, SLACK, SLACK + n), what);
          } catch (IllegalArgumentException e) {
            // too small, refused
          }
          for (int i = 0; i < SLACK; i++) {
            if (out[i] != CANARY || out[SLACK + room + i] != CANARY) {
              fail(what + ": written outside the output range");
            }
          }
        }
      }
    }
  }

  @Test
  public void testDefaultCompressor() {
    checkAllLengths(new ZstdCompressor(), "default");
  }

  @Test
  public void testLevelCompressor() {
    for (int level = -7; level <= 22; level++) {
      if (level != 0) {
        checkAllLengths(new ZstdLevelCompressor(level), "level " + level);
      }
    }
  }

  @Test
  public void testTunedLevelCompressor() {
    ZstdTuning[] settings = { ZstdTuning.of(0, -1, 0, true), ZstdTuning.of(0, 1, 0, true),
      ZstdTuning.of(7, 1, 0), ZstdTuning.of(0, -1, 14), ZstdTuning.of(4, -1, 100, true) };
    for (int level : new int[] { -1, 1, 3 }) {
      for (ZstdTuning t : settings) {
        checkAllLengths(new ZstdLevelCompressor(level, ZstdFrameOptions.DEFAULT, t),
          "level " + level + " " + t);
      }
    }
  }
}
