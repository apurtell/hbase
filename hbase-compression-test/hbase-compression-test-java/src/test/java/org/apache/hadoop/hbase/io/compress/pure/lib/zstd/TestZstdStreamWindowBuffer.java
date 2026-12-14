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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.luben.zstd.ZstdOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The window buffer of the streaming Zstandard decoder: the window data it copies, counted per byte
 * of output, and the size it grows to, for windows up to the largest a frame may declare.
 */
@Tag(SmallTests.TAG)
public class TestZstdStreamWindowBuffer {

  private static final Logger LOG = LoggerFactory.getLogger(TestZstdStreamWindowBuffer.class);

  private static final int BLOCK = 128 * 1024;

  /** One frame with the given window descriptor, no content size, and RLE blocks. */
  private static byte[] rleFrame(int windowDescriptor, int blockSize, int blocks) {
    byte[] f = new byte[6 + 4 * blocks];
    f[0] = 0x28;
    f[1] = (byte) 0xB5;
    f[2] = 0x2F;
    f[3] = (byte) 0xFD;
    f[4] = 0;
    f[5] = (byte) windowDescriptor;
    for (int i = 0; i < blocks; i++) {
      int h = (i == blocks - 1 ? 1 : 0) | 1 << 1 | blockSize << 3;
      int p = 6 + 4 * i;
      f[p] = (byte) h;
      f[p + 1] = (byte) (h >>> 8);
      f[p + 2] = (byte) (h >>> 16);
      f[p + 3] = (byte) i;
    }
    return f;
  }

  private static long windowSize(int windowDescriptor) {
    long base = 1L << (10 + (windowDescriptor >>> 3));
    return base + (base / 8) * (windowDescriptor & 7);
  }

  /** Decodes the input, checking each byte of the RLE output, and returns the bytes decoded. */
  private static long decodeRle(ZstdStreamDecoder decoder, byte[] frame, int blockSize)
    throws IOException {
    decoder.reset();
    ByteArrayInputStream in = new ByteArrayInputStream(frame);
    byte[] buf = new byte[1 << 20];
    long total = 0;
    int n;
    while ((n = decoder.read(in, buf, 0, buf.length)) >= 0) {
      for (int i = 0; i < n; i += 4093) {
        assertEquals((byte) ((total + i) / blockSize), buf[i], "byte " + (total + i));
      }
      total += n;
    }
    return total;
  }

  @Test
  @Timeout(value = 300, unit = TimeUnit.SECONDS)
  public void testWindowDataMovedPerOutputByte() throws IOException {
    // Windows from 1 KiB to the largest, 2^27, among them sizes just below a power of two. Each
    // frame decodes to more than its window, so that the window fills and then moves along
    int[] descriptors = { 0x00, 0x07, 0x50, 0x57, 0x60, 0x67, 0x70, 0x77, 0x80, 0x87, 0x88 };
    List<String> failures = new ArrayList<>();
    for (int wd : descriptors) {
      long window = windowSize(wd);
      int blockSize = (int) Math.min(window, BLOCK);
      // the window, then a further 64 blocks, or a further window if that is less
      int blocks = (int) ((window + Math.min(window, 64L * blockSize)) / blockSize) + 1;
      ZstdStreamDecoder decoder = new ZstdStreamDecoder(1 << 20);
      long start = System.nanoTime();
      long output = decodeRle(decoder, rleFrame(wd, blockSize, blocks), blockSize);
      long ms = (System.nanoTime() - start) / 1_000_000;
      assertEquals((long) blocks * blockSize, output);
      long moved = decoder.windowBytesMoved();
      int capacity = decoder.windowBufferCapacity();
      LOG.info("window {}: output {}, moved {}, buffer {}, {} ms", window, output, moved, capacity,
        ms);
      // Copying the window contents, within the buffer or into a larger one, copies at most the
      // output, one block and one window
      if (moved > output + window + blockSize) {
        failures.add("window " + window + ": moved " + moved + " for " + output + " bytes");
      }
      // The buffer holds at most twice the window and the largest block
      if (capacity > 2 * (window + blockSize)) {
        failures.add("window " + window + ": buffer " + capacity);
      }
    }
    assertTrue(failures.isEmpty(), failures.toString());
  }

  @Test
  public void testLargeWindowSmallFrame() throws IOException {
    // A frame that declares the largest window and decodes to little sizes its buffer by what it
    // decodes, not by its window
    ZstdStreamDecoder decoder = new ZstdStreamDecoder(1 << 20);
    assertEquals(3L * 1000, decodeRle(decoder, rleFrame(0x88, 1000, 3), 1000));
    assertTrue(decoder.windowBufferCapacity() <= 4 * BLOCK,
      "buffer " + decoder.windowBufferCapacity());
    assertEquals(4L * BLOCK, decodeRle(decoder, rleFrame(0x88, BLOCK, 4), BLOCK));
    assertTrue(decoder.windowBufferCapacity() <= 16 * BLOCK,
      "buffer " + decoder.windowBufferCapacity());
  }

  @Test
  public void testCompressedLargeWindow() throws IOException {
    // Compressed data from the reference streaming encoder at level 19, which declares an 8 MiB
    // window and no content size, with matches reaching back across most of the window: the data
    // moved stays within the same bound
    byte[] data = new byte[20 << 20];
    Random r = new Random(7);
    for (int i = 0; i < data.length; i += 64) {
      int run = Math.min(64, data.length - i);
      if (i < 1 << 20 || r.nextInt(4) == 0) {
        for (int j = 0; j < run; j++) {
          data[i + j] = (byte) r.nextInt();
        }
      } else {
        int back = Math.min(i, 7 << 20);
        System.arraycopy(data, i - back + r.nextInt(1 << 20), data, i, run);
      }
    }
    ByteArrayOutputStream bout = new ByteArrayOutputStream();
    try (ZstdOutputStream z = new ZstdOutputStream(bout, 19)) {
      z.write(data);
    }
    byte[] frame = bout.toByteArray();
    // Not a single segment frame, so the window descriptor follows the frame header descriptor
    assertEquals(0, frame[4] & 0x20);
    long window = windowSize(frame[5] & 0xFF);
    assertEquals(8 << 20, window);
    ZstdStreamDecoder decoder = new ZstdStreamDecoder(1 << 20);
    decoder.reset();
    ByteArrayInputStream in = new ByteArrayInputStream(frame);
    byte[] out = new byte[data.length];
    int total = 0;
    int n;
    while (total < out.length && (n = decoder.read(in, out, total, out.length - total)) >= 0) {
      total += n;
    }
    assertEquals(-1, decoder.read(in, new byte[1], 0, 1));
    assertArrayEquals(data, out);
    long moved = decoder.windowBytesMoved();
    int capacity = decoder.windowBufferCapacity();
    LOG.info("compressed, window {}: output {}, moved {}, buffer {}", window, data.length, moved,
      capacity);
    assertTrue(moved <= data.length + window + BLOCK, "moved " + moved);
    assertTrue(capacity <= 2 * (window + BLOCK), "buffer " + capacity);
  }
}
