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
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;
import java.util.zip.CRC32;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.BlockDecompressorStream;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * How the decompressor streams of the codecs in the block framing (Snappy, LZ4, LZO, Brotli, and
 * Zstandard in its block format) end: data that ends after zero, one or several blocks, within a
 * block or chunk length, within a chunk, or after a block of length zero, as Hadoop's writer ends
 * data with one; reads after the end; {@code available}, {@code skip} and {@code resetState}; and
 * input that ends and later supplies more, as the WAL reader's does.
 * <p>
 * The streams of the first four are also compared, call by call, with Hadoop's block decompressor
 * stream reading chunks as the module's stream does, over every way of cutting the data short and
 * random sequences of calls.
 */
@Tag(SmallTests.TAG)
public class TestDecompressorStreamEnd {

  /** Small, so that one write can make a block of several chunks. */
  private static final int BUFFER_SIZE = 4096;

  /** A codec in the block framing, configured with {@link #BUFFER_SIZE}. */
  private static final class Codec {
    final String name;
    final Supplier<CompressionCodec> factory;
    final String bufferSizeKey;

    Codec(String name, Supplier<CompressionCodec> factory, String bufferSizeKey) {
      this.name = name;
      this.factory = factory;
      this.bufferSizeKey = bufferSizeKey;
    }

    CompressionCodec create() {
      CompressionCodec codec = factory.get();
      Configuration conf = new Configuration(false);
      conf.setInt(bufferSizeKey, BUFFER_SIZE);
      ((Configurable) codec).setConf(conf);
      return codec;
    }

    boolean isZstd() {
      return bufferSizeKey.equals(ZstdCodec.ZSTD_BUFFER_SIZE_KEY);
    }

    @Override
    public String toString() {
      return name;
    }
  }

  private static final Codec SNAPPY =
    new Codec("Snappy", SnappyCodec::new, SnappyCodec.SNAPPY_BUFFER_SIZE_KEY);
  private static final Codec LZ4 = new Codec("LZ4", Lz4Codec::new, Lz4Codec.LZ4_BUFFER_SIZE_KEY);
  private static final Codec LZO = new Codec("LZO", LzoCodec::new, LzoCodec.LZO_BUFFER_SIZE_KEY);
  private static final Codec BROTLI =
    new Codec("Brotli", BrotliCodec::new, BrotliCodec.BROTLI_BUFFER_SIZE_KEY);
  private static final Codec ZSTD =
    new Codec("Zstd", ZstdCodec::new, ZstdCodec.ZSTD_BUFFER_SIZE_KEY);

  /** The codecs whose streams are {@link BlockDecompressorStreams.Stream}. */
  private static final Codec[] BLOCK_STREAM_CODECS = { SNAPPY, LZ4, LZO, BROTLI };
  private static final Codec[] ALL_CODECS = { SNAPPY, LZ4, LZO, BROTLI, ZSTD };

  /** Data that compresses, different for each seed. */
  private static byte[] data(int n, long seed) {
    Random r = new Random(seed);
    byte[] b = new byte[n];
    int i = 0;
    while (i < n) {
      int run = 1 + r.nextInt(12);
      byte v = (byte) ('a' + r.nextInt(20));
      for (int k = 0; k < run && i < n; k++) {
        b[i++] = (k & 3) == 3 ? (byte) r.nextInt(256) : v;
      }
    }
    return b;
  }

  /** Writes the pieces with one stream of the codec, one write each, and closes the stream. */
  private static byte[] write(CompressionCodec codec, byte[]... pieces) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (CompressionOutputStream os = codec.createOutputStream(out)) {
      for (byte[] p : pieces) {
        os.write(p, 0, p.length);
      }
    }
    return out.toByteArray();
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  private static int intBE(byte[] b, int pos) {
    return ((b[pos] & 0xFF) << 24) | ((b[pos + 1] & 0xFF) << 16) | ((b[pos + 2] & 0xFF) << 8)
      | (b[pos + 3] & 0xFF);
  }

