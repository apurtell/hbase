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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.Arrays;
import java.util.Random;
import java.util.TreeSet;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Differential round trip of the Snappy, LZ4 and LZO array compressors, at the tier the test runs
 * at (the build runs the module at every tier).
 * <p>
 * Each input is compressed from a slice of a larger array, at a non-zero offset, into a slice of a
 * larger output array whose length is exactly the maximum compressed length, one byte more, and one
 * byte less, with canary bytes on both sides of both slices. With room for the maximum the output
 * must be the same bytes as upstream aircompressor produces, must leave every canary intact, and
 * must decode to the input with the Java decompressor and, where its native library loads, the
 * reference implementation (snappy-java, lz4-java). With one byte less than the maximum the
 * compressor must refuse the call and write nothing.
 * <p>
 * Inputs: every length from 0 to 70; every length within two bytes of the margins of each
 * compressor (the input and output margins of its fast paths, the boundaries of its literal and
 * match length encodings) and of the boundaries of its hash table sizes and of the 64 KB Snappy
 * block; and random lengths, over several kinds of data, from fixed seeds.
 */
@Tag(SmallTests.TAG)
public class TestCompressorRoundTrip {

  private static final long SEED = 0x52745472697031L;
  private static final byte CANARY = (byte) 0xA5;
  private static final int SLACK = 24;

  /**
   * snappy-java and lz4-java bundle native libraries for these platforms, so the reference decoders
   * must load here; elsewhere they are used when they load.
   */
  private static final boolean REFERENCE_EXPECTED =
    System.getProperty("os.name", "").matches("(?i)(linux|mac os x).*")
      && System.getProperty("os.arch", "").matches("amd64|x86_64|aarch64");

  /** The decoder of a reference implementation. */
  interface Reference {
    /** Decodes {@code len} bytes into {@code out}, which has room for {@code expected} bytes. */
    int decompress(byte[] in, int off, int len, byte[] out, int outOff, int expected)
      throws Exception;
  }

  enum Codec {
    SNAPPY {
      @Override
      Compressor compressor() {
        return new SnappyCompressor();
      }

      @Override
      io.airlift.compress.Compressor upstream() {
        return new io.airlift.compress.snappy.SnappyCompressor();
      }

      @Override
      Decompressor decompressor() {
        return new SnappyDecompressor();
      }

      @Override
      Reference reference() {
        try {
          org.xerial.snappy.Snappy.maxCompressedLength(1);
        } catch (Throwable t) {
          return null;
        }
        return (in, off, len, out, outOff, expected) -> org.xerial.snappy.Snappy.uncompress(in, off,
          len, out, outOff);
      }

      @Override
      int[] margins() {
        // input margins of the search loop (15, 16, 17), literal tag forms (60, 256),
        // copy forms (12, 64, 68), table sizes from 256 to 16384 entries, block size
        return new int[] { 15, 16, 17, 32, 60, 61, 64, 68, 256, 257, 4096, 8192, 16384, 32768,
          65536, 65536 + 16, 2 * 65536, 3 * 65536 + 100 };
      }
    },
    LZ4 {
      @Override
      Compressor compressor() {
        return new Lz4Compressor();
      }

      @Override
      io.airlift.compress.Compressor upstream() {
        return new io.airlift.compress.lz4.Lz4Compressor();
      }

      @Override
      Decompressor decompressor() {
        return new Lz4Decompressor();
      }

      @Override
      Reference reference() {
        net.jpountz.lz4.LZ4FastDecompressor d;
        try {
          d = net.jpountz.lz4.LZ4Factory.nativeInstance().fastDecompressor();
        } catch (Throwable t) {
          return null;
        }
        // the block format does not record the decompressed length, so this decoder is told it
        // and returns the number of compressed bytes it read
        return (in, off, len, out, outOff, expected) -> {
          int read = d.decompress(in, off, out, outOff, expected);
          assertEquals(len, read, "compressed bytes read by the reference");
          return expected;
        };
      }

      @Override
      int[] margins() {
        // shortest input with a match (13), match find limit (12), last literals (5), run and match
        // length nibbles (15) and their extension bytes (255, 510), table sizes from 16 to 4096
        // entries, the 64 KB distance limit and the liblz4 64 KB limit
        return new int[] { 5, 12, 13, 15, 19, 20, 32, 255 + 15, 510 + 15, 4096, 65535, 65536, 65547,
          70000, 140000 };
      }
    },
    LZO {
      @Override
      Compressor compressor() {
        return new LzoCompressor();
      }

      @Override
      io.airlift.compress.Compressor upstream() {
        return new io.airlift.compress.lzo.LzoCompressor();
      }

      @Override
      Decompressor decompressor() {
        return new LzoDecompressor();
      }

      @Override
      Reference reference() {
        // no reference implementation is on the test classpath
        return null;
      }

      @Override
      int[] margins() {
        // literal encodings (3, 4, 18, 238), match encodings (8, 33, 34, 2048, 16384), table sizes,
        // the 48 KB distance limit
        return new int[] { 3, 4, 12, 13, 18, 19, 33, 34, 238, 2048, 4096, 16384, 0xBFFF, 65536,
          100000 };
      }
    };

