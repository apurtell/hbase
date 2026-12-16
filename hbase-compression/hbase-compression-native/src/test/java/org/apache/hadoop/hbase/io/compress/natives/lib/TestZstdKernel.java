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
package org.apache.hadoop.hbase.io.compress.natives.lib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.ZstdJniKernel;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameOptions;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests of the Zstandard kernel through the loader. Argument validation happens in Java before any
 * native call, so those tests run with or without the library; the rest are skipped without it (or
 * fail, when the native profile requires it).
 */
@Tag(SmallTests.TAG)
public class TestZstdKernel {

  private static final int[] SIZES =
    { 0, 1, 15, 16, 17, 1000, 65535, 65536, 65547, 131073, 300000 };

  private static final byte[] MAGIC = { 0x28, (byte) 0xB5, 0x2F, (byte) 0xFD };

  private static List<BlockKernel> kernels() {
    NativeTestSupport.assumeNativeAvailable();
    List<BlockKernel> ks = new ArrayList<>();
    for (Lz4JniKernel.ArrayAccess a : Lz4JniKernel.ArrayAccess.values()) {
      ks.add(ZstdJniKernel.of(1, false, a));
      ks.add(ZstdJniKernel.of(3, true, a));
      ks.add(ZstdJniKernel.of(-7, false, a));
      ks.add(ZstdJniKernel.of(9, true, a));
    }
    // Through the library, with the default access
    ks.add(0, NativeCompressionLibrary.zstd(0, false));
    return ks;
  }

  private static byte[] data(int n, int kind, long seed) {
    byte[] b = new byte[n];
    Random r = new Random(seed);
    String words = "row-key family:qualifier timestamp value hbase region ";
    for (int i = 0; i < n; i++) {
      switch (kind) {
        case 0:
          b[i] = (byte) r.nextInt();
          break;
        case 1:
          b[i] = (byte) words.charAt((i * 7 + i / 64) % words.length());
          break;
        default:
          b[i] = (i / 256) % 2 == 0 ? (byte) r.nextInt() : (byte) words.charAt(i % 11);
          break;
      }
    }
    return b;
  }

  private static byte[] compress(BlockKernel k, byte[] in) {
    byte[] c = new byte[k.maxCompressedLength(in.length)];
    int n = k.compress(in, 0, in.length, c, 0, c.length);
    return Arrays.copyOf(c, n);
  }

  @Test
  public void testLevels() {
    assertEquals(3, ZstdJniKernel.effectiveLevel(0));
    assertEquals(1, ZstdJniKernel.effectiveLevel(1));
    assertEquals(22, ZstdJniKernel.effectiveLevel(22));
    assertEquals(22, ZstdJniKernel.effectiveLevel(23));
    assertEquals(22, ZstdJniKernel.effectiveLevel(Integer.MAX_VALUE));
    assertEquals(-5, ZstdJniKernel.effectiveLevel(-5));
    assertEquals(ZstdJniKernel.LEVEL_MIN, ZstdJniKernel.effectiveLevel(Integer.MIN_VALUE));
    assertEquals(ZstdJniKernel.LEVEL_MIN, ZstdJniKernel.effectiveLevel(ZstdJniKernel.LEVEL_MIN));
  }

  @Test
  public void testMaxCompressedLengthMatchesJava() {
    NativeTestSupport.assumeNativeAvailable();
    ZstdLevelCompressor java = new ZstdLevelCompressor(3);
    BlockKernel k = ZstdJniKernel.of(3, false);
    for (int n : new int[] { 0, 1, 100, 131071, 131072, 131073, 1 << 20,
      ZstdJniKernel.MAX_INPUT_SIZE }) {
      assertEquals(java.maxCompressedLength(n), k.maxCompressedLength(n), "n=" + n);
    }
  }

