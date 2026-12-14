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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.BlockCompressorStream;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * The compressor streams of the Snappy, LZ4 and LZO codecs write the same bytes as Hadoop's
 * {@link BlockCompressorStream} with the same buffer size and compression overhead, and the block
 * format stream of the Zstandard codec the same bytes as {@link ZstdBlockCompressorStream}, for
 * every sequence of writes, flushes, finishes and resets, and their output decodes to the input.
 * <p>
 * The write sequences are generated from fixed seeds and cover single byte writes, writes that fill
 * a block exactly, writes one byte over and under the largest block, and writes several blocks
 * long, at buffer sizes from the default down to a size whose largest block is a few bytes.
 */
@Tag(SmallTests.TAG)
public class TestBlockCompressorStreams {

  private static final long SEED = 0x426c6b5374726d31L;
  private static final int TRIALS = 40;

  enum Codec {
    SNAPPY(SnappyCodec::new, SnappyCodec.SNAPPY_BUFFER_SIZE_KEY),
    LZ4(Lz4Codec::new, Lz4Codec.LZ4_BUFFER_SIZE_KEY),
    LZO(LzoCodec::new, LzoCodec.LZO_BUFFER_SIZE_KEY),
    ZSTD(ZstdCodec::new, ZstdCodec.ZSTD_BUFFER_SIZE_KEY);

    final Supplier<CompressionCodec> codec;
    final String bufferSizeKey;

    Codec(Supplier<CompressionCodec> codec, String bufferSizeKey) {
      this.codec = codec;
      this.bufferSizeKey = bufferSizeKey;
    }

    /** The codec with the given buffer size, or its default when the size is 0. */
    CompressionCodec create(int bufferSize) {
      CompressionCodec c = codec.get();
      Configuration conf = new Configuration();
      if (bufferSize > 0) {
        conf.setInt(bufferSizeKey, bufferSize);
      }
      ((Configurable) c).setConf(conf);
      return c;
    }

    /** The stream whose bytes the codec's stream must write. */
    OutputStream expected(OutputStream out, Compressor compressor, int bufferSize) {
      int overhead = CompressionUtil.compressionOverhead(bufferSize);
      return this == ZSTD
        ? new ZstdBlockCompressorStream(out, compressor, bufferSize, overhead)
        : new BlockCompressorStream(out, compressor, bufferSize, overhead);
    }
  }

  /** 0 is the codec's default (256 KB for Snappy, LZ4 and Zstandard, 64 KB for LZO). */
  private static final int[] BUFFER_SIZES = { 0, 65536, 4096, 1000, 257, 64 };

  /** One step of a write sequence. */
  interface Step {
    void apply(OutputStream os) throws IOException;
  }

  @Test
  public void testSameBytesAsBlockCompressorStream() throws IOException {
    Random rand = new Random(SEED);
    for (Codec codec : Codec.values()) {
      for (int bufferSize : BUFFER_SIZES) {
        CompressionCodec c = codec.create(bufferSize);
        int effective = bufferSize > 0 ? bufferSize : defaultBufferSize(c);
        int maxInput = effective - CompressionUtil.compressionOverhead(effective);
        for (int trial = 0; trial < TRIALS; trial++) {
          byte[] data = data(rand, 3 * Math.max(maxInput, 64) + rand.nextInt(1000));
          // Odd trials also finish and reset mid-stream, which can write an empty block; Hadoop's
          // block decompressor does not read past one, so only even trials are decoded
          check(codec, c, effective, data, sequence(rand, data, maxInput, trial), trial % 2 == 0,
            codec + " buffer " + effective + " trial " + trial);
        }
      }
    }
  }

  /**
   * The stream's buffer starts empty and grows only to the power of two above what the pending
   * input needs.
   */
  @Test
  public void testBufferIsSizedToInput() throws IOException {
    for (Codec codec : Codec.values()) {
      CompressionCodec c = codec.create(0);
      int bufferSize = defaultBufferSize(c);
      Compressor compressor = c.createCompressor();
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      CompressionOutputStream os = c.createOutputStream(out, compressor);
      assertTrue(os instanceof BlockCompressorStreams.SizedBlockCompressorStream, codec.name());
      byte[] data = "a small cell block, a small cell block".getBytes(StandardCharsets.UTF_8);
      os.write(data);
      os.close();
      int bufferLength = ((BlockCompressorStreams.SizedBlockCompressorStream) os).bufferLength();
      int needed = ((HadoopCompressor<?>) compressor).maxCompressedLength(data.length);
      assertEquals(Math.min(bufferSize, CompressionUtil.roundInt2(needed)), bufferLength,
        codec.name());
      assertTrue(bufferLength <= 2 * needed, codec.name());
    }
  }

