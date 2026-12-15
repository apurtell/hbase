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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliTestData.Kind;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests the Java encoder with the Java decoder: streams of every supported quality and window, of
 * sizes from empty to past the window and the largest meta-block, decode to the input; arguments
 * are checked; and an encoder reused across streams writes the same output as a new one.
 */
@Tag(SmallTests.TAG)
public class TestBrotliEncoder {

  /** Compresses with a new array of the largest stream size and returns the stream. */
  static byte[] compress(BrotliEncoder encoder, byte[] in) {
    byte[] out = new byte[BrotliEncoder.maxCompressedLength(in.length)];
    int n = encoder.compress(in, 0, in.length, out, 0, out.length);
    return Arrays.copyOf(out, n);
  }

  static void assertDecodes(byte[] in, byte[] stream, String what) {
    byte[] out = BrotliTestData.decodeFresh(stream, in.length);
    assertNotNull(out, what);
    assertArrayEquals(in, out, what);
  }

  @Test
  public void testRoundTripEveryWindow() {
    long seed = 1;
    for (int quality = BrotliEncoder.MIN_QUALITY; quality <= BrotliEncoder.MAX_QUALITY; quality++) {
      for (int window = BrotliEncoder.MIN_WINDOW_BITS; window
          <= BrotliEncoder.MAX_WINDOW_BITS; window++) {
        BrotliEncoder encoder = new BrotliEncoder(quality, window);
        for (Kind kind : Kind.values()) {
          int[] sizes = { 0, 1, 2, 3, 100, 1000, (1 << window) + 17, 65536, 70_000, 300_000 };
          for (int size : sizes) {
            byte[] in = BrotliTestData.generate(kind, size, seed++);
            byte[] stream = compress(encoder, in);
            assertTrue(stream.length <= BrotliEncoder.maxCompressedLength(size));
            assertDecodes(in, stream, kind + " " + size + " q" + quality + " w" + window);
          }
        }
      }
    }
  }

  @Test
  public void testLargerThanMetaBlock() {
    // Past the largest meta-block of the smaller windows and across many input blocks
    for (int window : new int[] { 10, 16, 18, 22 }) {
      BrotliEncoder encoder = new BrotliEncoder(6, window);
      for (Kind kind : new Kind[] { Kind.TEXT, Kind.KV, Kind.RANDOM }) {
        byte[] in = BrotliTestData.generate(kind, 2_100_000, window);
        assertDecodes(in, compress(encoder, in), kind + " w" + window);
      }
    }
  }

  @Test
  public void testFixedSeedFuzz() {
    Random r = new Random(0x5EEDL);
    Kind[] kinds = Kind.values();
    BrotliEncoder[] encoders =
      new BrotliEncoder[] { new BrotliEncoder(5, 22), new BrotliEncoder(6, 22),
        new BrotliEncoder(5, 16), new BrotliEncoder(6, 10), new BrotliEncoder(6, 24) };
    for (int i = 0; i < 400; i++) {
      int size = r.nextInt(4) == 0 ? r.nextInt(200_000) : r.nextInt(70_000);
      byte[] in = BrotliTestData.generate(kinds[r.nextInt(kinds.length)], size, r.nextLong());
      // Splice in bytes of another kind, so that meta-blocks mix compressible and random data
      if (size > 100 && r.nextBoolean()) {
        byte[] other =
          BrotliTestData.generate(kinds[r.nextInt(kinds.length)], size / 2, r.nextLong());
        System.arraycopy(other, 0, in, r.nextInt(size - size / 2), other.length);
      }
      BrotliEncoder encoder = encoders[r.nextInt(encoders.length)];
      assertDecodes(in, compress(encoder, in), "iteration " + i);
    }
  }

  @Test
  public void testReuseWritesSameOutput() {
    BrotliEncoder reused = new BrotliEncoder(6, 22);
    // Leave large state behind first, then check smaller streams against new encoders
    compress(reused, BrotliTestData.generate(Kind.TEXT, 1_000_000, 7));
    for (Kind kind : Kind.values()) {
      for (int size : new int[] { 0, 5, 4000, 65536, 100_000 }) {
        byte[] in = BrotliTestData.generate(kind, size, size);
        assertArrayEquals(compress(new BrotliEncoder(6, 22), in), compress(reused, in),
          kind + " " + size);
      }
    }
  }

