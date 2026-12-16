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
package org.apache.hadoop.hbase.io.compress.natives;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.ZstdJniKernel;
import org.apache.hadoop.hbase.io.compress.natives.zstd.ZstdNativeCompressor;
import org.apache.hadoop.hbase.io.compress.natives.zstd.ZstdNativeDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameOptions;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdTuning;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Differential tests of the native Zstandard kernel against the Java kernels, through the adapters
 * the native codec uses, with every array access variant of the JNI binding: each decodes the
 * other's output to the input, on byte arrays and on direct buffers, at the levels HBase uses, with
 * and without checksums; and on malformed input neither writes beyond the output capacity, and the
 * native kernel accepts what the Java kernel accepts, with the same output. Zstandard decoders
 * differ in which corruptions of a frame without a checksum they detect, so there the native kernel
 * may accept what the Java kernel rejects. Truncated frames and frames decoded into too small a
 * capacity are rejected by both, and a corrupted frame with a checksum is rejected by both unless
 * the native kernel decodes it to the original data, which the checksum verifies.
 */
@Tag(SmallTests.TAG)
public class TestZstdNativeDifferential {

  private static final Logger LOG = LoggerFactory.getLogger(TestZstdNativeDifferential.class);

  private static final int[] SIZES =
    { 0, 1, 4, 12, 13, 100, 1000, 4096, 65535, 65536, 65547, 131072, 131073, 300000 };

  private static final int[] LEVELS = { -5, 1, 2, 3, 6 };

  @BeforeAll
  public static void checkNative() {
    NativeTestSupport.assumeNative();
  }

  private static byte[] data(int size, int kind, long seed) {
    Random r = new Random(seed);
    byte[] b = new byte[size];
    switch (kind) {
      case 0: // text-like
        String[] words = { "row", "family", "qualifier", "value", "timestamp", "region", "x" };
        StringBuilder sb = new StringBuilder();
        while (sb.length() < size) {
          sb.append(words[r.nextInt(words.length)]).append(r.nextInt(1000)).append(' ');
        }
        System.arraycopy(sb.toString().getBytes(StandardCharsets.UTF_8), 0, b, 0, size);
        break;
      case 1: // random
        r.nextBytes(b);
        break;
      case 2: // short repeating record
        String record = "record-a/record-b/";
        for (int i = 0; i < size; i++) {
          b[i] = (byte) record.charAt(i % record.length());
        }
        break;
      default: // zeros
        break;
    }
    return b;
  }

  private static List<byte[]> inputs() {
    List<byte[]> list = new ArrayList<>();
    for (int size : SIZES) {
      for (int kind = 0; kind < 4; kind++) {
        list.add(data(size, kind, size * 31L + kind));
      }
    }
    return list;
  }

  private static byte[] compress(Compressor c, byte[] in) {
    byte[] out = new byte[c.maxCompressedLength(in.length)];
    int n = c.compress(in, 0, in.length, out, 0, out.length);
    return Arrays.copyOf(out, n);
  }

  private static byte[] decompress(Decompressor d, byte[] in, int length) {
    byte[] out = new byte[length];
    int n = d.decompress(in, 0, in.length, out, 0, length);
    assertEquals(length, n);
    return out;
  }

  private static ByteBuffer direct(byte[] b) {
    ByteBuffer bb = ByteBuffer.allocateDirect(b.length);
    bb.put(b).flip();
    return bb;
  }

