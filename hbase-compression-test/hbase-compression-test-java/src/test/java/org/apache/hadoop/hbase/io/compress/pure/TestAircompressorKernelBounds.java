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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.function.Supplier;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.DirectBufferScratch;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks the LZ4, LZO, Snappy and Zstandard encoders and decoders in
 * {@code org.apache.hadoop.hbase.io.compress.pure.lib} at the edges of their buffers.
 * <p>
 * The kernels copy in wide moves that may run past the end of the element being copied, relying on
 * room left in the buffers. These tests check that they never write outside the output range they
 * are given and never read outside the input range, for valid and for corrupted input. They also
 * check that the byte array kernels, used for arrays and heap buffers, and the kernels used for
 * direct buffers agree on every input: the encoders produce the same bytes, and the decoders
 * produce the same output or both reject the input. The LZO and Snappy decoders stage direct
 * buffers through arrays for the array kernels, so their direct kernels are checked through
 * decoders with staging off, and staging itself is checked with direct buffers as well.
 * <p>
 * Every call runs twice: once with input and output in the middle of larger arrays or buffers whose
 * other bytes are checked afterwards, and once with both at the very end of their arrays, so that
 * any access past the end fails.
 * <p>
 * All inputs are generated from fixed seeds.
 */
@Tag(SmallTests.TAG)
public class TestAircompressorKernelBounds {

  private static final long SEED = 0x426f756e64735631L;

  private static final int GUARD = 37;
  private static final byte GUARD_BYTE = (byte) 0xA5;
  private static final int CORRUPTION_TRIALS = 600;

  enum Codec {
    LZ4(Lz4Compressor::new, Lz4Decompressor::new, Lz4Decompressor::new),
    LZO(LzoCompressor::new, LzoDecompressor::new, () -> new LzoDecompressor(false)),
    SNAPPY(SnappyCompressor::new, SnappyDecompressor::new, () -> new SnappyDecompressor(false)),
    ZSTD(ZstdCompressor::new, ZstdDecompressor::new, ZstdDecompressor::new);

    final Supplier<Compressor> compressor;
    final Supplier<Decompressor> decompressor;
    /** A decompressor that decodes direct buffers in place, without staging them through arrays. */
    final Supplier<Decompressor> unstagedDecompressor;

    Codec(Supplier<Compressor> compressor, Supplier<Decompressor> decompressor,
      Supplier<Decompressor> unstagedDecompressor) {
      this.compressor = compressor;
      this.decompressor = decompressor;
      this.unstagedDecompressor = unstagedDecompressor;
    }
  }

  enum Memory {
    ARRAY,
    HEAP_BUFFER,
    /** Direct buffers, which the decompressors stage through arrays for the array kernels. */
    DIRECT_BUFFER,
    /** Direct buffers decoded in place by the kernels for any kind of memory. */
    DIRECT_BUFFER_UNSTAGED
  }

  /** What a decode did: the decoded bytes and return value, or a rejection. */
  static final class Outcome {
    final byte[] bytes;
    final int returned;

    Outcome(byte[] bytes, int returned) {
      this.bytes = bytes;
      this.returned = returned;
    }