  /**
   * One stream, reset before each block as an HFile writer resets it, over blocks growing by 64
   * bytes from 1 KB to 64 KB, allocates its buffer at most once for each power of two from 2 KB up
   * to the buffer size, never holds more than the buffer size, and writes the same bytes as
   * {@link BlockCompressorStream} for every block.
   */
  @Test
  public void testBufferGrowsByPowersOfTwo() throws IOException {
    byte[] src = data(new Random(SEED + 1), 70000);
    for (Codec codec : Codec.values()) {
      CompressionCodec c = codec.create(0);
      int bufferSize = defaultBufferSize(c);
      ByteArrayOutputStream expectedOut = new ByteArrayOutputStream();
      CompressionOutputStream expected = new BlockCompressorStream(expectedOut,
        c.createCompressor(), bufferSize, CompressionUtil.compressionOverhead(bufferSize));
      ByteArrayOutputStream actualOut = new ByteArrayOutputStream();
      BlockCompressorStreams.SizedBlockCompressorStream actual =
        (BlockCompressorStreams.SizedBlockCompressorStream) c.createOutputStream(actualOut,
          c.createCompressor());
      int maxAllocations = 1;
      for (int len = 2048; len < bufferSize; len <<= 1) {
        maxAllocations++;
      }
      int allocations = 0;
      int last = actual.bufferLength();
      StringBuilder lengths = new StringBuilder();
      boolean powersOfTwo = true;
      for (int size = 1024; size <= 65536; size += 64) {
        for (CompressionOutputStream os : new CompressionOutputStream[] { expected, actual }) {
          os.resetState();
          os.write(src, 0, size);
          os.finish();
        }
        String what = codec + " block " + size;
        assertArrayEquals(expectedOut.toByteArray(), actualOut.toByteArray(), what);
        int now = actual.bufferLength();
        assertTrue(now <= bufferSize, what + ": buffer " + now);
        if (now != last) {
          allocations++;
          powersOfTwo &= now == bufferSize || Integer.bitCount(now) == 1;
          lengths.append(' ').append(now);
          last = now;
        }
      }
      assertTrue(allocations <= maxAllocations, codec + ": " + allocations
        + " allocations, more than " + maxAllocations + ", last length " + last);
      assertTrue(powersOfTwo, codec + ": buffer lengths" + lengths);
    }
  }

  /**
   * A compressed chunk longer than the buffer size comes back from the compressor in pieces of the
   * buffer size, each written as a chunk of its own, with the same bytes as
   * {@link BlockCompressorStream} writes. That happens when the compressor already holds input when
   * the stream is created, or when the stream is built with a smaller compression overhead than the
   * codecs use.
   */
  @Test
  public void testChunkLongerThanBufferWrittenInPieces() throws IOException {
    Random rand = new Random(SEED + 2);
    for (Codec codec : Codec.values()) {
      for (int bufferSize : new int[] { 64, 257, 1000, 4096, 65536 }) {
        CompressionCodec c = codec.create(bufferSize);
        int codecOverhead = CompressionUtil.compressionOverhead(bufferSize);
        byte[] random = new byte[8 * bufferSize];
        rand.nextBytes(random);
        // A compressor that already holds input
        for (int pending : new int[] { bufferSize, 3 * bufferSize + 7 }) {
          HadoopCompressor<?> e = (HadoopCompressor<?>) c.createCompressor();
          HadoopCompressor<?> a = (HadoopCompressor<?>) c.createCompressor();
          e.setInput(random, 0, pending);
          a.setInput(random, 0, pending);
          assertTrue(a.maxCompressedLengthOfPendingInput() > bufferSize);
          ByteArrayOutputStream expectedOut = new ByteArrayOutputStream();
          ByteArrayOutputStream actualOut = new ByteArrayOutputStream();
          List<Step> steps = new ArrayList<>();
          steps.add(os -> os.write(random, pending, 10));
          steps.add(os -> os.write(random, pending + 10, bufferSize));
          steps.add(OutputStream::close);
          assertPieces(new BlockCompressorStream(expectedOut, e, bufferSize, codecOverhead),
            expectedOut, c.createOutputStream(actualOut, a), actualOut, steps, bufferSize,
            codec + " buffer " + bufferSize + " pending " + pending);
        }
        // A smaller overhead
        for (int overhead : new int[] { 0, -1, -bufferSize / 2 }) {
          int maxInput = bufferSize - overhead;
          ByteArrayOutputStream expectedOut = new ByteArrayOutputStream();
          ByteArrayOutputStream actualOut = new ByteArrayOutputStream();
          List<Step> steps = new ArrayList<>();
          steps.add(os -> os.write(random, 0, maxInput));
          steps.add(os -> os.write(random[maxInput]));
          steps.add(os -> os.write(random, 1, 2 * maxInput + 1));
          steps.add(os -> ((CompressionOutputStream) os).finish());
          steps.add(os -> ((CompressionOutputStream) os).resetState());
          steps.add(os -> os.write(random, 5, maxInput - 1));
          steps.add(OutputStream::close);
          assertPieces(
            new BlockCompressorStream(expectedOut, c.createCompressor(), bufferSize, overhead),
            expectedOut,
            new BlockCompressorStreams.SizedBlockCompressorStream(actualOut,
              (HadoopCompressor<?>) c.createCompressor(), bufferSize, overhead),
            actualOut, steps, bufferSize,
            codec + " buffer " + bufferSize + " overhead " + overhead);
        }
      }
    }
  }

