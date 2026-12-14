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

import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.decompress;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.frameContentSizes;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.readAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.BlockDecompressorStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A stream of the frame format larger than the codec's buffer is one frame written in chunks of the
 * buffer size, with no content size, after a skippable frame. Checked at every level, so for every
 * strategy, on data that gives raw, RLE and compressed blocks and repeat offsets that reach back
 * across chunks, and read by the codec's stream and ByteBuff decoders and by zstd-jni. Read as the
 * block stream framing, it fails with an exception other than an EOFException.
 */
@Tag(SmallTests.TAG)
public class TestZstdChunkedFrames {

  private static final String[] KINDS = { "text", "periodic", "random", "constant" };

  private static byte[] data(String kind, int n, long seed) {
    Random r = new Random(seed);
    byte[] b = new byte[n];
    switch (kind) {
      case "text":
        return ZstdFormatTestUtil.data(n, seed);
      case "periodic":
        // A period not aligned with the chunks, so that repeat offsets continue across them
        byte[] period = ZstdFormatTestUtil.data(997, seed);
        for (int i = 0; i < n; i++) {
          b[i] = period[i % period.length];
        }
        // with occasional changes, so that matches end and start again
        for (int i = 0; i < n; i += 1 + r.nextInt(5000)) {
          b[i] = (byte) r.nextInt();
        }
        return b;
      case "random":
        r.nextBytes(b);
        return b;
      default:
        Arrays.fill(b, (byte) 'x');
        return b;
    }
  }

  private static ZstdCodec codec(int bufferSize, int level, boolean checksum) {
    ZstdCodec codec = ZstdFormatTestUtil.codec(ZstdFormat.FRAME, bufferSize, level);
    Configuration conf = new Configuration(codec.getConf());
    conf.setBoolean(ZstdCodec.ZSTD_CHECKSUM_KEY, checksum);
    codec.setConf(conf);
    return codec;
  }

  /** Writes the data in pieces of random sizes, with one stream and one finish. */
  private static byte[] compress(ZstdCodec codec, Compressor compressor, byte[] in, long seed)
    throws IOException {
    Random r = new Random(seed);
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    CompressionOutputStream out = codec.createOutputStream(baos, compressor);
    int pos = 0;
    while (pos < in.length) {
      int n = Math.min(in.length - pos, r.nextBoolean() ? 1 + r.nextInt(100) : r.nextInt(70_000));
      out.write(in, pos, n);
      pos += n;
    }
    out.finish();
    return baos.toByteArray();
  }

  private static byte[] byteBuff(ZstdCodec codec, byte[] compressed, int outputSize)
    throws IOException {
    try (ByteBuffDecompressor d = codec.createByteBuffDecompressor()) {
      ByteBuffer out = ByteBuffer.allocate(outputSize);
      int n = d.decompress(new SingleByteBuff(out), new SingleByteBuff(ByteBuffer.wrap(compressed)),
        compressed.length);
      assertEquals(outputSize, n);
      return out.array();
    }
  }

  private static void check(int bufferSize, int level, String kind, int n) throws IOException {
    boolean checksum = ((level + n + kind.length()) & 1) == 0;
    String what =
      "buffer " + bufferSize + " level " + level + " " + kind + " " + n + " checksum " + checksum;
    ZstdCodec codec = codec(bufferSize, level, checksum);
    byte[] in = data(kind, n, n + level);
    byte[] c = compress(codec, codec.createCompressor(), in, level);
    // One frame, with its content size if and only if the data fits the buffer, and after the
    // skippable frame if it does not
    assertEquals(Arrays.asList(n > bufferSize ? -1L : (long) n), frameContentSizes(c), what);
    int frame = 0;
    if (n > bufferSize) {
      byte[] prefix = ZstdFrameCompressorStream.chunkedFramePrefix();
      assertArrayEquals(prefix, Arrays.copyOf(c, prefix.length), what + ": skippable frame");
      frame = prefix.length;
    }
    assertEquals(ZstdFormatTestUtil.MAGIC, ZstdFormatTestUtil.intLE(c, frame), what + ": magic");
    assertEquals(checksum, (c[frame + 4] & 0x04) != 0, what + ": checksum flag");
    assertArrayEquals(in, decompress(codec, c), what + ": stream");
    assertArrayEquals(in, byteBuff(codec, c, n), what + ": ByteBuff");
    try (ZstdInputStream zin = new ZstdInputStream(new ByteArrayInputStream(c))) {
      assertArrayEquals(in, readAll(zin), what + ": zstd-jni stream");
    }
    assertArrayEquals(in, Zstd.decompress(c, n), what + ": zstd-jni");
  }