  @Test
  public void testRoundTripsBetweenKernels() {
    Decompressor javaD = new ZstdDecompressor();
    for (Lz4JniKernel.ArrayAccess access : Lz4JniKernel.ArrayAccess.values()) {
      Decompressor nativeD = new ZstdNativeDecompressor(ZstdJniKernel.of(3, false, access));
      for (int level : LEVELS) {
        boolean checksum = level % 2 != 0;
        Compressor javaC = new ZstdLevelCompressor(level, ZstdFrameOptions.of(checksum, true),
          ZstdTuning.throughput(level));
        Compressor javaRef = new ZstdLevelCompressor(level, ZstdFrameOptions.of(checksum, true));
        Compressor nativeC = new ZstdNativeCompressor(ZstdJniKernel.of(level, checksum, access));
        int sameSize = 0;
        List<byte[]> inputs = inputs();
        long javaTotal = 0;
        long nativeTotal = 0;
        for (byte[] in : inputs) {
          byte[] fromJava = compress(javaC, in);
          byte[] fromRef = compress(javaRef, in);
          byte[] fromNative = compress(nativeC, in);
          javaTotal += fromRef.length;
          nativeTotal += fromNative.length;
          if (fromRef.length == fromNative.length) {
            sameSize++;
          }
          assertArrayEquals(in, decompress(nativeD, fromJava, in.length));
          assertArrayEquals(in, decompress(nativeD, fromRef, in.length));
          assertArrayEquals(in, decompress(javaD, fromNative, in.length));
          assertArrayEquals(in, decompress(nativeD, fromNative, in.length));
          // Direct buffers both ways
          ByteBuffer src = direct(in);
          ByteBuffer dst = ByteBuffer.allocateDirect(nativeC.maxCompressedLength(in.length));
          nativeC.compress(src, dst);
          assertEquals(0, src.position());
          dst.flip();
          byte[] viaDirect = new byte[dst.remaining()];
          dst.duplicate().get(viaDirect);
          assertArrayEquals(fromNative, viaDirect);
          ByteBuffer back = ByteBuffer.allocateDirect(in.length);
          nativeD.decompress(direct(fromJava), back);
          assertEquals(in.length, back.position());
          back.flip();
          byte[] out = new byte[in.length];
          back.get(out);
          assertArrayEquals(in, out);
        }
        LOG.info(
          "{} level {}: {} of {} outputs the size of the Java reference kernel's;"
            + " {} bytes native, {} Java reference",
          access, level, sameSize, inputs.size(), nativeTotal, javaTotal);
      }
    }
  }

  private static final int MAX_CAPACITY = 8192 + 64;
  private static final ByteBuffer JAVA_IN = ByteBuffer.allocateDirect(MAX_CAPACITY * 2);
  private static final ByteBuffer JAVA_OUT = ByteBuffer.allocateDirect(MAX_CAPACITY);
  private static final ByteBuffer NATIVE_IN = ByteBuffer.allocateDirect(MAX_CAPACITY * 2);
  private static final ByteBuffer NATIVE_OUT = ByteBuffer.allocateDirect(MAX_CAPACITY);

  /** Decodes into the array; returns the length, or -1 when rejected. */
  private static int decode(Decompressor d, byte[] in, byte[] out) {
    try {
      return d.decompress(in, 0, in.length, out, 0, out.length);
    } catch (MalformedInputException e) {
      return -1;
    }
  }

  /** Decodes between direct buffers; returns the length, or -1 when rejected. */
  private static int decode(Decompressor d, byte[] in, int cap, ByteBuffer src, ByteBuffer dst) {
    src.clear();
    src.put(in).flip();
    dst.clear().limit(cap);
    try {
      d.decompress(src, dst);
      return dst.position();
    } catch (MalformedInputException e) {
      return -1;
    }
  }

  /**
   * Counts of malformed inputs both kernels accepted, both rejected, and only the native kernel
   * accepted.
   */
  private static final class Tally {
    int accepted;
    int rejected;
    int nativeOnly;
  }

  /**
   * Decodes with both kernels, on arrays and on direct buffers. Neither may write past the
   * capacity, and what the Java kernel accepts the native kernel must accept with the same output.
   * Unless {@code original} is null, the native kernel may accept what the Java kernel rejects only
   * by decoding it to {@code original}.
   */
  private static void agree(Decompressor javaD, Decompressor nativeD, byte[] in, int cap,
    byte[] original, String what, Tally tally) {
    byte[] javaOut = new byte[cap];
    byte[] nativeOut = new byte[cap + 16];
    Arrays.fill(nativeOut, (byte) 0x5a);
    int javaN = decode(javaD, in, javaOut);
    int nativeN;
    try {
      nativeN = nativeD.decompress(in, 0, in.length, nativeOut, 0, cap);
    } catch (MalformedInputException e) {
      nativeN = -1;
    }
    for (int i = cap; i < nativeOut.length; i++) {
      assertEquals(0x5a, nativeOut[i], what + ": native wrote past the capacity");
    }
    assertTrue(nativeN <= cap, what);
    if (javaN >= 0) {
      assertTrue(javaN <= cap, what);
      assertEquals(javaN, nativeN, what);
      assertArrayEquals(Arrays.copyOf(javaOut, javaN), Arrays.copyOf(nativeOut, nativeN), what);
      tally.accepted++;
    } else if (nativeN < 0) {
      tally.rejected++;
    } else {
      assertTrue(original == null || Arrays.equals(original, Arrays.copyOf(nativeOut, nativeN)),
        what + ": only the native kernel accepted, decoding to other data");
      tally.nativeOnly++;
    }
    int javaDirect = decode(javaD, in, cap, JAVA_IN, JAVA_OUT);
    int nativeDirect = decode(nativeD, in, cap, NATIVE_IN, NATIVE_OUT);
    assertEquals(javaN, javaDirect, what + ", Java on direct buffers");
    assertEquals(nativeN, nativeDirect, what + ", native on direct buffers");
    for (int i = 0; i < nativeDirect; i++) {
      assertEquals(nativeOut[i], NATIVE_OUT.get(i), what + ", native on direct buffers");
    }
  }