  @Test
  public void testOffsetsAndByteBuffers() {
    BrotliEncoder encoder = new BrotliEncoder(5, 22);
    byte[] in = BrotliTestData.generate(Kind.KV, 20_000, 3);
    byte[] expected = compress(encoder, in);

    byte[] paddedIn = new byte[in.length + 20];
    System.arraycopy(in, 0, paddedIn, 9, in.length);
    byte[] out = new byte[expected.length + 30];
    int n = encoder.compress(paddedIn, 9, in.length, out, 11, expected.length);
    assertEquals(expected.length, n);
    assertArrayEquals(expected, Arrays.copyOfRange(out, 11, 11 + n));

    for (boolean direct : new boolean[] { false, true }) {
      ByteBuffer src =
        direct ? ByteBuffer.allocateDirect(in.length + 4) : ByteBuffer.allocate(in.length + 4);
      src.position(4);
      src.put(in);
      src.position(4);
      ByteBuffer dst = direct
        ? ByteBuffer.allocateDirect(expected.length + 3)
        : ByteBuffer.allocate(expected.length + 3);
      dst.position(3);
      encoder.compress(src, dst);
      assertEquals(src.limit(), src.position());
      assertEquals(dst.limit(), dst.position());
      byte[] got = new byte[expected.length];
      dst.position(3);
      dst.get(got);
      assertArrayEquals(expected, got);
    }
  }

  @Test
  public void testOutputTooSmall() {
    BrotliEncoder encoder = new BrotliEncoder(6, 22);
    byte[] in = BrotliTestData.generate(Kind.TEXT, 10_000, 5);
    int needed = compress(encoder, in).length;
    byte[] out = new byte[needed - 1];
    assertThrows(IllegalArgumentException.class,
      () -> encoder.compress(in, 0, in.length, out, 0, out.length));
    ByteBuffer src = ByteBuffer.wrap(in);
    ByteBuffer dst = ByteBuffer.allocate(needed - 1);
    assertThrows(IllegalArgumentException.class, () -> encoder.compress(src, dst));
    assertEquals(0, src.position());
    assertEquals(0, dst.position());
    // The encoder is still usable
    assertDecodes(in, compress(encoder, in), "after a failure");
  }

  @Test
  public void testBadArguments() {
    assertThrows(IllegalArgumentException.class, () -> new BrotliEncoder(4, 22));
    assertThrows(IllegalArgumentException.class, () -> new BrotliEncoder(7, 22));
    assertThrows(IllegalArgumentException.class, () -> new BrotliEncoder(6, 9));
    assertThrows(IllegalArgumentException.class, () -> new BrotliEncoder(6, 25));
    assertThrows(IllegalArgumentException.class, () -> BrotliEncoder.maxCompressedLength(-1));
    assertThrows(IllegalArgumentException.class,
      () -> BrotliEncoder.maxCompressedLength(BrotliEncoder.MAX_INPUT_LENGTH + 1));
    BrotliEncoder encoder = new BrotliEncoder(6, 22);
    byte[] b = new byte[10];
    assertThrows(NullPointerException.class, () -> encoder.compress(null, 0, 0, b, 0, 10));
    assertThrows(NullPointerException.class, () -> encoder.compress(b, 0, 0, null, 0, 10));
    assertThrows(IndexOutOfBoundsException.class, () -> encoder.compress(b, -1, 1, b, 0, 10));
    assertThrows(IndexOutOfBoundsException.class, () -> encoder.compress(b, 5, 6, b, 0, 10));
    assertThrows(IndexOutOfBoundsException.class, () -> encoder.compress(b, 0, 1, b, 2, 9));
    assertThrows(IndexOutOfBoundsException.class, () -> encoder.compress(b, 0, -1, b, 0, 10));
    assertThrows(IllegalArgumentException.class,
      () -> encoder.compress(ByteBuffer.wrap(b), ByteBuffer.allocate(10).asReadOnlyBuffer()));
    assertEquals(2, BrotliEncoder.maxCompressedLength(0));
    // An empty stream is one byte, whatever the window: a 16-bit window and an empty last
    // meta-block
    assertArrayEquals(new byte[] { 0x06 }, compress(encoder, new byte[0]));
    assertArrayEquals(new byte[] { 0x06 }, compress(new BrotliEncoder(6, 10), new byte[0]));
  }
}