  /**
   * One block of one chunk, written by the codec: the block length, the chunk length and the chunk,
   * with nothing after it.
   */
  private static byte[] oneBlock(CompressionCodec codec, byte[] data) throws IOException {
    byte[] block = write(codec, data);
    assertEquals(data.length, intBE(block, 0), "block length");
    assertEquals(block.length - 8, intBE(block, 4), "one chunk");
    return block;
  }

  private static CompressionInputStream open(CompressionCodec codec, InputStream in)
    throws IOException {
    return codec.createInputStream(in, codec.createDecompressor());
  }

  private static CompressionInputStream open(CompressionCodec codec, byte[] compressed)
    throws IOException {
    return open(codec, new ByteArrayInputStream(compressed));
  }

  private static byte[] readFully(InputStream in, int length) throws IOException {
    byte[] b = new byte[length];
    IOUtils.readFully(in, b, 0, length);
    return b;
  }

  /** Reads after the end of the data return -1, each of them, by both read methods. */
  private static void assertEnded(CompressionInputStream in, String what) throws IOException {
    for (int i = 0; i < 4; i++) {
      assertEquals(-1, in.read(), what + ": read " + i);
      assertEquals(-1, in.read(new byte[100], 10, 50), what + ": read array " + i);
    }
  }

  /**
   * What {@code available} returns after the data ends where a block would start, with no block of
   * length zero: 1, as Hadoop's block decompressor stream reports it, which marks only a block of
   * length zero, a truncated chunk or a skip that met the end as the end of the data.
   */
  private static final int AVAILABLE_AT_CLEAN_END = 1;

  @Test
  public void testEndAfterZeroBlocks() throws IOException {
    for (Codec c : ALL_CODECS) {
      CompressionCodec codec = c.create();
      // no data at all
      try (CompressionInputStream in = open(codec, new byte[0])) {
        assertEnded(in, c + " empty");
        // the Zstandard stream has not yet chosen a format, and reports nothing to read
        assertEquals(c.isZstd() ? 0 : AVAILABLE_AT_CLEAN_END, in.available(), c + " empty");
      }
      // a stream closed with nothing written: one block of length zero
      byte[] empty = write(codec);
      assertArrayEquals(new byte[4], empty, c + ": the writer's empty stream");
      try (CompressionInputStream in = open(codec, empty)) {
        assertEnded(in, c + " zero block");
        assertEquals(0, in.available(), c + " zero block");
      }
    }
  }

  @Test
  public void testEndAfterOneBlock() throws IOException {
    for (Codec c : ALL_CODECS) {
      CompressionCodec codec = c.create();
      byte[] data = data(1000, 1);
      try (CompressionInputStream in = open(codec, oneBlock(codec, data))) {
        assertArrayEquals(data, readFully(in, data.length), c.name);
        assertEnded(in, c + " one block");
        assertEquals(AVAILABLE_AT_CLEAN_END, in.available(), c + " one block");
      }
      // read a byte at a time
      try (CompressionInputStream in = open(codec, oneBlock(codec, data))) {
        for (int i = 0; i < data.length; i++) {
          assertEquals(data[i] & 0xFF, in.read(), c + " byte " + i);
        }
        assertEnded(in, c + " one block, bytes");
      }
    }
  }

  @Test
  public void testEndAfterSeveralBlocks() throws IOException {
    for (Codec c : ALL_CODECS) {
      CompressionCodec codec = c.create();
      byte[][] pieces = { data(1000, 1), data(3000, 2), data(1, 3), data(2500, 4) };
      byte[][] blocks = new byte[pieces.length][];
      for (int i = 0; i < pieces.length; i++) {
        blocks[i] = oneBlock(codec, pieces[i]);
      }
      byte[] data = concat(pieces);
      try (CompressionInputStream in = open(codec, concat(blocks))) {
        assertArrayEquals(data, readFully(in, data.length), c.name);
        assertEnded(in, c + " several blocks");
        assertEquals(AVAILABLE_AT_CLEAN_END, in.available(), c + " several blocks");
      }
      // a block, then a block of several chunks, written by one stream; the writer ends a stream
      // whose last write was larger than a block with a block of length zero
      byte[] small = data(100, 6);
      byte[] large = data(5 * BUFFER_SIZE + 17, 5);
      byte[] written = write(codec, small, large);
      assertArrayEquals(new byte[4],
        Arrays.copyOfRange(written, written.length - 4, written.length),
        c + ": a block of length zero at the end");
      try (CompressionInputStream in = open(codec, written)) {
        assertArrayEquals(concat(small, large), readFully(in, small.length + large.length), c.name);
        assertEnded(in, c + " several chunks");
        assertEquals(0, in.available(), c + " several chunks");
      }
    }
  }

