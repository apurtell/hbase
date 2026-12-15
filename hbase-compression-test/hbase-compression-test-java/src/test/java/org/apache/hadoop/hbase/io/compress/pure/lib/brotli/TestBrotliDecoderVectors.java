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
package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliTestData.Vector;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Decodes the test vectors of the Brotli project with the Java decoder, through each of its entry
 * points, and checks the output bound: a stream decodes into exactly its decompressed length, and
 * into more, and fails with an IOException into one byte less, without writing outside the output
 * range.
 */
@Tag(SmallTests.TAG)
public class TestBrotliDecoderVectors {

  private static final byte SENTINEL = (byte) 0xA5;
  private static final int MARGIN = 64;

  @Test
  public void testUpstreamVectorsDecode() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    assertTrue(BrotliTestData.upstreamVectors().size() >= 30);
    for (Vector v : BrotliTestData.upstreamVectors()) {
      byte[] out = new byte[v.plainLength];
      int n = decoder.decompress(v.compressed, 0, v.compressed.length, out, 0, out.length);
      assertEquals(v.plainLength, n, v.name);
      assertEquals(v.plainSha256, BrotliTestData.sha256(out, 0, n), v.name);
      // A fresh decoder for each vector gives the same result
      byte[] fresh = new byte[v.plainLength];
      new BrotliDecoder().decompress(v.compressed, 0, v.compressed.length, fresh, 0, fresh.length);
      assertArrayEquals(out, fresh, v.name);
    }
  }

  @Test
  public void testOutputBound() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    for (Vector v : BrotliTestData.upstreamVectors()) {
      for (int maxOut : new int[] { v.plainLength - 1, v.plainLength, v.plainLength + 1,
        v.plainLength + 4096 }) {
        if (maxOut < 0) {
          continue;
        }
        byte[] out = new byte[maxOut + 2 * MARGIN];
        Arrays.fill(out, SENTINEL);
        if (maxOut < v.plainLength) {
          IOException e = assertThrows(IOException.class,
            () -> decoder.decompress(v.compressed, 0, v.compressed.length, out, MARGIN, maxOut),
            v.name + " into " + maxOut);
          assertTrue(e.getMessage().contains("output"), e.getMessage());
        } else {
          int n = decoder.decompress(v.compressed, 0, v.compressed.length, out, MARGIN, maxOut);
          assertEquals(v.plainLength, n, v.name);
          assertEquals(v.plainSha256, BrotliTestData.sha256(out, MARGIN, n), v.name);
        }
        assertSentinels(out, MARGIN, maxOut, v.name);
      }
    }
  }

  @Test
  public void testInputInTheMiddleOfAnArray() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    for (Vector v : BrotliTestData.upstreamVectors()) {
      byte[] in = new byte[v.compressed.length + 2 * MARGIN];
      Arrays.fill(in, (byte) 0xFF);
      System.arraycopy(v.compressed, 0, in, MARGIN, v.compressed.length);
      byte[] out = new byte[v.plainLength];
      assertEquals(v.plainLength,
        decoder.decompress(in, MARGIN, v.compressed.length, out, 0, out.length));
      assertEquals(v.plainSha256, BrotliTestData.sha256(out, 0, out.length), v.name);
      // The bytes after the stream are not part of it
      if (v.compressed.length > 0) {
        assertThrows(IOException.class,
          () -> decoder.decompress(in, MARGIN, v.compressed.length + 1, out, 0, out.length),
          v.name);
      }
    }
  }

  @Test
  public void testByteBuffers() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    for (Vector v : BrotliTestData.upstreamVectors()) {
      for (boolean directIn : new boolean[] { false, true }) {
        for (boolean directOut : new boolean[] { false, true }) {
          ByteBuffer in = directIn
            ? ByteBuffer.allocateDirect(v.compressed.length + 3)
            : ByteBuffer.allocate(v.compressed.length + 3);
          in.position(3);
          in.put(v.compressed);
          in.position(3);
          ByteBuffer out = directOut
            ? ByteBuffer.allocateDirect(v.plainLength + 5)
            : ByteBuffer.allocate(v.plainLength + 5);
          out.position(2);
          out.limit(2 + v.plainLength);
          assertEquals(v.plainLength, decoder.decompress(in, out));
          assertEquals(in.limit(), in.position());
          assertEquals(2 + v.plainLength, out.position());
          byte[] got = new byte[v.plainLength];
          out.position(2);
          out.get(got);
          assertEquals(v.plainSha256, BrotliTestData.sha256(got, 0, got.length), v.name);
          if (v.plainLength > 0) {
            // One byte less: fails, and neither buffer moves
            in.position(3);
            out.clear();
            out.limit(v.plainLength - 1);
            assertThrows(IOException.class, () -> decoder.decompress(in, out), v.name);
            assertEquals(3, in.position());
            assertEquals(0, out.position());
          }
        }
      }
    }
  }

  @Test
  public void testBuffersWithoutArraysThroughBoundedScratch() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    // 256 KiB into a direct buffer: decoded in chunks of the output scratch, which stays small
    Vector zeros = BrotliTestData.upstream("zeros.compressed");
    ByteBuffer out = ByteBuffer.allocateDirect(zeros.plainLength + 100);
    assertEquals(zeros.plainLength, decoder.decompress(direct(zeros.compressed), out));
    assertEquals(zeros.plainLength, out.position());
    byte[] got = new byte[zeros.plainLength];
    out.flip();
    out.get(got);
    assertEquals(zeros.plainSha256, BrotliTestData.sha256(got, 0, got.length));
    assertTrue(decoder.outputScratch.length <= 1 << 16, "scratch: " + decoder.outputScratch.length);
    // Refusals give the reason decoding into an array gives, and move neither buffer
    for (byte[] c : new byte[][] { zeros.compressed,
      Arrays.copyOf(zeros.compressed, zeros.compressed.length - 1) }) {
      for (int maxOut : new int[] { 0, 1000, (1 << 16) - 1, 1 << 16, zeros.plainLength - 1 }) {
        if (c == zeros.compressed && maxOut >= zeros.plainLength) {
          continue;
        }
        IOException fromArray = assertThrows(IOException.class,
          () -> new BrotliDecoder().decompress(c, 0, c.length, new byte[maxOut], 0, maxOut));
        ByteBuffer in = direct(c);
        ByteBuffer small = ByteBuffer.allocateDirect(maxOut);
        IOException fromBuffer =
          assertThrows(IOException.class, () -> decoder.decompress(in, small));
        assertEquals(fromArray.getMessage(), fromBuffer.getMessage());
        assertEquals(0, in.position());
        assertEquals(0, small.position());
      }
    }
    // A small stream into a large direct buffer allocates far less than the buffer's size
    java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
    if (
      bean instanceof com.sun.management.ThreadMXBean
        && ((com.sun.management.ThreadMXBean) bean).isThreadAllocatedMemorySupported()
    ) {
      com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) bean;
      mx.setThreadAllocatedMemoryEnabled(true);
      Vector v = BrotliTestData.upstream("quickfox.compressed");
      ByteBuffer large = ByteBuffer.allocateDirect(32 << 20);
      long tid = Thread.currentThread().getId();
      long before = mx.getThreadAllocatedBytes(tid);
      assertEquals(v.plainLength, decoder.decompress(direct(v.compressed), large));
      long allocated = mx.getThreadAllocatedBytes(tid) - before;
      assertTrue(allocated < 1 << 20, "bytes allocated: " + allocated);
    }
    // An input larger than 1 MiB is copied into a scratch array that is released after the call
    byte[] plain = BrotliTestData.generate(BrotliTestData.Kind.RANDOM, 3 << 19, 5);
    byte[] c = new BrotliBitWriter().windowBits(21).uncompressedMetaBlock(plain)
      .lastEmptyMetaBlock().toByteArray();
    ByteBuffer heap = ByteBuffer.allocate(plain.length);
    assertEquals(plain.length, decoder.decompress(direct(c), heap));
    assertArrayEquals(plain, heap.array());
    assertTrue(decoder.inputScratch.length <= 1 << 20, "scratch: " + decoder.inputScratch.length);
  }

  private static ByteBuffer direct(byte[] b) {
    ByteBuffer bb = ByteBuffer.allocateDirect(b.length);
    bb.put(b);
    bb.flip();
    return bb;
  }

  @Test
  public void testDecompressorInterface() {
    BrotliDecompressor d = new BrotliDecompressor();
    Vector v = BrotliTestData.upstream("monkey.compressed");
    byte[] out = new byte[v.plainLength];
    assertEquals(v.plainLength,
      d.decompress(v.compressed, 0, v.compressed.length, out, 0, out.length));
    assertEquals(v.plainSha256, BrotliTestData.sha256(out, 0, out.length));
    assertThrows(MalformedInputException.class,
      () -> d.decompress(v.compressed, 0, v.compressed.length, out, 0, out.length - 1));
    assertThrows(MalformedInputException.class,
      () -> d.decompress(v.compressed, 0, v.compressed.length - 1, out, 0, out.length));
  }

  @Test
  public void testStepwiseReads() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    for (Vector v : BrotliTestData.upstreamVectors()) {
      for (int step : new int[] { 1, 7, 4096, 65536 }) {
        if (step < 4096 && v.plainLength > 300_000) {
          continue;
        }
        decoder.reset(v.compressed, 0, v.compressed.length);
        byte[] out = new byte[v.plainLength + step];
        int total = 0;
        int n;
        while ((n = decoder.read(out, total, step)) >= 0) {
          assertTrue(n <= step);
          total += n;
          if (n < step) {
            assertTrue(decoder.finished(), v.name);
            break;
          }
        }
        assertTrue(decoder.finished(), v.name);
        assertEquals(-1, decoder.read(out, 0, step));
        assertEquals(v.plainLength, total, v.name + " step " + step);
        assertEquals(v.plainSha256, BrotliTestData.sha256(out, 0, total), v.name);
      }
    }
  }

  @Test
  public void testStepwiseReadsOfMalformedInput() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    Vector v = BrotliTestData.upstream("zerosukkanooa.compressed");
    decoder.reset(v.compressed, 0, v.compressed.length - 1);
    byte[] out = new byte[4096];
    assertThrows(IOException.class, () -> {
      int n;
      do {
        n = decoder.read(out, 0, out.length);
      } while (n >= 0);
    });
    assertTrue(decoder.finished());
    // The decoder is usable for the next stream
    decoder.reset(v.compressed, 0, v.compressed.length);
    int total = 0;
    byte[] all = new byte[v.plainLength];
    int n;
    while ((n = decoder.read(all, total, Math.min(4096, all.length - total))) > 0) {
      total += n;
    }
    assertEquals(v.plainLength, total);
    assertFalse(total < 0);
    assertEquals(v.plainSha256, BrotliTestData.sha256(all, 0, total));
  }

  @Test
  public void testContextMapAfterALargerOne() throws IOException {
    // The two context maps of a meta-block share one table. The literal context map's prefix code
    // has codes of up to 15 bits and fills 404 entries of it; the distance context map that
    // follows has the smallest table, whose offset slot, entry 402, the first one wrote
    byte[] c = BrotliTestData.largeContextMapStream();
    byte[] out = new byte[16];
    BrotliDecoder decoder = new BrotliDecoder();
    for (int i = 0; i < 2; i++) {
      int n = decoder.decompress(c, 0, c.length, out, 0, out.length);
      assertArrayEquals(BrotliTestData.LARGE_CONTEXT_MAP_OUTPUT, Arrays.copyOf(out, n));
    }
    if (BrotliTestData.brotli4jUnavailable() == null) {
      assertArrayEquals(BrotliTestData.LARGE_CONTEXT_MAP_OUTPUT,
        BrotliTestData.brotli4jDecompress(c));
    }
  }

  private static void assertSentinels(byte[] out, int off, int len, String what) {
    for (int i = 0; i < off; i++) {
      assertEquals(SENTINEL, out[i], what + " wrote before its output at " + i);
    }
    for (int i = off + len; i < out.length; i++) {
      assertEquals(SENTINEL, out[i], what + " wrote after its output at " + i);
    }
  }
}
