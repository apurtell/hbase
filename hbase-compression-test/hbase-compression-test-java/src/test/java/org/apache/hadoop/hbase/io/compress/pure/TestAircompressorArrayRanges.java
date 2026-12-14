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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdChunkedFrameCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdInputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdOutputStream;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The byte array entry points of the LZ4, Snappy, LZO and Zstandard compressors and decompressors,
 * and of the Zstandard streams, reject an offset and length that do not describe a range within the
 * array, including those whose sum is past {@link Integer#MAX_VALUE}, and accept every range that
 * does, up to the end of the array.
 */
@Tag(SmallTests.TAG)
public class TestAircompressorArrayRanges {

  private static final int SIZE = 4000;

  /** Offsets and lengths outside a 63 byte array; the sums of the first three overflow an int. */
  private static final int[][] OUTSIDE =
    { { 1, Integer.MAX_VALUE }, { 100, Integer.MAX_VALUE - 50 },
      { Integer.MAX_VALUE, Integer.MAX_VALUE }, { Integer.MAX_VALUE, 1 }, { 64, 0 }, { 0, 64 },
      { 63, 1 }, { -1, 1 }, { 0, -1 }, { Integer.MIN_VALUE, 63 } };

  /** The ranges outside a 63 byte array that every entry point must reject. */
  public static int[][] outsideRanges() {
    int[][] copy = new int[OUTSIDE.length][];
    for (int i = 0; i < OUTSIDE.length; i++) {
      copy[i] = OUTSIDE[i].clone();
    }
    return copy;
  }

  private static byte[] data() {
    byte[] data = new byte[SIZE];
    for (int i = 0; i < data.length; i++) {
      data[i] = (byte) (i % 37);
    }
    return data;
  }

  private static void check(Compressor compressor, Decompressor decompressor) {
    byte[] data = data();
    byte[] buffer = new byte[compressor.maxCompressedLength(SIZE)];
    byte[] block =
      Arrays.copyOf(buffer, compressor.compress(data, 0, SIZE, buffer, 0, buffer.length));
    String name = decompressor.getClass().getSimpleName();
    byte[] small = new byte[63];
    byte[] out = new byte[SIZE + 200];
    for (int[] range : OUTSIDE) {
      String what = name + " offset " + range[0] + " length " + range[1];
      // The input range, then the output range
      assertThrows(IllegalArgumentException.class,
        () -> decompressor.decompress(small, range[0], range[1], out, 0, out.length), what);
      assertThrows(IllegalArgumentException.class,
        () -> decompressor.decompress(block, 0, block.length, small, range[0], range[1]), what);
      assertThrows(IllegalArgumentException.class,
        () -> compressor.compress(small, range[0], range[1], out, 0, out.length), what);
      assertThrows(IllegalArgumentException.class,
        () -> compressor.compress(data, 0, SIZE, small, range[0], range[1]), what);
    }
    // Ranges that end exactly at the end of their arrays
    byte[] in = new byte[7 + block.length];
    System.arraycopy(block, 0, in, 7, block.length);
    byte[] exact = new byte[11 + SIZE];
    assertEquals(SIZE, decompressor.decompress(in, 7, block.length, exact, 11, SIZE), name);
    assertArrayEquals(data, Arrays.copyOfRange(exact, 11, 11 + SIZE), name);
    byte[] source = new byte[5 + SIZE];
    System.arraycopy(data, 0, source, 5, SIZE);
    byte[] compressed = new byte[3 + compressor.maxCompressedLength(SIZE)];
    int m = compressor.compress(source, 5, SIZE, compressed, 3, compressed.length - 3);
    assertEquals(SIZE, decompressor.decompress(compressed, 3, m, new byte[SIZE], 0, SIZE),
      name + " round trip");
  }

  @Test
  public void testLz4() {
    check(new Lz4Compressor(), new Lz4Decompressor());
  }

  @Test
  public void testSnappy() {
    check(new SnappyCompressor(), new SnappyDecompressor());
  }

  @Test
  public void testLzo() {
    check(new LzoCompressor(), new LzoDecompressor());
  }

  @Test
  public void testZstd() {
    check(new ZstdCompressor(), new ZstdDecompressor());
  }

  @Test
  public void testZstdLevels() {
    for (int level : new int[] { -5, 1, 3, 9, 19 }) {
      check(new ZstdLevelCompressor(level), new ZstdDecompressor());
    }
  }

  @Test
  public void testZstdChunks() {
    checkChunks(new ZstdCompressor());
    for (int level : new int[] { -5, 1, 3, 9, 19 }) {
      checkChunks(new ZstdLevelCompressor(level));
    }
  }

  private static void checkChunks(ZstdChunkedFrameCompressor compressor) {
    byte[] data = data();
    byte[] small = new byte[63];
    byte[] out = new byte[2 * SIZE];
    String name = compressor.getClass().getSimpleName();
    for (int[] range : OUTSIDE) {
      String what = name + " offset " + range[0] + " length " + range[1];
      assertThrows(IllegalArgumentException.class,
        () -> compressor.beginFrame(small, range[0], range[1], SIZE), what);
      int header = compressor.beginFrame(out, 0, out.length, SIZE);
      assertThrows(IllegalArgumentException.class, () -> compressor.compressChunk(small, range[0],
        range[1], out, header, out.length - header, true), what);
      assertThrows(IllegalArgumentException.class,
        () -> compressor.compressChunk(data, 0, SIZE, small, range[0], range[1], true), what);
    }
    // A frame of two chunks, each range ending exactly at the end of its array
    byte[] source = new byte[5 + SIZE];
    System.arraycopy(data, 0, source, 5, SIZE);
    byte[] frame = new byte[3 + 2 * SIZE];
    int n = 3 + compressor.beginFrame(frame, 3, frame.length - 3, SIZE / 2);
    n += compressor.compressChunk(source, 5, SIZE / 2, frame, n, frame.length - n, false);
    n += compressor.compressChunk(source, 5 + SIZE / 2, SIZE / 2, frame, n, frame.length - n, true);
    byte[] result = new byte[SIZE];
    assertEquals(SIZE, new ZstdDecompressor().decompress(frame, 3, n - 3, result, 0, SIZE), name);
    assertArrayEquals(data, result, name);
  }

  @Test
  public void testZstdDecompressedSize() {
    byte[] data = data();
    ZstdCompressor compressor = new ZstdCompressor();
    byte[] buffer = new byte[compressor.maxCompressedLength(SIZE)];
    int n = compressor.compress(data, 0, SIZE, buffer, 0, buffer.length);
    byte[] small = new byte[63];
    for (int[] range : OUTSIDE) {
      assertThrows(IllegalArgumentException.class,
        () -> ZstdDecompressor.getDecompressedSize(small, range[0], range[1]),
        "offset " + range[0] + " length " + range[1]);
    }
    byte[] in = new byte[7 + n];
    System.arraycopy(buffer, 0, in, 7, n);
    assertEquals(SIZE, ZstdDecompressor.getDecompressedSize(in, 7, n));
  }

  @Test
  public void testZstdStreams() throws IOException {
    byte[] data = data();
    byte[] small = new byte[63];
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    try (ZstdOutputStream out = new ZstdOutputStream(sink)) {
      for (int[] range : OUTSIDE) {
        assertThrows(IndexOutOfBoundsException.class, () -> out.write(small, range[0], range[1]),
          "write offset " + range[0] + " length " + range[1]);
      }
      // A range that ends exactly at the end of the array
      byte[] source = new byte[5 + SIZE];
      System.arraycopy(data, 0, source, 5, SIZE);
      out.write(source, 5, SIZE);
    }
    try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(sink.toByteArray()))) {
      for (int[] range : OUTSIDE) {
        assertThrows(IndexOutOfBoundsException.class, () -> in.read(small, range[0], range[1]),
          "read offset " + range[0] + " length " + range[1]);
      }
      byte[] exact = new byte[11 + SIZE];
      int n = 0;
      while (n < SIZE) {
        int r = in.read(exact, 11 + n, SIZE - n);
        if (r < 0) {
          break;
        }
        n += r;
      }
      assertEquals(SIZE, n);
      assertArrayEquals(data, Arrays.copyOfRange(exact, 11, 11 + SIZE));
    }
  }
}