    abstract Compressor compressor();

    abstract io.airlift.compress.Compressor upstream();

    abstract Decompressor decompressor();

    /** The reference decoder, or null where there is none or its native library does not load. */
    abstract Reference reference();

    abstract int[] margins();
  }

  @Test
  public void testSnappy() throws Exception {
    run(Codec.SNAPPY);
  }

  @Test
  public void testLz4() throws Exception {
    run(Codec.LZ4);
  }

  @Test
  public void testLzo() throws Exception {
    run(Codec.LZO);
  }

  private static void run(Codec codec) throws Exception {
    Random rand = new Random(SEED + codec.ordinal());
    TreeSet<Integer> lengths = new TreeSet<>();
    for (int n = 0; n <= 70; n++) {
      lengths.add(n);
    }
    for (int m : codec.margins()) {
      for (int d = -2; d <= 2; d++) {
        if (m + d >= 0) {
          lengths.add(m + d);
        }
      }
    }
    for (int i = 0; i < 30; i++) {
      lengths.add(rand.nextInt(20000));
    }
    Compressor compressor = codec.compressor();
    io.airlift.compress.Compressor upstream = codec.upstream();
    Decompressor decompressor = codec.decompressor();
    Reference reference = codec.reference();
    if (codec != Codec.LZO && REFERENCE_EXPECTED) {
      assertNotNull(reference,
        codec + ": the reference library bundles a native library for "
          + System.getProperty("os.name") + " " + System.getProperty("os.arch")
          + " but it did not load");
    }
    for (int length : lengths) {
      for (Kind kind : Kind.values()) {
        byte[] data = kind.generate(rand, length);
        int inOff = 1 + rand.nextInt(SLACK - 1);
        byte[] in = new byte[inOff + length + SLACK];
        Arrays.fill(in, CANARY);
        System.arraycopy(data, 0, in, inOff, length);
        check(codec, compressor, upstream, decompressor, reference, in, inOff, length, rand,
          codec + " " + kind + " length " + length);
      }
    }
  }

  private static void check(Codec codec, Compressor compressor, io.airlift.compress.Compressor up,
    Decompressor decompressor, Reference reference, byte[] in, int inOff, int length, Random rand,
    String what) throws Exception {
    byte[] inCopy = in.clone();
    int max = compressor.maxCompressedLength(length);
    assertEquals(up.maxCompressedLength(length), max, what);
    byte[] expected = new byte[max];
    int expectedLength = up.compress(in, inOff, length, expected, 0, max);

    for (int room : new int[] { max, max + 1 }) {
      int outOff = 1 + rand.nextInt(SLACK - 1);
      byte[] out = new byte[outOff + room + SLACK];
      Arrays.fill(out, CANARY);
      int n = compressor.compress(in, inOff, length, out, outOff, room);
      assertArrayEquals(inCopy, in, what + ": input changed");
      assertCanaries(out, outOff, outOff + room, what + " room " + room);
      assertEquals(expectedLength, n, what + " room " + room + ": compressed length");
      assertArrayEquals(Arrays.copyOf(expected, expectedLength),
        Arrays.copyOfRange(out, outOff, outOff + n), what + " room " + room + ": bytes");
      if (room == max) {
        verifyDecodes(decompressor, reference, out, outOff, n, in, inOff, length, rand, what);
      }
    }

    if (max > 0) {
      int outOff = 1 + rand.nextInt(SLACK - 1);
      byte[] out = new byte[outOff + max - 1 + SLACK];
      Arrays.fill(out, CANARY);
      assertThrows(IllegalArgumentException.class,
        () -> compressor.compress(in, inOff, length, out, outOff, max - 1), what + " room max-1");
      assertCanaries(out, outOff, outOff, what + " room max-1");
    }
  }

