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
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests of the LZ4 kernels through the loader. Argument validation happens in Java before any
 * native call, so those tests run with or without the library; the rest are skipped without it (or
 * fail, when the native profile requires it).
 */
@Tag(SmallTests.TAG)
public class TestLz4Kernel {

  private static final int[] SIZES = { 0, 1, 15, 16, 17, 1000, 65535, 65536, 65547, 300000 };

  private static List<BlockKernel> kernels() {
    NativeTestSupport.assumeNativeAvailable();
    List<BlockKernel> ks = new ArrayList<>();
    for (Lz4JniKernel.ArrayAccess a : Lz4JniKernel.ArrayAccess.values()) {
      ks.add(Lz4JniKernel.fast(a));
      ks.add(Lz4JniKernel.hc(1, a));
      ks.add(Lz4JniKernel.hc(9, a));
      ks.add(Lz4JniKernel.hc(12, a));
    }
    // Through the library, with the default access
    ks.add(0, NativeCompressionLibrary.lz4());
    return ks;
  }

  @Test
  public void testArrayAccessProperty() {
    String key = Lz4JniKernel.ARRAY_ACCESS_PROPERTY;
    String old = System.getProperty(key);
    try {
      System.clearProperty(key);
      assertEquals(Lz4JniKernel.ArrayAccess.CRITICAL, Lz4JniKernel.defaultArrayAccess());
      System.setProperty(key, "Region_Copy");
      assertEquals(Lz4JniKernel.ArrayAccess.REGION_COPY, Lz4JniKernel.defaultArrayAccess());
      System.setProperty(key, "direct_copy");
      assertEquals(Lz4JniKernel.ArrayAccess.DIRECT_COPY, Lz4JniKernel.defaultArrayAccess());
      System.setProperty(key, "pinned");
      try {
        Lz4JniKernel.defaultArrayAccess();
        fail();
      } catch (IllegalArgumentException expected) {
        // expected
      }
    } finally {
      if (old == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, old);
      }
    }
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
          for (int i = dstOff + clen; i < c.length; i++) {
            assertEquals(0x5a, c[i]);
          }
          byte[] out = new byte[3 + n + 9];
          int dlen = k.decompress(c, dstOff, clen, out, 3, n);
          assertEquals(n, dlen, k + " n=" + n);
          assertArrayEquals(in, Arrays.copyOfRange(out, 3, 3 + n));
        }
      }
    }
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
        // Array and direct paths produce the same block.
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
    // Empty input.
    expectMalformed(k, c, 0, 4096);
    // Truncated input: fails, or decodes to a strict prefix of the original.
    for (int p = 1; p < c.length; p++) {
      byte[] out = new byte[4096];
      try {
        int n = k.decompress(c, 0, p, out, 0, out.length);
        assertTrue(n < in.length);
        assertArrayEquals(Arrays.copyOf(in, n), Arrays.copyOf(out, n));
      } catch (NativeCompressionException e) {
        assertTrue(e.isMalformedInput());
      }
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

  // Validation tests: the checks run in Java before any native call, so these need no library.

  @Test
  public void testArrayArgumentValidation() {
    BlockKernel k = Lz4JniKernel.fast();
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
      () -> k.maxCompressedLength(Lz4JniKernel.MAX_INPUT_SIZE + 1));
    expect(IllegalArgumentException.class, () -> Lz4JniKernel.hc(0));
    expect(IllegalArgumentException.class, () -> Lz4JniKernel.hc(13));
  }

  @Test
  public void testBufferArgumentValidation() {
    BlockKernel k = Lz4JniKernel.fast();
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
    BlockKernel k = NativeCompressionLibrary.lz4();
    ByteBuffer d = ByteBuffer.allocateDirect(128);
    ByteBuffer dup = d.duplicate();
    try {
      k.compress(d, 0, 64, dup, 32, 64);
      fail("overlapping regions accepted");
    } catch (NativeCompressionException e) {
      assertEquals(NativeCompressionException.ERR_OVERLAP, e.getCode());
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