  /**
   * Applies the steps to both streams, checking the output after each, and checks that the first
   * chunk of the first block was a piece of the buffer size.
   */
  private static void assertPieces(CompressionOutputStream expected,
    ByteArrayOutputStream expectedOut, CompressionOutputStream actual,
    ByteArrayOutputStream actualOut, List<Step> steps, int bufferSize, String what)
    throws IOException {
    for (Step s : steps) {
      s.apply(expected);
      s.apply(actual);
      assertArrayEquals(expectedOut.toByteArray(), actualOut.toByteArray(), what);
    }
    byte[] b = actualOut.toByteArray();
    int firstChunk = (b[4] & 0xff) << 24 | (b[5] & 0xff) << 16 | (b[6] & 0xff) << 8 | (b[7] & 0xff);
    assertEquals(bufferSize, firstChunk, what);
    assertEquals(bufferSize,
      ((BlockCompressorStreams.SizedBlockCompressorStream) actual).bufferLength(), what);
  }

  /**
   * The stream writes each length in one call with the bytes that follow it, or alone in one call,
   * never a byte at a time: a block of one chunk takes two writes to the output.
   */
  @Test
  public void testLengthsAreWrittenWhole() throws IOException {
    for (Codec codec : Codec.values()) {
      CompressionCodec c = codec.create(0);
      int[] writes = new int[1];
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      OutputStream out = new OutputStream() {
        @Override
        public void write(int b) {
          throw new AssertionError(codec + ": a single byte write");
        }

        @Override
        public void write(byte[] b, int off, int len) {
          writes[0]++;
          bytes.write(b, off, len);
        }
      };
      CompressionOutputStream os = c.createOutputStream(out, c.createCompressor());
      byte[] data = "a WAL value, a WAL value, a WAL value".getBytes(StandardCharsets.UTF_8);
      for (int i = 0; i < 3; i++) {
        os.write(data);
        os.finish();
        os.resetState();
      }
      assertEquals(6, writes[0], codec.name());
      CompressionInputStream in =
        c.createInputStream(new ByteArrayInputStream(bytes.toByteArray()));
      byte[] back = new byte[data.length];
      IOUtils.readFully(in, back, 0, back.length);
      assertArrayEquals(data, back, codec.name());
    }
  }

  /**
   * The Zstandard stream splits a write longer than its largest write as
   * {@link ZstdBlockCompressorStream} does, here with a largest write of a few blocks.
   */
  @Test
  public void testZstdLargestWrite() throws IOException {
    Random rand = new Random(SEED + 1);
    CompressionCodec c = Codec.ZSTD.create(4096);
    int overhead = CompressionUtil.compressionOverhead(4096);
    for (int maxWrite : new int[] { 1, 1000, 4096 - overhead, 4096 - overhead + 1, 10_000 }) {
      ByteArrayOutputStream expectedOut = new ByteArrayOutputStream();
      ByteArrayOutputStream actualOut = new ByteArrayOutputStream();
      try (
        OutputStream expected = new ZstdBlockCompressorStream(expectedOut, c.createCompressor(),
          4096, overhead, maxWrite);
        OutputStream actual = new BlockCompressorStreams.SizedBlockCompressorStream(actualOut,
          (HadoopCompressor<?>) c.createCompressor(), 4096, overhead, maxWrite)) {
        for (int len : new int[] { 1, maxWrite, maxWrite + 1, 3 * maxWrite + 7, 25_000 }) {
          byte[] data = data(rand, len);
          expected.write(data, 0, len);
          actual.write(data, 0, len);
          assertArrayEquals(expectedOut.toByteArray(), actualOut.toByteArray(),
            "largest write " + maxWrite + " write " + len);
        }
      }
      assertArrayEquals(expectedOut.toByteArray(), actualOut.toByteArray(),
        "largest write " + maxWrite);
    }
  }