  @Test
  public void testArrayRoundTrips() {
    for (BlockKernel k : kernels()) {
      for (int n : SIZES) {
        for (int kind = 0; kind < 3; kind++) {
          byte[] in = data(n, kind, n * 31L + kind);
          int srcOff = 7;
          int dstOff = 13;
          byte[] src = new byte[srcOff + n + 5];
          System.arraycopy(in, 0, src, srcOff, n);
          int bound = k.maxCompressedLength(n);
          byte[] c = new byte[dstOff + bound + 3];
          Arrays.fill(c, (byte) 0x5a);
          int clen = k.compress(src, srcOff, n, c, dstOff, bound);
          assertTrue(clen > 0 && clen <= bound);
          for (int i = 0; i < dstOff; i++) {
            assertEquals(0x5a, c[i]);
          }
          // Zstandard may use the destination capacity past the frame as scratch, but no more
          for (int i = dstOff + bound; i < c.length; i++) {
            assertEquals(0x5a, c[i]);
          }
          assertArrayEquals(MAGIC, Arrays.copyOfRange(c, dstOff, dstOff + 4));
          byte[] frame = Arrays.copyOfRange(c, dstOff, dstOff + clen);
          assertEquals(n, ZstdDecompressor.getDecompressedSize(frame, 0, clen), k + " n=" + n);
          byte[] out = new byte[3 + n + 9];
          int dlen = k.decompress(c, dstOff, clen, out, 3, n);
          assertEquals(n, dlen, k + " n=" + n);
          assertArrayEquals(in, Arrays.copyOfRange(out, 3, 3 + n));
        }
      }
    }
  }

  @Test
  public void testChecksumFlag() {
    NativeTestSupport.assumeNativeAvailable();
    byte[] in = data(5000, 2, 9);
    // The frame header descriptor's checksum bit, and four more bytes for the checksum
    byte[] with = compress(ZstdJniKernel.of(3, true), in);
    byte[] without = compress(ZstdJniKernel.of(3, false), in);
    assertEquals(1, (with[4] >> 2) & 1, "checksum flag");
    assertEquals(0, (without[4] >> 2) & 1, "no checksum flag");
    assertEquals(0, with[4] & 3, "no dictionary id");
    assertEquals(without.length + 4, with.length);
    // A corrupted checksum fails to decode
    with[with.length - 1] ^= 0x10;
    try {
      ZstdJniKernel.of(3, true).decompress(with, 0, with.length, new byte[5000], 0, 5000);
      fail("bad checksum accepted");
    } catch (NativeCompressionException e) {
      assertTrue(e.isMalformedInput());
    }
  }

  @Test
  public void testJavaInterop() {
    for (BlockKernel k : kernels()) {
      for (int n : SIZES) {
        byte[] in = data(n, 2, n + 5L);
        // Native frames, read by the Java decoder
        byte[] c = compress(k, in);
        byte[] out = new byte[n];
        assertEquals(n, new ZstdDecompressor().decompress(c, 0, c.length, out, 0, n), k + " " + n);
        assertArrayEquals(in, out);
        // Java frames, at several levels and with and without checksums, read by the kernel
        for (int level : new int[] { -3, 1, 3, 7 }) {
          ZstdLevelCompressor java =
            new ZstdLevelCompressor(level, ZstdFrameOptions.of(level % 2 != 0, true));
          byte[] jc = new byte[java.maxCompressedLength(n)];
          int jlen = java.compress(in, 0, n, jc, 0, jc.length);
          byte[] out2 = new byte[n];
          assertEquals(n, k.decompress(jc, 0, jlen, out2, 0, n));
          assertArrayEquals(in, out2);
        }
      }
    }
  }