  @Test
  public void testEveryLevel() throws IOException {
    for (int level = -5; level <= 22; level++) {
      for (String kind : KINDS) {
        check(4096, level, kind, 3 * 4096 + 17);
        check(65543, level, kind, 3 * 65543 + 1);
      }
      check(4096, level, "text", 4097);
      check(4096, level, "text", 4096);
    }
  }

  @Test
  public void testLargeChunks() throws IOException {
    // Chunks that end in a block smaller than the largest block size
    for (int level : new int[] { 1, 3, 9, 19 }) {
      for (String kind : KINDS) {
        check(200_000, level, kind, 2 * 200_000 + 12_345);
      }
    }
  }

  @Test
  public void testBlockStreamReaderFailsOnChunkedFrames() throws IOException {
    // A frame written in chunks starts with the skippable frame, whose first eight bytes read as
    // the block stream framing are a block length and a negative chunk length, so reading it as
    // that framing, with Hadoop's block decompressor stream and a decompressor of the block
    // format, fails with an exception other than an EOFException. A frame that fits the buffer
    // starts with the frame magic number
    for (boolean checksum : new boolean[] { false, true }) {
      for (int n : new int[] { 100, 200_000, 262_144, 262_145, 300_000, 1_000_000 }) {
        String what = "size " + n + " checksum " + checksum;
        ZstdCodec codec = codec(0, 3, checksum);
        byte[] in = data("text", n, n);
        byte[] c = compress(codec, codec.createCompressor(), in, n);
        boolean chunked = n > ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT;
        if (!chunked) {
          assertEquals(ZstdFormatTestUtil.MAGIC, ZstdFormatTestUtil.intLE(c, 0), what);
          continue;
        }
        Exception e = assertThrows(Exception.class, () -> {
          try (BlockDecompressorStream s = new BlockDecompressorStream(new ByteArrayInputStream(c),
            ZstdFormatTestUtil.blockCodec().createDecompressor(),
            ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT)) {
            new DataInputStream(s).readFully(new byte[n]);
          }
        }, what);
        assertFalse(e instanceof EOFException, what + ": " + e);
        assertEquals(0x184D2A50, ZstdFormatTestUtil.intLE(c, 0), what);
        assertEquals(0x502A4D18, ZstdFormatTestUtil.intBE(c, 0), what + ": as a block length");
        assertEquals(Integer.MIN_VALUE, ZstdFormatTestUtil.intBE(c, 4),
          what + ": as a chunk length");
        // and the readers of the frame format skip the skippable frame
        assertArrayEquals(in, decompress(codec, c), what + ": stream");
        assertArrayEquals(in, byteBuff(codec, c, n), what + ": ByteBuff");
        assertArrayEquals(in, Zstd.decompress(c, n), what + ": zstd-jni");
      }
    }
  }

  @Test
  public void testCompressorReuse() throws IOException {
    // A compressor writes frames in chunks and in one call, in turn, the same as a new one
    ZstdCodec codec = codec(4096, 3, true);
    Compressor reused = codec.createCompressor();
    for (int n : new int[] { 20_000, 1000, 9000, 4096, 50_000 }) {
      byte[] in = data("text", n, n);
      reused.reset();
      byte[] c = compress(codec, reused, in, n);
      assertArrayEquals(compress(codec, codec.createCompressor(), in, n), c, "size " + n);
      assertArrayEquals(in, decompress(codec, c));
    }
  }

  @Test
  public void testResetDiscardsOpenFrame() throws IOException {
    // A stream reset in the middle of a frame written in chunks starts a new frame
    ZstdCodec codec = codec(4096, 3, false);
    byte[] a = data("text", 10_000, 1);
    byte[] b = data("text", 9000, 2);
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    CompressionOutputStream out = codec.createOutputStream(baos, codec.createCompressor());
    out.write(a);
    out.resetState();
    baos.reset();
    out.write(b);
    out.finish();
    byte[] c = baos.toByteArray();
    assertEquals(Arrays.asList(-1L), frameContentSizes(c));
    assertArrayEquals(b, decompress(codec, c));
  }
}