  /** A compressor that is not one of these codecs' gets Hadoop's stream. */
  @Test
  public void testOtherCompressorGetsHadoopStream() {
    Compressor other = new org.apache.hadoop.io.compress.zlib.BuiltInZlibDeflater();
    CompressionOutputStream os =
      BlockCompressorStreams.create(new ByteArrayOutputStream(), other, 4096);
    assertEquals(BlockCompressorStream.class, os.getClass());
  }

  /**
   * A buffer size whose largest block holds no input is refused when the stream is created, with a
   * message that names the size and the smallest size that works, and that smallest size works.
   */
  @Test
  public void testBufferTooSmallForABlockIsRefused() throws IOException {
    int smallest = 39;
    assertEquals(1, smallest - CompressionUtil.compressionOverhead(smallest));
    assertEquals(0, smallest - 1 - CompressionUtil.compressionOverhead(smallest - 1));
    for (Codec codec : Codec.values()) {
      Compressor compressor = codec.create(0).createCompressor();
      for (int bufferSize : new int[] { Integer.MIN_VALUE, -1, 0, 1, 2, 37, 38 }) {
        if (codec == Codec.ZSTD && bufferSize <= 0) {
          // The Zstandard codec reads a size that is not positive as its default
          continue;
        }
        CompressionCodec c = codec.codec.get();
        Configuration conf = new Configuration();
        conf.setInt(codec.bufferSizeKey, bufferSize);
        ((Configurable) c).setConf(conf);
        String what = codec + " buffer " + bufferSize;
        assertRefused(() -> c.createOutputStream(new ByteArrayOutputStream()), bufferSize, smallest,
          what);
        assertRefused(() -> c.createOutputStream(new ByteArrayOutputStream(), compressor),
          bufferSize, smallest, what + " with a compressor");
      }
      CompressionCodec c = codec.create(smallest);
      byte[] data = data(new Random(SEED), 300);
      Step[] steps =
        { os -> os.write(data, 0, 100), os -> os.write(data[100]), os -> os.write(data, 101, 199) };
      check(codec, c, smallest, data, steps, true, codec + " buffer " + smallest);
    }
  }