  @Test
  public void testFrameSequences() {
    BlockKernel k = kernels().get(0);
    byte[] a = data(3000, 1, 1);
    byte[] b = data(70000, 2, 2);
    byte[] ca = compress(k, a);
    byte[] cb = compress(ZstdJniKernel.of(1, true), b);
    byte[] skip = { 0x5A, 0x2A, 0x4D, 0x18, 3, 0, 0, 0, 9, 9, 9 };
    byte[] seq = new byte[skip.length + ca.length + cb.length];
    System.arraycopy(skip, 0, seq, 0, skip.length);
    System.arraycopy(ca, 0, seq, skip.length, ca.length);
    System.arraycopy(cb, 0, seq, skip.length + ca.length, cb.length);
    byte[] out = new byte[a.length + b.length];
    assertEquals(out.length, k.decompress(seq, 0, seq.length, out, 0, out.length));
    assertArrayEquals(a, Arrays.copyOf(out, a.length));
    assertArrayEquals(b, Arrays.copyOfRange(out, a.length, out.length));
    expectMalformed(k, seq, seq.length, out.length - 1);
  }

  @Test
  public void testDirectRoundTrips() {
    for (BlockKernel k : kernels()) {
      for (int n : SIZES) {
        byte[] in = data(n, 2, n);
        ByteBuffer src = ByteBuffer.allocateDirect(n + 20);
        src.position(10);
        src.put(in);
        int bound = k.maxCompressedLength(n);
        ByteBuffer c = ByteBuffer.allocateDirect(bound + 30);
        int clen = k.compress(src, 10, n, c, 30, bound);
        assertTrue(clen > 0);
        // Positions and limits are neither used nor changed.
        assertEquals(10 + n, src.position());
        assertEquals(0, c.position());
        ByteBuffer out = ByteBuffer.allocateDirect(n + 4);
        assertEquals(n, k.decompress(c, 30, clen, out, 4, n));
        byte[] got = new byte[n];
        out.position(4);
        out.get(got);
        assertArrayEquals(in, got);
        // Array and direct paths produce the same frame.
        assertArrayEquals(compress(k, in), copy(c, 30, clen));
        // A read-only direct source works.
        ByteBuffer out2 = ByteBuffer.allocateDirect(n);
        assertEquals(n, k.decompress(c.asReadOnlyBuffer(), 30, clen, out2, 0, n));
      }
    }
  }

  private static byte[] copy(ByteBuffer b, int pos, int len) {
    byte[] r = new byte[len];
    for (int i = 0; i < len; i++) {
      r[i] = b.get(pos + i);
    }
    return r;
  }

  @Test
  public void testCallsAreIndependent() {
    // The same input gives the same frame whatever the thread compressed before.
    NativeTestSupport.assumeNativeAvailable();
    byte[] in = data(40000, 2, 4);
    byte[] first = compress(ZstdJniKernel.of(3, false), in);
    Random r = new Random(5);
    for (int i = 0; i < 50; i++) {
      BlockKernel other = ZstdJniKernel.of(r.nextInt(12) - 2, r.nextBoolean());
      compress(other, data(r.nextInt(200000), r.nextInt(3), r.nextLong()));
      assertArrayEquals(first, compress(ZstdJniKernel.of(3, false), in));
    }
  }

  @Test
  public void testCompressDestinationTooSmall() {
    for (BlockKernel k : kernels()) {
      byte[] in = data(5000, 0, 1);
      int clen = compress(k, in).length;
      for (int cap : new int[] { 0, 1, clen / 2, clen - 1 }) {
        byte[] dst = new byte[cap + 8];
        try {
          k.compress(in, 0, in.length, dst, 4, cap);
          fail(k + " compress into " + cap + " of " + clen);
        } catch (NativeCompressionException e) {
          assertEquals(NativeCompressionException.ERR_DST_TOO_SMALL, e.getCode());
        }
        for (int i = 0; i < 4; i++) {
          assertEquals(0, dst[i]);
          assertEquals(0, dst[dst.length - 1 - i]);
        }
      }
    }
  }