  @Test
  public void testEndInsideLength() throws IOException {
    for (Codec c : ALL_CODECS) {
      CompressionCodec codec = c.create();
      byte[] data = data(1000, 1);
      byte[] block = oneBlock(codec, data);
      byte[] next = oneBlock(codec, data(500, 2));
      for (int cut = 1; cut < 4; cut++) {
        // within the block length of the second block: the end of the data, which is not marked
        try (CompressionInputStream in = open(codec, concat(block, Arrays.copyOf(next, cut)))) {
          assertArrayEquals(data, readFully(in, data.length), c + " cut " + cut);
          assertEnded(in, c + " in the block length, cut " + cut);
          assertEquals(AVAILABLE_AT_CLEAN_END, in.available(), c + " cut " + cut);
        }
        // within the chunk length of the second block: marked as the end of the data
        try (CompressionInputStream in = open(codec, concat(block, Arrays.copyOf(next, 4 + cut)))) {
          assertArrayEquals(data, readFully(in, data.length), c + " cut " + cut);
          assertEnded(in, c + " in the chunk length, cut " + cut);
          assertEquals(0, in.available(), c + " cut " + cut);
        }
      }
    }
  }

  @Test
  public void testEndInsideChunk() throws IOException {
    for (Codec c : ALL_CODECS) {
      CompressionCodec codec = c.create();
      byte[] block = oneBlock(codec, data(1000, 1));
      for (int cut : new int[] { 8, 9, block.length / 2, block.length - 1 }) {
        try (CompressionInputStream in = open(codec, Arrays.copyOf(block, cut))) {
          assertEnded(in, c + " in the chunk, cut " + cut);
          assertEquals(0, in.available(), c + " cut " + cut);
        }
      }
    }
  }

  @Test
  public void testTrailingBlockOfLengthZero() throws IOException {
    for (Codec c : ALL_CODECS) {
      CompressionCodec codec = c.create();
      byte[] first = data(1000, 1);
      byte[] second = data(700, 2);
      byte[] zero = new byte[4];
      // the data, then a block of length zero
      try (CompressionInputStream in = open(codec, concat(oneBlock(codec, first), zero))) {
        assertArrayEquals(first, readFully(in, first.length), c.name);
        assertEquals(-1, in.read(), c.name);
        assertEquals(0, in.available(), c + ": a block of length zero ends the data");
        assertEnded(in, c + " zero block");
        assertEquals(0, in.available(), c.name);
      }
      // a block of length zero between blocks ends the data; reads after it go on to the next
      try (CompressionInputStream in =
        open(codec, concat(oneBlock(codec, first), zero, oneBlock(codec, second)))) {
        assertArrayEquals(first, readFully(in, first.length), c.name);
        assertEquals(-1, in.read(), c.name);
        assertEquals(0, in.available(), c.name);
        assertArrayEquals(second, readFully(in, second.length), c.name);
        assertEnded(in, c + " after the second block");
      }
    }
  }