  private static void assertRefused(Executable create, int bufferSize, int smallest, String what) {
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, create, what);
    assertTrue(e.getMessage().contains(String.valueOf(bufferSize)), what + ": " + e);
    assertTrue(e.getMessage().contains(String.valueOf(smallest)), what + ": " + e);
  }

  /** The stream itself refuses a buffer size and overhead that leave a block no input. */
  @Test
  public void testStreamRefusesOverheadThatLeavesNoInput() {
    HadoopCompressor<?> compressor = (HadoopCompressor<?>) Codec.LZ4.create(0).createCompressor();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int[][] refused = { { 100, 100 }, { 100, 101 }, { 1, 1 }, { 0, -1 }, { -5, -10 },
      { Integer.MAX_VALUE, -1 }, { Integer.MIN_VALUE, Integer.MAX_VALUE } };
    for (int[] r : refused) {
      IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> new BlockCompressorStreams.SizedBlockCompressorStream(out, compressor, r[0], r[1]),
        r[0] + " " + r[1]);
      assertTrue(e.getMessage().contains(String.valueOf(r[0])), e.toString());
    }
    // One byte of input per block, or more than the buffer size
    new BlockCompressorStreams.SizedBlockCompressorStream(out, compressor, 100, 99);
    new BlockCompressorStreams.SizedBlockCompressorStream(out, compressor, 1, 0);
    new BlockCompressorStreams.SizedBlockCompressorStream(out, compressor, 100, -50);
    assertEquals(0, out.size());
  }

  @Test
  public void testWriteAfterFinishFails() throws IOException {
    for (Codec codec : Codec.values()) {
      CompressionCodec c = codec.create(0);
      CompressionOutputStream os = c.createOutputStream(new ByteArrayOutputStream());
      os.write(new byte[10]);
      os.finish();
      assertThrows(IOException.class, () -> os.write(new byte[1]), codec.name());
      assertThrows(IndexOutOfBoundsException.class, () -> {
        os.resetState();
        os.write(new byte[4], 3, 2);
      }, codec.name());
    }
  }

  private static int defaultBufferSize(CompressionCodec c) {
    if (c instanceof SnappyCodec) {
      return SnappyCodec.getBufferSize(((Configurable) c).getConf());
    } else if (c instanceof Lz4Codec) {
      return Lz4Codec.getBufferSize(((Configurable) c).getConf());
    } else if (c instanceof ZstdCodec) {
      return ZstdCodec.getBufferSize(((Configurable) c).getConf());
    }
    return LzoCodec.getBufferSize(((Configurable) c).getConf());
  }

  private static void check(Codec codec, CompressionCodec c, int bufferSize, byte[] data,
    Step[] steps, boolean decode, String what) throws IOException {
    ByteArrayOutputStream expectedOut = new ByteArrayOutputStream();
    OutputStream expected = codec.expected(expectedOut, c.createCompressor(), bufferSize);
    ByteArrayOutputStream actualOut = new ByteArrayOutputStream();
    CompressionOutputStream actual = c.createOutputStream(actualOut, c.createCompressor());
    assertTrue(actual instanceof BlockCompressorStreams.SizedBlockCompressorStream, what);
    for (Step s : steps) {
      s.apply(expected);
      s.apply(actual);
      assertArrayEquals(expectedOut.toByteArray(), actualOut.toByteArray(), what);
    }
    expected.close();
    actual.close();
    byte[] compressed = actualOut.toByteArray();
    assertArrayEquals(expectedOut.toByteArray(), compressed, what);
    if (!decode) {
      return;
    }
    // The sequences write all of the data once, so the output decodes to it
    CompressionCodec reader = codec.create(bufferSize);
    try (
      CompressionInputStream in = reader.createInputStream(new ByteArrayInputStream(compressed))) {
      byte[] decoded = new byte[data.length];
      IOUtils.readFully(in, decoded, 0, decoded.length);
      assertArrayEquals(data, decoded, what);
    }
  }

  /** Writes all of the data once, in pieces chosen to fall on and around the block boundaries. */
  private static Step[] sequence(Random rand, byte[] data, int maxInput, int trial) {
    List<Step> steps = new ArrayList<>();
    int pos = 0;
    while (pos < data.length) {
      int left = data.length - pos;
      int n;
      switch (rand.nextInt(trial % 2 == 0 ? 8 : 10)) {
        case 0:
          n = 1;
          break;
        case 1:
          n = Math.max(1, maxInput);
          break;
        case 2:
          n = Math.max(1, maxInput + 1);
          break;
        case 3:
          n = Math.max(1, maxInput - 1);
          break;
        case 4:
          n = 1 + rand.nextInt(Math.max(1, 3 * maxInput));
          break;
        case 5:
          n = 1 + rand.nextInt(16);
          break;
        case 8:
          steps.add(OutputStream::flush);
          continue;
        case 9:
          // end the block early, as a caller that finishes and resets the stream does
          steps.add(os -> {
            ((CompressionOutputStream) os).finish();
            ((CompressionOutputStream) os).resetState();
          });
          continue;
        default:
          n = 1 + rand.nextInt(Math.max(1, maxInput / 3));
          break;
      }
      n = Math.min(n, left);
      final int off = pos;
      final int len = n;
      if (len == 1) {
        steps.add(os -> os.write(data[off]));
      } else {
        steps.add(os -> os.write(data, off, len));
      }
      pos += n;
    }
    return steps.toArray(new Step[0]);
  }

  /** Text-like data with repeats and some random bytes, so chunks compress by varied amounts. */
  private static byte[] data(Random rand, int size) {
    byte[] data = new byte[size];
    String[] words = { "region", "server", "table", "family", "qualifier", "row", "cell", "value" };
    int pos = 0;
    while (pos < size) {
      if (rand.nextInt(8) == 0) {
        int n = Math.min(size - pos, 1 + rand.nextInt(40));
        for (int i = 0; i < n; i++) {
          data[pos + i] = (byte) rand.nextInt();
        }
        pos += n;
      } else {
        byte[] w = (words[rand.nextInt(words.length)] + ' ').getBytes(StandardCharsets.US_ASCII);
        int n = Math.min(size - pos, w.length);
        System.arraycopy(w, 0, data, pos, n);
        pos += n;
      }
    }
    return data;
  }
}