    static final Outcome REJECTED = new Outcome(null, 0);

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Outcome)) {
        return false;
      }
      Outcome other = (Outcome) o;
      return Arrays.equals(bytes, other.bytes) && returned == other.returned;
    }

    @Override
    public int hashCode() {
      return Objects.hash(Arrays.hashCode(bytes), returned);
    }

    @Override
    public String toString() {
      return bytes == null ? "rejected" : "bytes[" + bytes.length + "] returned " + returned;
    }
  }

  private static final String[] WORDS = { "region", "server", "table", "family", "qualifier",
    "timestamp", "value", "row", "cell", "block", "index", "bloom", "flush", "the", "a" };

  /** Inputs of many sizes and kinds, with literals and matches at every distance and length. */
  private static List<byte[]> inputs() {
    Random rand = new Random(SEED);
    List<byte[]> inputs = new ArrayList<>();
    int[] sizes = { 0, 1, 2, 3, 4, 5, 7, 8, 9, 11, 12, 13, 15, 16, 17, 19, 20, 21, 23, 24, 25, 31,
      32, 33, 47, 48, 49, 63, 64, 65, 66, 67, 68, 69, 100, 255, 256, 257, 1000, 4095, 4096, 4097,
      65535, 65536, 65537, 70000 };
    for (int size : sizes) {
      inputs.add(text(size, rand));
      inputs.add(mixed(size, rand));
      byte[] random = new byte[size];
      rand.nextBytes(random);
      inputs.add(random);
    }
    // Repeated patterns of every short period, and runs of zeros
    for (int period = 1; period <= 20; period++) {
      for (int size : new int[] { 13, 30, 77, 300, 5000 }) {
        byte[] pattern = new byte[period];
        rand.nextBytes(pattern);
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
          data[i] = pattern[i % period];
        }
        inputs.add(data);
      }
    }
    inputs.add(new byte[100000]);
    return inputs;
  }

  private static byte[] text(int size, Random rand) {
    StringBuilder sb = new StringBuilder(size + 16);
    while (sb.length() < size) {
      sb.append(WORDS[rand.nextInt(WORDS.length)]).append(rand.nextInt(4) == 0 ? '\n' : ' ');
      if (rand.nextInt(8) == 0) {
        sb.append(rand.nextInt(100000));
      }
    }
    return Arrays.copyOf(sb.toString().getBytes(StandardCharsets.US_ASCII), size);
  }

  private static byte[] mixed(int size, Random rand) {
    // Literal stretches of random length between copies of earlier data at random distances
    byte[] data = new byte[size];
    int i = 0;
    while (i < size) {
      int n = Math.min(size - i, 1 + rand.nextInt(rand.nextBoolean() ? 20 : 200));
      if (i > 0 && rand.nextBoolean()) {
        int distance = 1 + rand.nextInt(Math.min(i, rand.nextBoolean() ? 16 : 70000));
        for (int j = 0; j < n; j++) {
          data[i + j] = data[i + j - distance];
        }
      } else {
        for (int j = 0; j < n; j++) {
          data[i + j] = (byte) rand.nextInt(rand.nextBoolean() ? 4 : 256);
        }
      }
      i += n;
    }
    return data;
  }

  private static byte[] compress(Codec codec, byte[] data) {
    Compressor compressor = codec.compressor.get();
    byte[] out = new byte[compressor.maxCompressedLength(data.length)];
    int n = compressor.compress(data, 0, data.length, out, 0, out.length);
    return Arrays.copyOf(out, n);
  }

  private static boolean isDocumentedFailure(Codec codec, RuntimeException e) {
    return e instanceof MalformedInputException
      || (codec == Codec.SNAPPY && e.getClass() == IllegalArgumentException.class);
  }

  private static void checkGuards(byte[] array, int from, int to, String what) {
    for (int i = from; i < to; i++) {
      if (array[i] != GUARD_BYTE) {
        throw new AssertionError(what + ": byte " + i + " outside the range was changed");
      }
    }
  }

  private static void checkGuards(ByteBuffer buffer, int from, int to, String what) {
    // Absolute reads are checked against the limit, so read through a duplicate without one
    ByteBuffer whole = buffer.duplicate();
    whole.clear();
    for (int i = from; i < to; i++) {
      if (whole.get(i) != GUARD_BYTE) {
        throw new AssertionError(what + ": byte " + i + " outside the range was changed");
      }
    }
  }

  /**
   * Decodes {@code input} into {@code capacity} bytes of output. With {@code guarded}, input and
   * output sit between guard bytes, which must be unchanged afterwards; otherwise both end their
   * arrays or buffers.
   */
  private static Outcome decode(Codec codec, Memory memory, byte[] input, int capacity,
    boolean guarded, String what) {
    int inStart = guarded ? GUARD : 3;
    int inTail = guarded ? GUARD : 0;
    int outStart = guarded ? GUARD : 5;
    int outTail = guarded ? GUARD : 0;
    Decompressor decompressor = memory == Memory.DIRECT_BUFFER_UNSTAGED
      ? codec.unstagedDecompressor.get()
      : codec.decompressor.get();
    try {
      if (memory == Memory.ARRAY) {
        byte[] in = new byte[inStart + input.length + inTail];
        Arrays.fill(in, GUARD_BYTE);
        System.arraycopy(input, 0, in, inStart, input.length);
        byte[] out = new byte[outStart + capacity + outTail];
        Arrays.fill(out, GUARD_BYTE);
        int n;
        try {
          n = decompressor.decompress(in, inStart, input.length, out, outStart, capacity);
        } finally {
          checkGuards(out, 0, outStart, what + " before the output");
          checkGuards(out, outStart + capacity, out.length, what + " after the output");
        }
        assertTrue(n <= capacity, what + ": returned more than the capacity");
        return new Outcome(Arrays.copyOfRange(out, outStart, outStart + Math.max(n, 0)), n);
      }
      boolean direct = memory != Memory.HEAP_BUFFER;
      ByteBuffer in = direct
        ? ByteBuffer.allocateDirect(inStart + input.length + inTail)
        : ByteBuffer.allocate(inStart + input.length + inTail);
      while (in.hasRemaining()) {
        in.put(GUARD_BYTE);
      }
      in.position(inStart);
      in.put(input);
      in.limit(inStart + input.length);
      in.position(inStart);
      ByteBuffer out = direct
        ? ByteBuffer.allocateDirect(outStart + capacity + outTail)
        : ByteBuffer.allocate(outStart + capacity + outTail);
      while (out.hasRemaining()) {
        out.put(GUARD_BYTE);
      }
      out.limit(outStart + capacity);
      out.position(outStart);
      try {
        decompressor.decompress(in, out);
      } finally {
        checkGuards(out, 0, outStart, what + " before the output");
        checkGuards(out, outStart + capacity, out.capacity(), what + " after the output");
      }
      int n = out.position() - outStart;
      assertTrue(n <= capacity, what + ": wrote more than the capacity");
      byte[] result = new byte[Math.max(n, 0)];
      for (int i = 0; i < result.length; i++) {
        result[i] = out.get(outStart + i);
      }
      return new Outcome(result, n);
    } catch (RuntimeException e) {
      if (!isDocumentedFailure(codec, e)) {
        throw new AssertionError(what + ": unexpected " + e, e);
      }
      return Outcome.REJECTED;
    }
  }

  /** Decodes in every memory kind, guarded and at the ends; all outcomes must agree. */
  private static Outcome decodeEverywhere(Codec codec, byte[] input, int capacity, String what) {
    Outcome first = null;
    for (Memory memory : Memory.values()) {
      if (memory != Memory.ARRAY && capacity == 0) {
        // Decoding into an empty buffer is only defined through the array API
        continue;
      }
      for (boolean guarded : new boolean[] { true, false }) {
        String w = what + " " + memory + (guarded ? " guarded" : " at the ends");
        Outcome outcome = decode(codec, memory, input, capacity, guarded, w);
        if (first == null) {
          first = outcome;
        } else {
          assertEquals(first, outcome, w + ": outcome differs from " + Memory.ARRAY);
        }
      }
    }
    return first;
  }

  /**
   * Compresses {@code data} into exactly {@link Compressor#maxCompressedLength(int)} bytes of
   * output, guarded or at the ends as for {@link #decode}, and returns the compressed bytes.
   */
  private static byte[] compress(Codec codec, Memory memory, byte[] data, boolean guarded,
    String what) {
    int inStart = guarded ? GUARD : 3;
    int inTail = guarded ? GUARD : 0;
    int outStart = guarded ? GUARD : 5;
    int outTail = guarded ? GUARD : 0;
    Compressor compressor = codec.compressor.get();
    int capacity = compressor.maxCompressedLength(data.length);
    if (memory == Memory.ARRAY) {
      byte[] in = new byte[inStart + data.length + inTail];
      Arrays.fill(in, GUARD_BYTE);
      System.arraycopy(data, 0, in, inStart, data.length);
      byte[] out = new byte[outStart + capacity + outTail];
      Arrays.fill(out, GUARD_BYTE);
      int n = compressor.compress(in, inStart, data.length, out, outStart, capacity);
      checkGuards(out, 0, outStart, what + " before the output");
      checkGuards(out, outStart + capacity, out.length, what + " after the output");
      assertTrue(n <= capacity, what + ": returned more than the capacity");
      return Arrays.copyOfRange(out, outStart, outStart + n);
    }
    boolean direct = memory != Memory.HEAP_BUFFER;
    ByteBuffer in = direct
      ? ByteBuffer.allocateDirect(inStart + data.length + inTail)
      : ByteBuffer.allocate(inStart + data.length + inTail);
    while (in.hasRemaining()) {
      in.put(GUARD_BYTE);
    }
    in.position(inStart);
    in.put(data);
    in.limit(inStart + data.length);
    in.position(inStart);
    ByteBuffer out = direct
      ? ByteBuffer.allocateDirect(outStart + capacity + outTail)
      : ByteBuffer.allocate(outStart + capacity + outTail);
    while (out.hasRemaining()) {
      out.put(GUARD_BYTE);
    }
    out.limit(outStart + capacity);
    out.position(outStart);
    compressor.compress(in, out);
    checkGuards(out, 0, outStart, what + " before the output");
    checkGuards(out, outStart + capacity, out.capacity(), what + " after the output");
    byte[] result = new byte[out.position() - outStart];
    for (int i = 0; i < result.length; i++) {
      result[i] = out.get(outStart + i);
    }
    return result;
  }

  @Test
  public void testCompressorsStayInRangeAndAgree() {
    for (Codec codec : Codec.values()) {
      for (byte[] data : inputs()) {
        byte[] first = null;
        for (Memory memory : Memory.values()) {
          for (boolean guarded : new boolean[] { true, false }) {
            String what = codec + " compress size " + data.length + " " + memory
              + (guarded ? " guarded" : " at the ends");
            byte[] compressed = compress(codec, memory, data, guarded, what);
            if (first == null) {
              first = compressed;
              assertArrayEquals(data, decodeEverywhere(codec, compressed, data.length, what).bytes,
                what + " round trip");
            } else {
              assertArrayEquals(first, compressed, what + ": output differs from " + Memory.ARRAY);
            }
          }
        }
      }
    }
  }

  @Test
  public void testValidInputAtEveryCapacity() {
    for (Codec codec : Codec.values()) {
      for (byte[] data : inputs()) {
        byte[] compressed = compress(codec, data);
        // Exact output space, a little more, and much more
        for (int extra : new int[] { 0, 1, 3, 7, 8, 9, 15, 16, 17, 31, 64, 1000 }) {
          String what = codec + " size " + data.length + " capacity +" + extra;
          Outcome outcome = decodeEverywhere(codec, compressed, data.length + extra, what);
          assertArrayEquals(data, outcome.bytes, what);
        }
      }
    }
  }

  @Test
  public void testTooLittleOutput() {
    for (Codec codec : Codec.values()) {
      for (byte[] data : inputs()) {
        if (data.length == 0 || data.length > 5000) {
          continue;
        }
        byte[] compressed = compress(codec, data);
        for (int shortBy : new int[] { 1, 2, 5, 8, 13, 16, 17 }) {
          int capacity = data.length - shortBy;
          if (capacity < 0) {
            continue;
          }
          String what = codec + " size " + data.length + " capacity -" + shortBy;
          Outcome outcome = decodeEverywhere(codec, compressed, capacity, what);
          assertTrue(
            outcome.bytes == null || outcome.bytes.length < data.length || outcome.returned < 0,
            what);
        }
      }
    }
  }

  @Test
  public void testTruncatedAndCorruptedInput() {
    Random rand = new Random(SEED + 1);
    for (Codec codec : Codec.values()) {
      for (byte[] data : inputs()) {
        if (data.length < 8 || data.length > 5000) {
          continue;
        }
        byte[] compressed = compress(codec, data);
        for (int length = 0; length < compressed.length; length += 1 + length / 16) {
          decodeEverywhere(codec, Arrays.copyOf(compressed, length), data.length,
            codec + " size " + data.length + " truncated to " + length);
        }
        for (int trial = 0; trial < CORRUPTION_TRIALS / 10; trial++) {
          byte[] corrupt = compressed.clone();
          int changes = 1 + rand.nextInt(3);
          for (int i = 0; i < changes; i++) {
            corrupt[rand.nextInt(corrupt.length)] = (byte) rand.nextInt(256);
          }
          int capacity = data.length + (rand.nextBoolean() ? 0 : rand.nextInt(40));
          decodeEverywhere(codec, corrupt, capacity,
            codec + " size " + data.length + " corruption trial " + trial);
        }
      }
    }
  }

  /**
   * One decompressor reused for direct buffers of growing and shrinking sizes, with heap buffers
   * and malformed input between them, decodes each input as a fresh decoder of arrays does: nothing
   * left in the staging arrays by one call shows in the output of a later one. A buffer too large
   * to stage is decoded in place.
   */
  @Test
  public void testStagingReuse() {
    Random rand = new Random(SEED + 3);
    List<byte[]> inputs = inputs();
    for (Codec codec : new Codec[] { Codec.LZO, Codec.SNAPPY }) {
      Decompressor reused = codec.decompressor.get();
      for (int trial = 0; trial < 300; trial++) {
        byte[] data = inputs.get(rand.nextInt(inputs.size()));
        if (data.length == 0) {
          continue;
        }
        byte[] compressed = compress(codec, data);
        if (rand.nextInt(3) == 0) {
          compressed[rand.nextInt(compressed.length)] = (byte) rand.nextInt(256);
        }
        int capacity = data.length + rand.nextInt(40);
        String what = codec + " reuse trial " + trial + " size " + data.length;
        Outcome expected = decode(codec, Memory.ARRAY, compressed, capacity, true, what);
        boolean direct = rand.nextInt(4) != 0;
        assertEquals(expected, decodeWith(codec, reused, direct, compressed, capacity, what),
          what + (direct ? " direct" : " heap"));
      }
      // Output space past the staging limit: decoded in place, with the same result
      byte[] data = inputs.get(inputs.size() - 1);
      int capacity = DirectBufferScratch.MAX_LENGTH + 1;
      String what = codec + " output past the staging limit";
      byte[] compressed = compress(codec, data);
      assertEquals(decode(codec, Memory.ARRAY, compressed, capacity, true, what),
        decodeWith(codec, reused, true, compressed, capacity, what), what);
    }
  }

  /** Decodes with the given decompressor between guard bytes in buffers, as {@link #decode}. */
  private static Outcome decodeWith(Codec codec, Decompressor decompressor, boolean direct,
    byte[] input, int capacity, String what) {
    ByteBuffer in = direct
      ? ByteBuffer.allocateDirect(GUARD + input.length + GUARD)
      : ByteBuffer.allocate(GUARD + input.length + GUARD);
    while (in.hasRemaining()) {
      in.put(GUARD_BYTE);
    }
    in.position(GUARD);
    in.put(input);
    in.limit(GUARD + input.length);
    in.position(GUARD);
    ByteBuffer out = direct
      ? ByteBuffer.allocateDirect(GUARD + capacity + GUARD)
      : ByteBuffer.allocate(GUARD + capacity + GUARD);
    while (out.hasRemaining()) {
      out.put(GUARD_BYTE);
    }
    out.limit(GUARD + capacity);
    out.position(GUARD);
    try {
      try {
        decompressor.decompress(in, out);
      } finally {
        checkGuards(out, 0, GUARD, what + " before the output");
        checkGuards(out, GUARD + capacity, out.capacity(), what + " after the output");
      }
    } catch (RuntimeException e) {
      if (!isDocumentedFailure(codec, e)) {
        throw new AssertionError(what + ": unexpected " + e, e);
      }
      return Outcome.REJECTED;
    }
    int n = out.position() - GUARD;
    byte[] result = new byte[Math.max(n, 0)];
    for (int i = 0; i < result.length; i++) {
      result[i] = out.get(GUARD + i);
    }
    return new Outcome(result, n);
  }

  @Test
  public void testRandomInput() {
    // Arbitrary bytes, most of which are not valid
    Random rand = new Random(SEED + 2);
    for (Codec codec : Codec.values()) {
      for (int trial = 0; trial < CORRUPTION_TRIALS; trial++) {
        byte[] input = new byte[1 + rand.nextInt(rand.nextBoolean() ? 24 : 300)];
        rand.nextBytes(input);
        if (codec == Codec.SNAPPY && rand.nextBoolean()) {
          // A small recorded length, so that decoding gets past the header more often
          input[0] = (byte) rand.nextInt(128);
        }
        if (codec == Codec.ZSTD && input.length > 6 && rand.nextBoolean()) {
          // The magic number and a single segment frame header, so that decoding gets past them
          input[0] = (byte) 0x28;
          input[1] = (byte) 0xB5;
          input[2] = (byte) 0x2F;
          input[3] = (byte) 0xFD;
          input[4] = (byte) 0x20;
        }
        decodeEverywhere(codec, input, rand.nextInt(200), codec + " random trial " + trial);
      }
    }
  }
}
