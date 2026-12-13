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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The decompressed length of Zstandard chunks: exact from the frame content size, which HBase's
 * Zstandard compressor always records, and from the blocks of a frame that records none.
 */
@Tag(SmallTests.TAG)
public class TestDecompressedLength {

  private static final int ZSTD_MAX_BLOCK_SIZE = 128 * 1024;

  @Test
  public void testZstdContentSize() throws IOException {
    for (int size : new int[] { 1, 1000, 64 * 1024, 300 * 1024 + 7, 2 * 1024 * 1024 }) {
      byte[] frame = compress(text(size));
      // The frame's compressed blocks would count as the largest block size each if the content
      // size were not used
      assertEquals(size, DecompressedLength.zstd(ByteBuffer.wrap(frame)), "input of " + size);
      // Also within a larger buffer, and as a direct buffer
      ByteBuffer within = ByteBuffer.allocate(frame.length + 20);
      within.position(7);
      within.put(frame);
      within.position(7).limit(7 + frame.length);
      assertEquals(size, DecompressedLength.zstd(within));
      assertEquals(7, within.position());
      ByteBuffer direct = ByteBuffer.allocateDirect(frame.length);
      direct.put(frame).flip();
      assertEquals(size, DecompressedLength.zstd(direct));
    }
  }

  @Test
  public void testZstdWithoutContentSize() throws IOException {
    // Raw and RLE blocks give their sizes
    byte[] raw =
      frameWithoutContentSize(rawBlock(1000, false), rleBlock(5000, false), rawBlock(17, true));
    assertEquals(6017, DecompressedLength.zstd(ByteBuffer.wrap(raw)));
    // A compressed block counts as the largest size a block may have
    byte[] compressed = frameWithoutContentSize(rawBlock(10, false), compressedBlock(40, true));
    assertEquals(10 + ZSTD_MAX_BLOCK_SIZE, DecompressedLength.zstd(ByteBuffer.wrap(compressed)));
  }

  @Test
  public void testZstdSeveralFrames() throws IOException {
    byte[] first = compress(text(70 * 1024));
    byte[] second = frameWithoutContentSize(rawBlock(300, true));
    byte[] third = compress(text(5000));
    ByteArrayOutputStream all = new ByteArrayOutputStream();
    all.write(first);
    all.write(second);
    all.write(third);
    assertEquals(70 * 1024 + 300 + 5000,
      DecompressedLength.zstd(ByteBuffer.wrap(all.toByteArray())));
  }

  @Test
  public void testZstdMalformed() {
    byte[] frame = compress(text(200 * 1024));
    // Truncated
    assertThrows(IOException.class,
      () -> DecompressedLength.zstd(ByteBuffer.wrap(Arrays.copyOf(frame, frame.length - 1))));
    // Not a frame
    byte[] notFrame = frame.clone();
    notFrame[0] ^= 0x01;
    assertThrows(IOException.class, () -> DecompressedLength.zstd(ByteBuffer.wrap(notFrame)));
    // A content size more than the frame's blocks can hold: one raw block of 10 bytes
    ByteArrayOutputStream bad = new ByteArrayOutputStream();
    writeIntLE(bad, 0xFD2FB528);
    // Four content size bytes, single segment
    bad.write(0xA0);
    writeIntLE(bad, 1000);
    byte[] block = rawBlock(10, true);
    bad.write(block, 0, block.length);
    assertThrows(IOException.class,
      () -> DecompressedLength.zstd(ByteBuffer.wrap(bad.toByteArray())));
  }

  private static byte[] compress(byte[] data) {
    ZstdCompressor compressor = new ZstdCompressor();
    byte[] out = new byte[compressor.maxCompressedLength(data.length)];
    int n = compressor.compress(data, 0, data.length, out, 0, out.length);
    return Arrays.copyOf(out, n);
  }

  /** A frame with no content size and no checksum, holding the given blocks. */
  private static byte[] frameWithoutContentSize(byte[]... blocks) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeIntLE(out, 0xFD2FB528);
    // No content size, not single segment, so a window descriptor follows
    out.write(0x00);
    // A window of 1 MB
    out.write(0x50);
    for (byte[] block : blocks) {
      out.write(block, 0, block.length);
    }
    return out.toByteArray();
  }

  private static byte[] rawBlock(int size, boolean last) {
    byte[] block = new byte[3 + size];
    blockHeader(block, size, 0, last);
    return block;
  }

  private static byte[] rleBlock(int size, boolean last) {
    byte[] block = new byte[4];
    blockHeader(block, size, 1, last);
    block[3] = 'x';
    return block;
  }

  /** A compressed block header and its contents, which are not examined. */
  private static byte[] compressedBlock(int compressedSize, boolean last) {
    byte[] block = new byte[3 + compressedSize];
    blockHeader(block, compressedSize, 2, last);
    return block;
  }

  private static void blockHeader(byte[] block, int size, int type, boolean last) {
    int header = (size << 3) | (type << 1) | (last ? 1 : 0);
    block[0] = (byte) header;
    block[1] = (byte) (header >>> 8);
    block[2] = (byte) (header >>> 16);
  }

  private static void writeIntLE(ByteArrayOutputStream out, int value) {
    out.write(value);
    out.write(value >>> 8);
    out.write(value >>> 16);
    out.write(value >>> 24);
  }

  private static byte[] text(int size) {
    Random rand = new Random(size);
    StringBuilder sb = new StringBuilder(size + 64);
    while (sb.length() < size) {
      sb.append("row-").append(rand.nextInt(10000)).append("/cf:q").append(rand.nextInt(16))
        .append(" value-").append(rand.nextInt(100)).append('\n');
    }
    return Arrays.copyOf(sb.toString().getBytes(StandardCharsets.US_ASCII), size);
  }
}
