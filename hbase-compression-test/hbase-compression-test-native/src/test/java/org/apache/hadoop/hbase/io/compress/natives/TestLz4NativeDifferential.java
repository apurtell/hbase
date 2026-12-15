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

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel;
import org.apache.hadoop.hbase.io.compress.natives.lz4.Lz4NativeCompressor;
import org.apache.hadoop.hbase.io.compress.natives.lz4.Lz4NativeDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Differential tests of the native LZ4 kernels against the Java kernels, through the adapters the
 * native codec uses, with every array access variant of the JNI binding: each decodes the other's
 * output to the input, on byte arrays and on direct buffers, and both accept exactly the same
 * malformed inputs, decoding the same output when they accept.
 */
@Tag(SmallTests.TAG)
public class TestLz4NativeDifferential {

  private static final Logger LOG = LoggerFactory.getLogger(TestLz4NativeDifferential.class);

  private static final int[] SIZES =
    { 0, 1, 4, 12, 13, 15, 16, 17, 100, 1000, 4096, 65535, 65536, 65547, 300000 };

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
    Compressor javaC = new Lz4Compressor();
    Decompressor javaD = new Lz4Decompressor();
    for (Lz4JniKernel.ArrayAccess access : Lz4JniKernel.ArrayAccess.values()) {
      Compressor nativeC = new Lz4NativeCompressor(Lz4JniKernel.fast(access));
      Decompressor nativeD = new Lz4NativeDecompressor(Lz4JniKernel.fast(access));
      int identical = 0;
      List<byte[]> inputs = inputs();
      for (byte[] in : inputs) {
        byte[] fromJava = compress(javaC, in);
        byte[] fromNative = compress(nativeC, in);
        if (Arrays.equals(fromJava, fromNative)) {
          identical++;
        }
        assertArrayEquals(in, decompress(nativeD, fromJava, in.length));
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
      LOG.info("{}: {} of {} compressed outputs identical to the Java kernel's", access, identical,
        inputs.size());
    }
  }

  private static final int MAX_CAPACITY = 4096 + 64;
  private static final ByteBuffer JAVA_IN = ByteBuffer.allocateDirect(MAX_CAPACITY * 2);
  private static final ByteBuffer JAVA_OUT = ByteBuffer.allocateDirect(MAX_CAPACITY);
  private static final ByteBuffer NATIVE_IN = ByteBuffer.allocateDirect(MAX_CAPACITY * 2);
  private static final ByteBuffer NATIVE_OUT = ByteBuffer.allocateDirect(MAX_CAPACITY);

  /** Decodes into an array of {@code cap} bytes; returns the length, or -1 when rejected. */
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
   * Decodes with both kernels, on arrays and on direct buffers: both must reject, or both accept
   * with the same output.
   */
  private static void agree(Decompressor javaD, Decompressor nativeD, byte[] in, int cap,
    String what) {
    byte[] javaOut = new byte[cap];
    byte[] nativeOut = new byte[cap];
    int javaN = decode(javaD, in, javaOut);
    int nativeN = decode(nativeD, in, nativeOut);
    assertEquals(javaN, nativeN, what);
    if (javaN >= 0) {
      assertArrayEquals(Arrays.copyOf(javaOut, javaN), Arrays.copyOf(nativeOut, nativeN), what);
    }
    int javaDirect = decode(javaD, in, cap, JAVA_IN, JAVA_OUT);
    int nativeDirect = decode(nativeD, in, cap, NATIVE_IN, NATIVE_OUT);
    assertEquals(javaN, javaDirect, what + ", Java on direct buffers");
    assertEquals(javaN, nativeDirect, what + ", native on direct buffers");
    for (int i = 0; i < nativeDirect; i++) {
      assertEquals(javaOut[i], NATIVE_OUT.get(i), what + ", native on direct buffers");
    }
  }

