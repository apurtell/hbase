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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.Kind;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliTestData;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.CodecPool;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests the pure Java Brotli codec, which reads HBase's Brotli block stream framing and does not
 * write. The streams read are framed here: the Brotli project's test vectors, which need no native
 * library, and streams Brotli4j writes at several qualities and windows, where its native library
 * loads.
 */
@Tag(SmallTests.TAG)
public class TestBrotliCodec {

  private static final String BROTLI4J_CODEC =
    "org.apache.hadoop.hbase.io.compress.brotli.BrotliCodec";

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
    Configuration conf = new Configuration(false);
    conf.setInt(BrotliCodec.BROTLI_BUFFER_SIZE_KEY, bufferSize);
    BrotliCodec codec = new BrotliCodec();
    codec.setConf(conf);
    return codec;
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
  public void testCompressionUnavailable() {
    BrotliCodec codec = new BrotliCodec();
    UnsupportedOperationException e =
      assertThrows(UnsupportedOperationException.class, codec::createCompressor);
    assertTrue(e.getMessage().contains(BROTLI4J_CODEC), e.getMessage());
    assertThrows(UnsupportedOperationException.class,
      () -> codec.createOutputStream(new ByteArrayOutputStream()));
    assertThrows(UnsupportedOperationException.class,
      () -> codec.createOutputStream(new ByteArrayOutputStream(), null));
    // The compressor pool has none to lend and asks the codec, which says why
    e = assertThrows(UnsupportedOperationException.class, () -> CodecPool.getCompressor(codec));
    assertTrue(e.getMessage().contains(BROTLI4J_CODEC), e.getMessage());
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