  private static void verifyDecodes(Decompressor decompressor, Reference reference,
    byte[] compressed, int off, int len, byte[] in, int inOff, int length, Random rand, String what)
    throws Exception {
    byte[] want = Arrays.copyOfRange(in, inOff, inOff + length);
    int outOff = rand.nextInt(SLACK);
    byte[] out = new byte[outOff + length + SLACK];
    Arrays.fill(out, CANARY);
    int n = decompressor.decompress(compressed, off, len, out, outOff, length);
    assertEquals(length, n, what + ": Java decoded length");
    assertArrayEquals(want, Arrays.copyOfRange(out, outOff, outOff + n), what + ": Java decode");
    if (reference != null && length > 0) {
      byte[] ref = new byte[outOff + length + SLACK];
      int r;
      try {
        r = reference.decompress(compressed, off, len, ref, outOff, length);
      } catch (Exception e) {
        fail(what + ": reference rejected the stream: " + e);
        return;
      }
      assertEquals(length, r, what + ": reference decoded length");
      assertArrayEquals(want, Arrays.copyOfRange(ref, outOff, outOff + length),
        what + ": reference decode");
    }
  }

  /**
   * Asserts that no byte of {@code out} outside {@code [from, to)} changed. The compressors may
   * write past the end of the compressed bytes within the room they are given, never outside it.
   */
  private static void assertCanaries(byte[] out, int from, int to, String what) {
    for (int i = 0; i < from; i++) {
      assertEquals(CANARY, out[i], what + ": byte before the output changed at " + i);
    }
    for (int i = to; i < out.length; i++) {
      assertEquals(CANARY, out[i], what + ": byte past the output room changed at " + (i - to));
    }
  }

  /** Kinds of data, from incompressible to highly repetitive. */
  enum Kind {
    RANDOM {
      @Override
      void fill(Random rand, byte[] b) {
        rand.nextBytes(b);
      }
    },
    ZEROS {
      @Override
      void fill(Random rand, byte[] b) {
      }
    },
    SMALL_ALPHABET {
      @Override
      void fill(Random rand, byte[] b) {
        for (int i = 0; i < b.length; i++) {
          b[i] = (byte) ('a' + rand.nextInt(3));
        }
      }
    },
    PERIODIC {
      @Override
      void fill(Random rand, byte[] b) {
        int period = 1 + rand.nextInt(13);
        for (int i = 0; i < b.length; i++) {
          b[i] = (byte) (i % period);
        }
      }
    },
    /** Short random runs and copies from up to 70000 bytes back, like keys and values. */
    MIXED {
      @Override
      void fill(Random rand, byte[] b) {
        int i = 0;
        while (i < b.length) {
          int n = Math.min(b.length - i, 1 + rand.nextInt(rand.nextBoolean() ? 8 : 80));
          if (i < 4 || rand.nextInt(3) == 0) {
            for (int k = 0; k < n; k++) {
              b[i + k] = (byte) rand.nextInt();
            }
          } else {
            int from = Math.max(0, i - 1 - rand.nextInt(Math.min(i, 70000)));
            for (int k = 0; k < n; k++) {
              b[i + k] = b[from + k];
            }
          }
          i += n;
        }
      }
    };

    abstract void fill(Random rand, byte[] b);

    byte[] generate(Random rand, int length) {
      byte[] b = new byte[length];
      fill(rand, b);
      return b;
    }
  }
}