  @Test
  public void testSkipAndAvailable() throws IOException {
    for (Codec c : ALL_CODECS) {
      CompressionCodec codec = c.create();
      byte[] a = data(1000, 1);
      byte[] b = data(2000, 2);
      byte[] compressed = concat(oneBlock(codec, a), oneBlock(codec, b));
      try (CompressionInputStream in = open(codec, compressed)) {
        // the Zstandard stream reports nothing to read until it has chosen a format
        assertEquals(c.isZstd() ? 0 : 1, in.available(), c.name);
        assertEquals(10, in.skip(10), c.name);
        assertEquals(a[10] & 0xFF, in.read(), c.name);
        // across the block boundary
        assertEquals(1500, in.skip(1500), c.name);
        assertEquals(b[511] & 0xFF, in.read(), c.name);
        assertEquals(1, in.available(), c.name);
        // past the end
        assertEquals(b.length - 512, in.skip(5000), c.name);
        assertEquals(0, in.skip(10), c.name);
        // Hadoop's streams mark the end when a skip meets it; the Zstandard stream skips with
        // reads and does not
        assertEquals(c.isZstd() ? AVAILABLE_AT_CLEAN_END : 0, in.available(), c.name);
        assertEnded(in, c + " after skips");
      }
    }
  }

  /** Input that has more data after it reports its end, as the WAL reader's input does. */
  private static final class SegmentedInput extends InputStream {
    private final byte[] data;
    private final int[] ends;
    private int segment;
    private int pos;

    /** @param ends the end of each segment, in order; the last is the length of the data */
    SegmentedInput(byte[] data, int... ends) {
      this.data = data;
      this.ends = ends;
    }

    /** Makes the next segment readable. Returns false if there is none. */
    boolean feed() {
      if (segment + 1 < ends.length) {
        segment++;
        return true;
      }
      return false;
    }

    @Override
    public int read() {
      return pos < ends[segment] ? data[pos++] & 0xFF : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (len == 0) {
        return 0;
      }
      // at most 777 bytes at a time, as an input that supplies data in parts does
      int n = Math.min(Math.min(len, 777), ends[segment] - pos);
      if (n <= 0) {
        return -1;
      }
      System.arraycopy(data, pos, b, off, n);
      pos += n;
      return n;
    }
  }

  @Test
  public void testInputThatResumes() throws IOException {
    for (Codec c : ALL_CODECS) {
      CompressionCodec codec = c.create();
      byte[] a = data(1000, 1);
      byte[] b = data(2000, 2);
      byte[] ba = oneBlock(codec, a);
      byte[] bb = oneBlock(codec, b);
      for (boolean reset : new boolean[] { false, true }) {
        String what = c + (reset ? " with resetState" : "");
        SegmentedInput input = new SegmentedInput(concat(ba, bb), ba.length, ba.length + bb.length);
        try (CompressionInputStream in = open(codec, input)) {
          assertArrayEquals(a, readFully(in, a.length), what);
          assertEnded(in, what + " first value");
          if (reset) {
            in.resetState();
          }
          assertTrue(input.feed());
          assertArrayEquals(b, readFully(in, b.length), what);
          assertEnded(in, what + " second value");
        }
      }
    }
  }

  /**
   * The chunk reading of the module's block stream, called on its own, fails on input that ends
   * within or before a chunk length or within a chunk, and on a chunk length that is not one.
   */
  @Test
  public void testGetCompressedData() throws IOException {
    for (Codec c : BLOCK_STREAM_CODECS) {
      CompressionCodec codec = c.create();
      byte[][] ending = { {}, { 0 }, { 0, 0 }, { 0, 0, 0 }, { 0, 0, 0, 10, 1, 2, 3 } };
      for (byte[] input : ending) {
        try (CompressionInputStream in = open(codec, input)) {
          BlockDecompressorStreams.Stream s = (BlockDecompressorStreams.Stream) in;
          assertThrows(EOFException.class, s::getCompressedData, c + " " + Arrays.toString(input));
        }
      }
      try (CompressionInputStream in = open(codec, new byte[] { -1, -1, -1, -1 })) {
        BlockDecompressorStreams.Stream s = (BlockDecompressorStreams.Stream) in;
        IOException e = assertThrows(IOException.class, s::getCompressedData, c.name);
        assertTrue(e.getMessage().contains("Invalid compressed chunk length"), c + ": " + e);
      }
      try (CompressionInputStream in = open(codec, new byte[] { 0, 0, 0, 3, 7, 8, 9 })) {
        BlockDecompressorStreams.Stream s = (BlockDecompressorStreams.Stream) in;
        assertEquals(3, s.getCompressedData(), c.name);
        assertThrows(EOFException.class, s::getCompressedData, c.name);
      }
    }
  }