  /** Blocks that break the block format's rules, and valid blocks next to them. */
  @Test
  public void testFormatRules() {
    byte[] offsetZeroSafe = { 0x40, 'a', 'b', 'c', 'd', 0, 0, 0x50, 'e', 'f', 'g', 'h', 'i' };
    byte[] offsetZeroFast = new byte[49];
    System.arraycopy(new byte[] { 0x44, 'a', 'b', 'c', 'd', 0, 0, (byte) 0xF0, 25 }, 0,
      offsetZeroFast, 0, 9);
    Arrays.fill(offsetZeroFast, 9, 49, (byte) 'z');
    byte[] offsetFourFast = offsetZeroFast.clone();
    offsetFourFast[5] = 4;
    byte[] shortTail = new byte[21];
    shortTail[0] = (byte) 0xE0;
    Arrays.fill(shortTail, 1, 15, (byte) 'q');
    shortTail[15] = 8;
    shortTail[17] = 0x30;
    System.arraycopy("xyz".getBytes(StandardCharsets.US_ASCII), 0, shortTail, 18, 3);
    byte[] fiveTail = Arrays.copyOf(shortTail, 23);
    fiveTail[17] = 0x50;
    System.arraycopy("vwxyz".getBytes(StandardCharsets.US_ASCII), 0, fiveTail, 18, 5);
    byte[] longMatchTail = { 0x1F, 'a', 1, 0, (byte) 0xFF, 0, 0x30, 'x', 'y', 'z' };
    byte[] literalsOnly = { 0x30, 'a', 'b', 'c' };
    Object[][] vectors = { { "offset zero, safe loop", offsetZeroSafe, -1 },
      { "offset zero, fast loop", offsetZeroFast, -1 },
      { "offset four, fast loop", offsetFourFast, 4 + 8 + 40 },
      { "three last literals after a match", shortTail, -1 },
      { "five last literals after a match", fiveTail, 14 + 4 + 5 },
      { "three last literals after a long match", longMatchTail, -1 },
      { "three literals only", literalsOnly, 3 } };
    Decompressor javaD = new Lz4Decompressor();
    for (Lz4JniKernel.ArrayAccess access : Lz4JniKernel.ArrayAccess.values()) {
      Decompressor nativeD = new Lz4NativeDecompressor(Lz4JniKernel.fast(access));
      for (Object[] v : vectors) {
        String what = access + " " + v[0];
        byte[] block = (byte[]) v[1];
        assertEquals((int) (Integer) v[2], decode(javaD, block, new byte[4096]), what + ", Java");
        agree(javaD, nativeD, block, 4096, what);
      }
    }
  }

  @Test
  public void testMalformedInputAgreement() {
    Compressor javaC = new Lz4Compressor();
    Decompressor javaD = new Lz4Decompressor();
    for (Lz4JniKernel.ArrayAccess access : Lz4JniKernel.ArrayAccess.values()) {
      Decompressor nativeD = new Lz4NativeDecompressor(Lz4JniKernel.fast(access));
      for (int kind = 0; kind < 3; kind++) {
        byte[] in = data(4096, kind, 7 + kind);
        byte[] c = compress(javaC, in);
        // Every truncation
        for (int p = 0; p < c.length; p++) {
          agree(javaD, nativeD, Arrays.copyOf(c, p), in.length, access + " prefix " + p);
        }
        // Output capacity too small, by one and by more
        for (int cap : new int[] { 0, 1, in.length / 2, in.length - 1 }) {
          agree(javaD, nativeD, c, cap, access + " capacity " + cap);
        }
        // Single byte corruptions
        Random r = new Random(11 + kind);
        for (int i = 0; i < 3000; i++) {
          byte[] bad = c.clone();
          bad[r.nextInt(bad.length)] = (byte) r.nextInt();
          agree(javaD, nativeD, bad, in.length + 64, access + " corruption " + i);
        }
      }
      // Random inputs
      Random r = new Random(13);
      for (int i = 0; i < 3000; i++) {
        byte[] bad = new byte[1 + r.nextInt(64)];
        r.nextBytes(bad);
        agree(javaD, nativeD, bad, 4096, access + " random " + i);
      }
    }
  }

  @Test
  public void testArgumentValidationMatchesJava() {
    Decompressor nativeD = new Lz4NativeDecompressor(Lz4JniKernel.fast());
    Compressor nativeC = new Lz4NativeCompressor(Lz4JniKernel.fast());
    byte[] b = new byte[16];
    assertThrows(IllegalArgumentException.class, () -> nativeD.decompress(b, -1, 1, b, 0, 1));
    assertThrows(IllegalArgumentException.class, () -> nativeD.decompress(b, 0, 17, b, 0, 1));
    assertThrows(IllegalArgumentException.class, () -> nativeD.decompress(b, 0, 1, b, 8, 9));
    assertThrows(IllegalArgumentException.class, () -> nativeC.compress(b, 0, 16, b, 0, 16));
    assertThrows(IllegalArgumentException.class,
      () -> new Lz4Compressor().compress(b, 0, 16, b, 0, 16));
  }
}
