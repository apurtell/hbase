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
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.SnappyJniKernel;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests of the Snappy kernel through the loader. Argument validation happens in Java before any
 * native call, so those tests run with or without the library; the rest are skipped without it (or
 * fail, when the native profile requires it). The Java Snappy compressor and decompressor are the
 * reference: blocks written by either are read by both, and the native decoder accepts, refuses and
 * decodes exactly what the Java decoder does.
 */
@Tag(SmallTests.TAG)
public class TestSnappyKernel {

  private static final int[] SIZES =
    { 0, 1, 15, 16, 17, 1000, 65535, 65536, 65547, 131073, 300000 };

  private static List<BlockKernel> kernels() {
    NativeTestSupport.assumeNativeAvailable();
    List<BlockKernel> ks = new ArrayList<>();
    for (Lz4JniKernel.ArrayAccess a : Lz4JniKernel.ArrayAccess.values()) {
      ks.add(SnappyJniKernel.get(a));
    }
    // Through the library, with the default access
    ks.add(0, NativeCompressionLibrary.snappy());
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

  private static byte[] javaCompress(byte[] in) {
    SnappyCompressor java = new SnappyCompressor();
    byte[] c = new byte[java.maxCompressedLength(in.length)];
    int n = java.compress(in, 0, in.length, c, 0, c.length);
    return Arrays.copyOf(c, n);
  }

  @Test
  public void testMaxCompressedLengthMatchesJava() {
    NativeTestSupport.assumeNativeAvailable();
    SnappyCompressor java = new SnappyCompressor();
    BlockKernel k = NativeCompressionLibrary.snappy();
    for (int n : new int[] { 0, 1, 6, 100, 65536, 1 << 20, SnappyJniKernel.MAX_INPUT_SIZE }) {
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
          // The encoder may use the destination range past the block as scratch, but no more
          for (int i = dstOff + bound; i < c.length; i++) {
            assertEquals(0x5a, c[i]);
          }
          byte[] block = Arrays.copyOfRange(c, dstOff, dstOff + clen);
          assertEquals(n, SnappyDecompressor.getUncompressedLength(block, 0), k + " n=" + n);
          // Every access mode writes the same block
          assertArrayEquals(compress(NativeCompressionLibrary.snappy(), in), block, k + " n=" + n);
          byte[] out = new byte[3 + n + 9];
          int dlen = k.decompress(c, dstOff, clen, out, 3, n);
          assertEquals(n, dlen, k + " n=" + n);
          assertArrayEquals(in, Arrays.copyOfRange(out, 3, 3 + n));
          // Into a larger range: only the decoded bytes are written
          Arrays.fill(out, (byte) 0x5a);
          assertEquals(n, k.decompress(c, dstOff, clen, out, 3, n + 9));
          for (int i = 3 + n; i < out.length; i++) {
            assertEquals(0x5a, out[i]);
          }
        }
      }
    }
  }

  @Test
  public void testJavaInterop() {
    for (BlockKernel k : kernels()) {
      for (int n : SIZES) {
        for (int kind = 0; kind < 3; kind++) {
          byte[] in = data(n, kind, n + 5L + kind);
          // Native blocks, read by the Java decoder
          byte[] c = compress(k, in);
          byte[] out = new byte[n];
          assertEquals(n, new SnappyDecompressor().decompress(c, 0, c.length, out, 0, n),
            k + " " + n);
          assertArrayEquals(in, out);
          // Java blocks, read by the kernel
          byte[] jc = javaCompress(in);
          byte[] out2 = new byte[n];
          assertEquals(n, k.decompress(jc, 0, jc.length, out2, 0, n));
          assertArrayEquals(in, out2);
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
  public void testCallsAreIndependent() {
    // The same input gives the same block whatever the thread compressed before.
    NativeTestSupport.assumeNativeAvailable();
    BlockKernel k = NativeCompressionLibrary.snappy();
    byte[] in = data(40000, 2, 4);
    byte[] first = compress(k, in);
    Random r = new Random(5);
    for (int i = 0; i < 50; i++) {
      compress(k, data(r.nextInt(200000), r.nextInt(3), r.nextLong()));
      assertArrayEquals(first, compress(k, in));
    }
  }

  @Test
  public void testCompressDestinationTooSmall() {
    for (BlockKernel k : kernels()) {
      byte[] in = data(5000, 2, 1);
      int bound = k.maxCompressedLength(in.length);
      int clen = compress(k, in).length;
      // Below the bound fails, even with room for the block, and writes nothing
      for (int cap : new int[] { 0, 1, clen - 1, clen, bound - 1 }) {
        byte[] dst = new byte[cap + 8];
        try {
          k.compress(in, 0, in.length, dst, 4, cap);
          fail(k + " compress into " + cap + " of " + bound);
        } catch (NativeCompressionException e) {
          assertEquals(NativeCompressionException.ERR_DST_TOO_SMALL, e.getCode());
        }
        for (byte b : dst) {
          assertEquals(0, b);
        }
      }
    }
  }

  @Test
  public void testDecompressDestinationTooSmall() {
    for (BlockKernel k : kernels()) {
      byte[] in = data(4096, 2, 2);
      byte[] c = compress(k, in);
      // A block declaring more than the destination holds fails before writing anything
      for (int cap : new int[] { 0, 1, 2048, 4095 }) {
        byte[] out = new byte[cap + 8];
        try {
          k.decompress(c, 0, c.length, out, 4, cap);
          fail(k + " decompress into " + cap);
        } catch (NativeCompressionException e) {
          assertEquals(NativeCompressionException.ERR_DST_TOO_SMALL, e.getCode());
          assertTrue(!e.isMalformedInput());
        }
        for (byte b : out) {
          assertEquals(0, b);
        }
      }
    }
  }

  @Test
  public void testDecompressMalformed() {
    BlockKernel k = kernels().get(0);
    byte[] in = data(4096, 2, 2);
    byte[] c = compress(k, in);
    // No input has no length, and is malformed
    expectMalformed(k, c, 0, 4096);
    // Truncated input fails
    for (int p = 1; p < c.length; p++) {
      expectMalformed(k, c, p, 4096);
    }
    // A length that does not fit in 32 bits
    byte[] wide = { (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x10 };
    expectMalformed(k, wide, wide.length, 16);
  }

  /**
   * Mutated blocks: the native decoder fails exactly when the Java decoder does, as malformed input
   * when it throws {@link MalformedInputException} and as too small a destination when it throws
   * {@link IllegalArgumentException}, and otherwise decodes the same bytes, within the destination.
   */
  @Test
  public void testMutationsAgreeWithJava() {
    List<BlockKernel> ks = kernels();
    Random r = new Random(3);
    SnappyDecompressor java = new SnappyDecompressor();
    for (int i = 0; i < 4000; i++) {
      byte[] in = data(1 + r.nextInt(5000), r.nextInt(3), r.nextLong());
      byte[] bad = compress(ks.get(0), in);
      for (int m = 1 + r.nextInt(3); m > 0; m--) {
        bad[r.nextInt(bad.length)] = (byte) r.nextInt();
      }
      int cap = r.nextInt(4) == 0 ? r.nextInt(in.length + 1) : in.length + r.nextInt(64);
      byte[] want = new byte[cap];
      String javaOutcome;
      try {
        javaOutcome = "returned " + java.decompress(bad, 0, bad.length, want, 0, cap);
      } catch (MalformedInputException e) {
        javaOutcome = "malformed";
      } catch (IllegalArgumentException e) {
        javaOutcome = "too small";
      }
      BlockKernel k = ks.get(i % ks.size());
      byte[] got = new byte[cap + 16];
      String nativeOutcome;
      try {
        nativeOutcome = "returned " + k.decompress(bad, 0, bad.length, got, 8, cap);
      } catch (NativeCompressionException e) {
        nativeOutcome = e.getCode() == NativeCompressionException.ERR_MALFORMED ? "malformed"
          : e.getCode() == NativeCompressionException.ERR_DST_TOO_SMALL ? "too small"
          : e.toString();
      }
      assertEquals(javaOutcome, nativeOutcome, k + " mutation " + i);
      if (javaOutcome.startsWith("returned")) {
        int n = Integer.parseInt(javaOutcome.substring("returned ".length()));
        assertArrayEquals(Arrays.copyOf(want, n), Arrays.copyOfRange(got, 8, 8 + n));
      }
      for (int j = 0; j < 8; j++) {
        assertEquals(0, got[j]);
        assertEquals(0, got[got.length - 1 - j]);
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
            assertArrayEquals(javaDecodable(c, in.length), in);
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

  private static byte[] javaDecodable(byte[] c, int n) {
    byte[] out = new byte[n];
    assertEquals(n, new SnappyDecompressor().decompress(c, 0, c.length, out, 0, n));
    return out;
  }

  @Test
  public void testThreadsComeAndGo() throws Exception {
    // Each thread's encoder table is its own and freed when it exits; many short-lived threads
    // must work.
    NativeTestSupport.assumeNativeAvailable();
    BlockKernel k = NativeCompressionLibrary.snappy();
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
    BlockKernel k = SnappyJniKernel.get(Lz4JniKernel.ArrayAccess.CRITICAL);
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
      () -> k.maxCompressedLength(SnappyJniKernel.MAX_INPUT_SIZE + 1));
  }

  @Test
  public void testBufferArgumentValidation() {
    BlockKernel k = SnappyJniKernel.get(Lz4JniKernel.ArrayAccess.CRITICAL);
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
    BlockKernel k = NativeCompressionLibrary.snappy();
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