  @Test
  public void testDecompressMalformed() {
    BlockKernel k = kernels().get(0);
    byte[] in = data(4096, 2, 2);
    byte[] c = compress(k, in);
    // Destination smaller than the output.
    for (int cap : new int[] { 0, 1, 2048, 4095 }) {
      expectMalformed(k, c, c.length, cap);
    }
    // Empty input is no frames, and decodes to nothing.
    assertEquals(0, k.decompress(c, 0, 0, new byte[16], 0, 16));
    // Truncated input fails.
    for (int p = 1; p < c.length; p++) {
      expectMalformed(k, c, p, 4096);
    }
    // Corrupt input: fails, or decodes within the destination.
    Random r = new Random(3);
    for (int i = 0; i < 2000; i++) {
      byte[] bad = c.clone();
      bad[r.nextInt(bad.length)] = (byte) r.nextInt();
      byte[] out = new byte[4096 + 16];
      try {
        int n = k.decompress(bad, 0, bad.length, out, 8, 4096);
        assertTrue(n <= 4096);
      } catch (NativeCompressionException e) {
        assertTrue(e.isMalformedInput());
      }
      for (int j = 0; j < 8; j++) {
        assertEquals(0, out[j]);
        assertEquals(0, out[out.length - 1 - j]);
      }
    }
  }

  private static void expectMalformed(BlockKernel k, byte[] c, int len, int cap) {
    try {
      k.decompress(c, 0, len, new byte[cap], 0, cap);
      fail("decompress of " + len + " bytes into " + cap);
    } catch (NativeCompressionException e) {
      assertTrue(e.isMalformedInput());
      assertEquals(NativeCompressionException.ERR_MALFORMED, e.getCode());
    }
  }

