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

import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.buff;
import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.checkDecompress;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.Kind;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliDecoder;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliTestData;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.CodecPool;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests the pure Java Brotli codec, which reads and writes HBase's Brotli block stream framing. The
 * streams read are framed here: the Brotli project's test vectors, which need no native library,
 * and streams Brotli4j writes at several qualities and windows, where its native library loads. The
 * streams written are read back, and where Brotli4j's native library loads, each chunk is checked
 * to be the stream Brotli4j writes for the same input, quality and window.
 */
@Tag(SmallTests.TAG)
public class TestBrotliCodec {

  /** A block of plain data and the Brotli stream it was compressed to. */
  private static final class Block {
    final byte[] plain;
    final byte[] compressed;

    Block(byte[] plain, byte[] compressed) {
      this.plain = plain;
      this.compressed = compressed;
    }
  }

  /** Frames blocks as HBase's block stream: per block, its length, then one chunk. */
  private static byte[] frame(List<Block> blocks) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(baos);
    for (Block b : blocks) {
      out.writeInt(b.plain.length);
      out.writeInt(b.compressed.length);
      out.write(b.compressed);
    }
    out.flush();
    return baos.toByteArray();
  }

  private static byte[] concat(List<Block> blocks) {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    for (Block b : blocks) {
      baos.write(b.plain, 0, b.plain.length);
    }
    return baos.toByteArray();
  }

  /** The non-empty upstream test vectors, with their decompressed content. */
  private static List<Block> upstreamBlocks() throws IOException {
    List<Block> blocks = new ArrayList<>();
    for (byte[][] v : BrotliTestData.upstreamPlainAndCompressed()) {
      if (v[0].length > 0) {
        blocks.add(new Block(v[0], v[1]));
      }
    }
    return blocks;
  }

  /** Blocks of 64 KiB and smaller written by Brotli4j at several qualities and windows. */
  private static List<Block> brotli4jBlocks() throws IOException {
    List<Block> blocks = new ArrayList<>();
    int seed = 1;
    for (int[] qw : new int[][] { { 1, 22 }, { 6, 22 }, { 11, 22 }, { 6, 10 }, { 9, 24 } }) {
      for (int size : new int[] { 65536, 65536, 4000, 1 }) {
        byte[] plain = BrotliTestData.kv(size, seed++);
        blocks.add(new Block(plain, BrotliTestData.brotli4jCompress(plain, qw[0], qw[1])));
      }
    }
    return blocks;
  }

  private static BrotliCodec codec(int bufferSize) {
    return codec(bufferSize, BrotliCodec.BROTLI_LEVEL_DEFAULT, BrotliCodec.BROTLI_WINDOW_DEFAULT);
  }

  private static BrotliCodec codec(int bufferSize, int level, int window) {
    Configuration conf = new Configuration(false);
    conf.setInt(BrotliCodec.BROTLI_BUFFER_SIZE_KEY, bufferSize);
    conf.setInt(BrotliCodec.BROTLI_LEVEL_KEY, level);
    conf.setInt(BrotliCodec.BROTLI_WINDOW_KEY, window);
    BrotliCodec codec = new BrotliCodec();
    codec.setConf(conf);
    return codec;
  }

  /** Writes the data through the codec's output stream in writes of at most writeSize bytes. */
  private static byte[] write(BrotliCodec codec, Compressor c, byte[] plain, int writeSize)
    throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (CompressionOutputStream out = codec.createOutputStream(baos, c)) {
      for (int off = 0; off < plain.length; off += writeSize) {
        out.write(plain, off, Math.min(writeSize, plain.length - off));
      }
    }
    return baos.toByteArray();
  }

  /**
   * Returns the chunks of a framed stream, each with its decompressed content, decoding the chunks
   * with Brotli4j.
   */
  private static List<Block> chunks(byte[] framed) throws IOException {
    List<Block> chunks = new ArrayList<>();
    DataInputStream in = new DataInputStream(new ByteArrayInputStream(framed));
    while (in.available() > 0) {
      int blockLength = in.readInt();
      // An empty block, written for a stream with no input, has no chunk
      int read = 0;
      while (read < blockLength) {
        byte[] compressed = new byte[in.readInt()];
        in.readFully(compressed);
        byte[] plain = BrotliTestData.brotli4jDecompress(compressed);
        assertNotNull(plain, "Brotli4j failed to decode a chunk");
        chunks.add(new Block(plain, compressed));
        read += plain.length;
      }
      assertEquals(blockLength, read);
    }
    return chunks;
  }

  private static byte[] data(int size, long seed) {
    byte[] plain = BrotliTestData.kv(size, seed);
    // Some incompressible runs, so that the encoder also writes uncompressed meta-blocks
    Random r = new Random(seed);
    for (int off = 0; off + 3000 < size; off += 50_000) {
      byte[] noise = new byte[3000];
      r.nextBytes(noise);
      System.arraycopy(noise, 0, plain, off, noise.length);
    }
    return plain;
  }

  private static byte[] read(BrotliCodec codec, Decompressor d, byte[] framed, int length,
    int readSize) throws IOException {
    byte[] plain = new byte[length];
    try (CompressionInputStream in = codec.createInputStream(new ByteArrayInputStream(framed), d)) {
      int off = 0;
      while (off < length) {
        int n = in.read(plain, off, Math.min(readSize, length - off));
        assertTrue(n > 0, "stream ended early at " + off + " of " + length);
        off += n;
      }
      assertEquals(-1, in.read(), "stream has more data than expected");
    }
    return plain;
  }

  @Test
  public void testWritesAndReadsBack() throws IOException {
    boolean brotli4j = BrotliTestData.brotli4jUnavailable() == null;
    long seed = 1;
    for (int[] qw : new int[][] { { 5, 22 }, { 6, 22 }, { 6, 10 }, { 5, 16 }, { 6, 24 } }) {
      for (int bufferSize : new int[] { 4 * 1024, 64 * 1024, 256 * 1024 }) {
        BrotliCodec codec = codec(bufferSize, qw[0], qw[1]);
        for (int size : new int[] { 0, 1, 100, 65536, 300_000 }) {
          byte[] plain = data(size, seed++);
          for (int writeSize : new int[] { 1 << 20, 4093 }) {
            String what = "q" + qw[0] + " w" + qw[1] + " buffer " + bufferSize + " size " + size
              + " write " + writeSize;
            byte[] framed = write(codec, codec.createCompressor(), plain, writeSize);
            assertArrayEquals(plain,
              read(codec, codec.createDecompressor(), framed, plain.length, 8191), what);
            if (brotli4j) {
              List<Block> chunks = chunks(framed);
              assertArrayEquals(plain, concat(chunks), what);
              for (Block chunk : chunks) {
                assertArrayEquals(BrotliTestData.brotli4jCompress(chunk.plain, qw[0], qw[1]),
                  chunk.compressed, what);
              }
            }
          }
        }
      }
    }
  }

  @Test
  public void testLevelsAndWindows() {
    int[][] levelToQuality = { { -1, 6 }, { 0, 5 }, { 1, 5 }, { 4, 5 }, { 5, 5 }, { 6, 6 },
      { 7, 6 }, { 9, 6 }, { 11, 6 } };
    for (int[] lq : levelToQuality) {
      BrotliHadoopCompressor c =
        (BrotliHadoopCompressor) codec(64 * 1024, lq[0], 18).createCompressor();
      assertEquals(lq[1], c.quality(), "level " + lq[0]);
      assertEquals(18, c.windowBits());
    }
    BrotliHadoopCompressor c = (BrotliHadoopCompressor) codec(64 * 1024, 6, -1).createCompressor();
    assertEquals(22, c.windowBits());
    c = (BrotliHadoopCompressor) new BrotliCodec().createCompressor();
    assertEquals(6, c.quality());
    assertEquals(22, c.windowBits());
    for (int[] bad : new int[][] { { -2, 22 }, { 12, 22 }, { 6, 9 }, { 6, 25 }, { 6, 0 } }) {
      assertThrows(IllegalArgumentException.class, () -> codec(64 * 1024, bad[0], bad[1]),
        "level " + bad[0] + " window " + bad[1]);
    }
  }

  @Test
  public void testCompressorReusedThroughPool() throws IOException {
    BrotliCodec codec = codec(64 * 1024);
    byte[] plain = data(200_000, 7);
    byte[] expected = write(codec, codec.createCompressor(), plain, 1 << 20);
    Compressor first = null;
    for (int i = 0; i < 3; i++) {
      Compressor c = CodecPool.getCompressor(codec);
      if (i > 0) {
        assertSame(first, c);
      }
      assertArrayEquals(expected, write(codec, c, plain, 1 << 20));
      CodecPool.returnCompressor(c);
      if (i == 0) {
        first = c;
      }
    }
  }

  @Test
  public void testCompressorTakesConfigurationOnReinit() throws IOException {
    BrotliCodec codec = codec(64 * 1024);
    byte[] plain = data(100_000, 11);
    byte[] q6 = write(codec, codec.createCompressor(), plain, 1 << 20);
    BrotliCodec q5w16Codec = codec(64 * 1024, 5, 16);
    byte[] q5w16 = write(q5w16Codec, q5w16Codec.createCompressor(), plain, 1 << 20);
    BrotliHadoopCompressor c = (BrotliHadoopCompressor) codec.createCompressor();
    // As the HFile block writer does with the configuration of the column family
    Configuration conf = new Configuration(false);
    conf.setInt(BrotliCodec.BROTLI_LEVEL_KEY, 5);
    conf.setInt(BrotliCodec.BROTLI_WINDOW_KEY, 16);
    c.reinit(conf);
    assertEquals(5, c.quality());
    assertEquals(16, c.windowBits());
    assertArrayEquals(q5w16, write(codec, c, plain, 1 << 20));
    // No configuration: settings kept
    c.reinit(null);
    assertEquals(5, c.quality());
    // An empty configuration: the defaults
    c.reinit(new Configuration(false));
    assertEquals(6, c.quality());
    assertEquals(22, c.windowBits());
    assertArrayEquals(q6, write(codec, c, plain, 1 << 20));
    Configuration bad = new Configuration(false);
    bad.setInt(BrotliCodec.BROTLI_LEVEL_KEY, 12);
    assertThrows(IllegalArgumentException.class, () -> c.reinit(bad));
  }

  @Test
  public void testCompressorBounds() throws IOException {
    BrotliHadoopCompressor c = (BrotliHadoopCompressor) codec(64 * 1024).createCompressor();
    byte[] b = new byte[10];
    assertThrows(ArrayIndexOutOfBoundsException.class, () -> c.setInput(b, -1, 1));
    assertThrows(ArrayIndexOutOfBoundsException.class, () -> c.setInput(b, 5, 6));
    assertThrows(ArrayIndexOutOfBoundsException.class, () -> c.compress(b, 0, 11));
    assertThrows(UnsupportedOperationException.class, () -> c.setDictionary(b, 0, 1));
    // A chunk returned in pieces smaller than the stream
    byte[] plain = data(10_000, 3);
    c.setInput(plain, 0, plain.length);
    c.finish();
    ByteArrayOutputStream chunk = new ByteArrayOutputStream();
    while (!c.finished()) {
      int n = c.compress(b, 0, b.length);
      chunk.write(b, 0, n);
    }
    assertEquals(chunk.size(), c.getBytesWritten());
    assertEquals(plain.length, c.getBytesRead());
    BrotliDecoder decoder = new BrotliDecoder();
    byte[] stream = chunk.toByteArray();
    decoder.reset(stream, 0, stream.length);
    byte[] decoded = new byte[plain.length];
    int off = 0;
    while (!decoder.finished()) {
      off += Math.max(0, decoder.read(decoded, off, decoded.length - off));
    }
    assertArrayEquals(plain, decoded);
  }

  @Test
  public void testReadsUpstreamVectors() throws IOException {
    List<Block> blocks = upstreamBlocks();
    byte[] framed = frame(blocks);
    byte[] expected = concat(blocks);
    for (int bufferSize : new int[] { 4 * 1024, 64 * 1024, 256 * 1024 }) {
      BrotliCodec codec = codec(bufferSize);
      for (int readSize : new int[] { 1, 4093, 1 << 20 }) {
        if (readSize == 1 && bufferSize != 64 * 1024) {
          continue;
        }
        assertArrayEquals(expected,
          read(codec, codec.createDecompressor(), framed, expected.length, readSize),
          "buffer " + bufferSize + ", read " + readSize);
      }
    }
  }

  @Test
  public void testReadsBrotli4jStreams() throws IOException {
    String unavailable = BrotliTestData.brotli4jUnavailable();
    assumeTrue(unavailable == null, unavailable);
    List<Block> blocks = brotli4jBlocks();
    byte[] framed = frame(blocks);
    byte[] expected = concat(blocks);
    for (int bufferSize : new int[] { 4 * 1024, 64 * 1024, 256 * 1024 }) {
      BrotliCodec codec = codec(bufferSize);
      assertArrayEquals(expected,
        read(codec, codec.createDecompressor(), framed, expected.length, 8191));
    }
    BrotliCodec codec = codec(64 * 1024);
    ByteBuffDecompressor d = codec.createByteBuffDecompressor();
    int split = 0;
    for (Block b : blocks) {
      byte[] one = frame(Arrays.asList(b));
      for (Kind in : Kind.values()) {
        for (Kind out : Kind.values()) {
          checkDecompress(d, one, b.plain, in, out, 0, split, in + " to " + out);
          split++;
        }
      }
    }
  }

  @Test
  public void testDecompressorReusedThroughPool() throws IOException {
    List<Block> blocks = upstreamBlocks();
    BrotliCodec codec = codec(64 * 1024);
    Decompressor first = null;
    for (int i = 0; i < 3; i++) {
      Decompressor d = CodecPool.getDecompressor(codec);
      if (i > 0) {
        assertSame(first, d);
      }
      List<Block> some = blocks.subList(i, blocks.size() - i);
      byte[] expected = concat(some);
      assertArrayEquals(expected, read(codec, d, frame(some), expected.length, 65536));
      CodecPool.returnDecompressor(d);
      if (i == 0) {
        first = d;
      }
    }
  }

  @Test
  public void testByteBuffDecompressor() throws IOException {
    BrotliCodec codec = codec(64 * 1024);
    ByteBuffDecompressor d = codec.createByteBuffDecompressor();
    int split = 0;
    for (Block b : upstreamBlocks()) {
      byte[] one = frame(Arrays.asList(b));
      for (Kind in : Kind.values()) {
        Kind out = Kind.values()[split % Kind.values().length];
        checkDecompress(d, one, b.plain, in, out, 0, split, "block " + split);
        split++;
      }
      // An output with one byte less room than the block needs fails
      ByteBuff input = buff(Kind.HEAP, one, 0, 0, 1);
      ByteBuff output = buff(Kind.HEAP, new byte[b.plain.length - 1], 0, 0, 1);
      assertThrows(IOException.class, () -> d.decompress(output, input, one.length));
    }
  }

  @Test
  public void testMalformedChunks() throws IOException {
    Block b = upstreamBlocks().get(0);
    for (Block bad : new Block[] {
      new Block(b.plain, Arrays.copyOf(b.compressed, b.compressed.length - 1)),
      new Block(b.plain, Arrays.copyOf(b.compressed, b.compressed.length + 1)),
      new Block(b.plain, new byte[] { (byte) 0xff, (byte) 0xff, (byte) 0xff }) }) {
      byte[] framed = frame(Arrays.asList(bad));
      BrotliCodec codec = codec(64 * 1024);
      assertThrows(IOException.class,
        () -> read(codec, codec.createDecompressor(), framed, b.plain.length, 65536));
      ByteBuffDecompressor d = codec.createByteBuffDecompressor();
      ByteBuff input = buff(Kind.HEAP, framed, 0, 0, 1);
      ByteBuff output = buff(Kind.HEAP, new byte[b.plain.length], 0, 0, 1);
      assertThrows(IOException.class, () -> d.decompress(output, input, framed.length));
    }
  }
}