  /**
   * A length of four bytes 0xFF, -1 as an int, is a length, not the end of the data: a block length
   * of -1 ends the data as Hadoop's block logic reads one, marking the end, and a chunk length of
   * -1 is rejected.
   */
  @Test
  public void testLengthOfAllOnes() throws IOException {
    byte[] ones = { -1, -1, -1, -1 };
    for (Codec c : ALL_CODECS) {
      CompressionCodec codec = c.create();
      byte[] data = data(1000, 1);
      byte[] block = oneBlock(codec, data);
      try (CompressionInputStream in = open(codec, concat(block, ones))) {
        assertArrayEquals(data, readFully(in, data.length), c.name);
        if (c.isZstd()) {
          IOException e = assertThrows(IOException.class, in::read, c.name);
          assertTrue(e.getMessage().contains("Invalid Zstandard block length"), c + ": " + e);
        } else {
          assertEquals(-1, in.read(), c.name);
          assertEquals(0, in.available(), c + ": a block length, which marks the end");
        }
      }
      try (
        CompressionInputStream in = open(codec, concat(block, new byte[] { 0, 0, 0, 5 }, ones))) {
        assertArrayEquals(data, readFully(in, data.length), c.name);
        IOException e = assertThrows(IOException.class, in::read, c.name);
        assertTrue(e.getMessage().contains("compressed chunk length -1")
          || e.getMessage().contains("Invalid compressed chunk length"), c + ": " + e);
      }
    }
  }

  /**
   * Hadoop's block decompressor stream, reading chunks as the module's stream does: the reference
   * the module's stream is compared with.
   */
  private static final class ReferenceStream extends BlockDecompressorStream {
    private final int codecBufferSize;
    private final int maxChunkLength;
    private final String bufferSizeKey;

    ReferenceStream(InputStream in, Decompressor decompressor, int bufferSize, String bufferSizeKey)
      throws IOException {
      super(in, decompressor, Math.min(bufferSize, BlockDecompressorStreams.INITIAL_BUFFER_SIZE));
      this.codecBufferSize = bufferSize;
      this.maxChunkLength = ChunkLimits.maxCompressedLength(bufferSize);
      this.bufferSizeKey = bufferSizeKey;
    }

    @Override
    protected int getCompressedData() throws IOException {
      checkStream();
      final int b1 = in.read();
      final int b2 = in.read();
      final int b3 = in.read();
      final int b4 = in.read();
      if ((b1 | b2 | b3 | b4) < 0) {
        throw new EOFException();
      }
      final int len = (b1 << 24) | (b2 << 16) | (b3 << 8) | b4;
      ChunkLimits.checkCompressedLength(len, maxChunkLength, bufferSizeKey);
      buffer = ChunkLimits.read(in, buffer, len, codecBufferSize);
      return len;
    }
  }

  private static CompressionInputStream reference(CompressionCodec codec, Codec c, InputStream in)
    throws IOException {
    return new ReferenceStream(in, codec.createDecompressor(), BUFFER_SIZE, c.bufferSizeKey);
  }

  private static final int[] READ_LENGTHS = { 1, 3, 100, 1000, 5000, 30000 };
  private static final long[] SKIP_LENGTHS = { 1, 100, 3000 };

  private static String crc(byte[] b, int off, int len) {
    CRC32 crc = new CRC32();
    crc.update(b, off, len);
    return Long.toHexString(crc.getValue());
  }