  @Test
  public void testConcurrentUse() throws Exception {
    final List<BlockKernel> ks = kernels();
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < 8; t++) {
        final int seed = t;
        futures.add(pool.submit(() -> {
          Random r = new Random(seed);
          for (int i = 0; i < 200; i++) {
            BlockKernel k = ks.get(r.nextInt(ks.size()));
            byte[] in = data(r.nextInt(70000), r.nextInt(3), r.nextLong());
            byte[] c = compress(k, in);
            byte[] out = new byte[in.length];
            assertEquals(in.length, k.decompress(c, 0, c.length, out, 0, out.length));
            assertArrayEquals(in, out);
          }
          return null;
        }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdown();
      pool.awaitTermination(1, TimeUnit.MINUTES);
    }
  }

  @Test
  public void testThreadsComeAndGo() throws Exception {
    // Each thread's contexts are freed when it exits; many short-lived threads must work.
    NativeTestSupport.assumeNativeAvailable();
    BlockKernel k = ZstdJniKernel.of(3, true);
    byte[] in = data(20000, 2, 6);
    byte[] c = compress(k, in);
    for (int round = 0; round < 50; round++) {
      Thread[] ts = new Thread[4];
      Throwable[] failure = new Throwable[1];
      for (int t = 0; t < ts.length; t++) {
        ts[t] = new Thread(() -> {
          try {
            assertArrayEquals(c, compress(k, in));
            byte[] out = new byte[in.length];
            assertEquals(in.length, k.decompress(c, 0, c.length, out, 0, out.length));
            assertArrayEquals(in, out);
          } catch (Throwable e) {
            synchronized (failure) {
              failure[0] = e;
            }
          }
        });
        ts[t].start();
      }
      for (Thread t : ts) {
        t.join();
      }
      if (failure[0] != null) {
        throw new AssertionError(failure[0]);
      }
    }
  }

  // Validation tests: the checks run in Java before any native call, so these need no library.

  @Test
  public void testArrayArgumentValidation() {
    BlockKernel k = ZstdJniKernel.of(3, false);
    byte[] a = new byte[64];
    byte[] b = new byte[64];
    expect(NullPointerException.class, () -> k.compress(null, 0, 0, b, 0, 64));
    expect(NullPointerException.class, () -> k.decompress(a, 0, 1, null, 0, 64));
    expect(IndexOutOfBoundsException.class, () -> k.compress(a, -1, 1, b, 0, 64));
    expect(IndexOutOfBoundsException.class, () -> k.compress(a, 0, -1, b, 0, 64));
    expect(IndexOutOfBoundsException.class, () -> k.compress(a, 60, 5, b, 0, 64));
    expect(IndexOutOfBoundsException.class, () -> k.compress(a, 65, 0, b, 0, 64));
    expect(IndexOutOfBoundsException.class, () -> k.compress(a, Integer.MAX_VALUE, 1, b, 0, 64));
    expect(IndexOutOfBoundsException.class, () -> k.decompress(a, 0, 1, b, 1, 64));
    expect(IndexOutOfBoundsException.class, () -> k.decompress(a, 0, 1, b, -1, 1));
    expect(IndexOutOfBoundsException.class, () -> k.decompress(a, 0, 1, b, 1, Integer.MAX_VALUE));
    expect(IllegalArgumentException.class, () -> k.compress(a, 0, 32, a, 16, 32));
    expect(IllegalArgumentException.class, () -> k.decompress(a, 8, 8, a, 8, 8));
    expect(IllegalArgumentException.class, () -> k.maxCompressedLength(-1));
    expect(IllegalArgumentException.class,
      () -> k.maxCompressedLength(ZstdJniKernel.MAX_INPUT_SIZE + 1));
  }

  @Test
  public void testBufferArgumentValidation() {
    BlockKernel k = ZstdJniKernel.of(3, false);
    ByteBuffer d = ByteBuffer.allocateDirect(64);
    ByteBuffer d2 = ByteBuffer.allocateDirect(64);
    ByteBuffer h = ByteBuffer.allocate(64);
    expect(NullPointerException.class, () -> k.compress(null, 0, 0, d, 0, 64));
    expect(NullPointerException.class, () -> k.decompress(d, 0, 1, null, 0, 64));
    expect(IllegalArgumentException.class, () -> k.compress(h, 0, 8, d, 0, 64));
    expect(IllegalArgumentException.class, () -> k.decompress(d, 0, 8, h, 0, 64));
    expect(IllegalArgumentException.class,
      () -> k.decompress(d, 0, 8, d2.asReadOnlyBuffer(), 0, 64));
    expect(IndexOutOfBoundsException.class, () -> k.compress(d, -1, 8, d2, 0, 64));
    expect(IndexOutOfBoundsException.class, () -> k.compress(d, 0, 65, d2, 0, 64));
    expect(IndexOutOfBoundsException.class, () -> k.compress(d, 0, 8, d2, 60, 8));
    ByteBuffer limited = ByteBuffer.allocateDirect(64);
    limited.limit(32);
    expect(IndexOutOfBoundsException.class, () -> k.compress(d, 0, 8, limited, 0, 33));
    expect(IndexOutOfBoundsException.class, () -> k.decompress(limited, 30, 4, d2, 0, 64));
    expect(IllegalArgumentException.class, () -> k.compress(d, 0, 32, d, 16, 32));
  }

  @Test
  public void testNativeRejectsAliasedBuffers() {
    // Distinct buffer objects over the same memory pass the Java checks; the native side
    // compares addresses and rejects the overlap.
    NativeTestSupport.assumeNativeAvailable();
    BlockKernel k = NativeCompressionLibrary.zstd(3, false);
    ByteBuffer d = ByteBuffer.allocateDirect(256);
    ByteBuffer dup = d.duplicate();
    for (boolean compress : new boolean[] { true, false }) {
      try {
        if (compress) {
          k.compress(d, 0, 64, dup, 32, 128);
        } else {
          k.decompress(d, 0, 64, dup, 32, 128);
        }
        fail("overlapping regions accepted");
      } catch (NativeCompressionException e) {
        assertEquals(NativeCompressionException.ERR_OVERLAP, e.getCode());
      }
    }
  }

  private interface Call {
    void run() throws Exception;
  }

  private static void expect(Class<? extends Throwable> type, Call call) {
    try {
      call.run();
      fail("expected " + type.getSimpleName());
    } catch (Throwable t) {
      if (!type.isInstance(t)) {
        throw new AssertionError("expected " + type.getSimpleName() + ", got " + t, t);
      }
    }
  }
}