  @Test
  public void testMalformedInputAgreement() {
    Decompressor javaD = new ZstdDecompressor();
    for (Lz4JniKernel.ArrayAccess access : Lz4JniKernel.ArrayAccess.values()) {
      Decompressor nativeD = new ZstdNativeDecompressor(ZstdJniKernel.of(3, false, access));
      Tally tally = new Tally();
      for (int kind = 0; kind < 3; kind++) {
        for (int level : new int[] { 1, 3 }) {
          for (boolean checksum : new boolean[] { false, true }) {
            byte[] in = data(8192, kind, 7 + kind);
            byte[] c = compress(new ZstdNativeCompressor(ZstdJniKernel.of(level, checksum)), in);
            String base = access + " kind " + kind + " level " + level + " checksum " + checksum;
            // Every truncation
            for (int p = 0; p < c.length; p++) {
              agree(javaD, nativeD, Arrays.copyOf(c, p), in.length, in, base + " prefix " + p,
                tally);
            }
            // Output capacity too small, by one and by more
            for (int cap : new int[] { 0, 1, in.length / 2, in.length - 1 }) {
              agree(javaD, nativeD, c, cap, in, base + " capacity " + cap, tally);
            }
            // Single byte corruptions
            Random r = new Random(11 + kind + level);
            for (int i = 0; i < 1000; i++) {
              byte[] bad = c.clone();
              bad[r.nextInt(bad.length)] = (byte) r.nextInt();
              agree(javaD, nativeD, bad, in.length + 64, checksum ? in : null,
                base + " corruption " + i, tally);
            }
          }
        }
      }
      // Random inputs behind a frame magic number
      Random r = new Random(13);
      for (int i = 0; i < 3000; i++) {
        byte[] bad = new byte[5 + r.nextInt(64)];
        r.nextBytes(bad);
        bad[0] = 0x28;
        bad[1] = (byte) 0xB5;
        bad[2] = 0x2F;
        bad[3] = (byte) 0xFD;
        agree(javaD, nativeD, bad, 4096, null, access + " random " + i, tally);
      }
      LOG.info("{}: {} malformed inputs both accepted, {} both rejected, {} only native accepted",
        access, tally.accepted, tally.rejected, tally.nativeOnly);
    }
  }

  @Test
  public void testArgumentValidationMatchesJava() {
    Decompressor nativeD = new ZstdNativeDecompressor(ZstdJniKernel.of(3, false));
    Compressor nativeC = new ZstdNativeCompressor(ZstdJniKernel.of(3, false));
    byte[] b = new byte[16];
    assertThrows(IllegalArgumentException.class, () -> nativeD.decompress(b, -1, 1, b, 0, 1));
    assertThrows(IllegalArgumentException.class, () -> nativeD.decompress(b, 0, 17, b, 0, 1));
    assertThrows(IllegalArgumentException.class, () -> nativeD.decompress(b, 0, 1, b, 8, 9));
    assertThrows(IllegalArgumentException.class, () -> nativeC.compress(b, 0, 16, b, 0, 16));
    assertThrows(IllegalArgumentException.class,
      () -> new ZstdDecompressor().decompress(b, -1, 1, b, 0, 1));
  }
}