  /** The calls made, chosen by the seed, and what each returned or threw. */
  private static List<String> transcript(CompressionInputStream in, SegmentedInput input,
    long seed) {
    Random r = new Random(seed);
    List<String> t = new ArrayList<>();
    int ends = 0;
    for (int op = 0; op < 300 && ends < 4; op++) {
      int k = r.nextInt(40);
      String call = "?";
      try {
        if (k < 20) {
          int len = READ_LENGTHS[r.nextInt(READ_LENGTHS.length)];
          byte[] b = new byte[len + 2];
          call = "read " + len;
          int n = in.read(b, 1, len);
          call += " -> " + n + (n > 0 ? " " + crc(b, 1, n) : "");
          ends = n < 0 ? ends + 1 : 0;
        } else if (k < 25) {
          call = "read()";
          int v = in.read();
          call += " -> " + v;
          ends = v < 0 ? ends + 1 : 0;
        } else if (k < 30) {
          call = "available";
          call += " -> " + in.available();
        } else if (k < 34) {
          long n = SKIP_LENGTHS[r.nextInt(SKIP_LENGTHS.length)];
          call = "skip " + n;
          call += " -> " + in.skip(n);
        } else if (k < 39) {
          call = "feed";
          boolean fed = input.feed();
          call += " -> " + fed;
          if (fed) {
            ends = 0;
          }
        } else {
          call = "resetState";
          in.resetState();
        }
      } catch (IOException | RuntimeException e) {
        call += " throws " + e.getClass().getName() + ": " + e.getMessage();
        ends++;
      }
      t.add(call);
    }
    return t;
  }

  /** The lengths to cut the input at: all of them, or those near the block framing and more. */
  private static List<Integer> cuts(byte[] input, List<Integer> boundaries) {
    List<Integer> cuts = new ArrayList<>();
    for (int i = 0; i <= input.length; i++) {
      boolean near = input.length <= 1500 || i % 61 == 0 || i == input.length;
      for (int b : boundaries) {
        near |= Math.abs(i - b) <= 9;
      }
      if (near) {
        cuts.add(i);
      }
    }
    return cuts;
  }

  @Test
  public void testSameAsReference() throws IOException {
    for (Codec c : BLOCK_STREAM_CODECS) {
      CompressionCodec codec = c.create();
      byte[] one = oneBlock(codec, data(1000, 1));
      byte[] two = oneBlock(codec, data(1, 2));
      byte[] three = oneBlock(codec, data(3000, 3));
      byte[] zero = new byte[4];
      // a block, a block of several chunks and a block of length zero
      byte[] large = write(codec, data(50, 5), data(4 * BUFFER_SIZE, 4));
      byte[][][] inputs = { {}, { zero }, { one }, { one, two, three }, { one, zero },
        { one, zero, two }, { large }, { large, one }, { one, new byte[] { 0, 0, 0, 5 } },
        { one, new byte[] { 0, 0, 0, 5, -1, -1, -1 } },
        { one, new byte[] { 0, 0, 0, 5, -1, -1, -1, -1 } },
        { one, new byte[] { 0, 0, 0, 5, 0x7f, -1, -1, -1 } },
        { one, new byte[] { 0, 0, 0, 5, 0, 0, 0, 0 } }, { one, new byte[] { -1, -1, -1, -1 } } };
      int runs = 0;
      for (byte[][] parts : inputs) {
        byte[] input = concat(parts);
        // where each part starts, and where its chunk length and chunk would
        List<Integer> boundaries = new ArrayList<>();
        int start = 0;
        for (byte[] part : parts) {
          boundaries.addAll(Arrays.asList(start, start + 4, start + 8));
          start += part.length;
        }
        for (int cut : cuts(input, boundaries)) {
          byte[] data = Arrays.copyOf(input, cut);
          for (long seed = 0; seed < 3; seed++) {
            Random r = new Random(cut * 31L + seed);
            int[] ends;
            if (seed == 0 || cut < 2) {
              ends = new int[] { cut };
            } else {
              int a = r.nextInt(cut);
              int b = a + r.nextInt(cut - a);
              ends = new int[] { a, b, cut };
            }
            // the same calls on both streams, over the same input
            SegmentedInput refInput = new SegmentedInput(data, ends);
            SegmentedInput newInput = new SegmentedInput(data, ends);
            List<String> expected = transcript(reference(codec, c, refInput), refInput, seed);
            List<String> actual = transcript(open(codec, newInput), newInput, seed);
            assertEquals(expected, actual,
              c + ": cut " + cut + " of " + input.length + ", ends " + Arrays.toString(ends));
            runs++;
          }
        }
      }
      assertTrue(runs > 1000, c + ": " + runs + " runs");
    }
  }
}
