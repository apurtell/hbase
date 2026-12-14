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

import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.INPUT_PAD;
import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.OUTPUT_PAD;
import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.buff;
import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.checkDecompress;
import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.compress;
import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.streamDecompress;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressionCodec;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.Kind;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.util.ReflectionUtils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests the ByteBuff decompressors of the Java codecs: data written by each codec's compressor
 * stream must decompress, through the ByteBuff decompressor, to the same bytes the codec's
 * decompressor stream returns, from and into single and multi-buffer ByteBuffs on the heap and in
 * direct memory; the data must fill the output; malformed framing must be rejected with an
 * IOException; and the setting that allows the ByteBuff path must be honored.
 * <p>
 * All inputs are generated from fixed seeds.
 */
@Tag(SmallTests.TAG)
public class TestFramedByteBuffDecompressor {

  private static final long SEED = 0x4279746542756666L;

  /** The Java codecs with ByteBuff decompressors. */
  enum Codec {
    SNAPPY(SnappyCodec.class, SnappyCodec.SNAPPY_BUFFER_SIZE_KEY,
      SnappyCodec.SNAPPY_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY),
    LZ4(Lz4Codec.class, Lz4Codec.LZ4_BUFFER_SIZE_KEY,
      Lz4Codec.LZ4_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY),
    LZO(LzoCodec.class, LzoCodec.LZO_BUFFER_SIZE_KEY,
      LzoCodec.LZO_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY),
    ZSTD(ZstdCodec.class, ZstdCodec.ZSTD_BUFFER_SIZE_KEY,
      ZstdCodec.ZSTD_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY);

    final Class<? extends CompressionCodec> codecClass;
    final String bufferSizeKey;
    final String allowKey;

    Codec(Class<? extends CompressionCodec> codecClass, String bufferSizeKey, String allowKey) {
      this.codecClass = codecClass;
      this.bufferSizeKey = bufferSizeKey;
      this.allowKey = allowKey;
    }

    CompressionCodec newCodec(Configuration conf) {
      if (this == ZSTD && conf.get(ZstdFormat.ZSTD_FORMAT_KEY) == null) {
        // These tests are about the block framing; TestZstdByteBuffFrames covers the frame format
        conf = new Configuration(conf);
        conf.set(ZstdFormat.ZSTD_FORMAT_KEY, ZstdFormat.BLOCK);
      }
      return ReflectionUtils.newInstance(codecClass, conf);
    }

    CompressionCodec newCodec() {
      return newCodec(new Configuration(false));
    }

    ByteBuffDecompressor newByteBuffDecompressor(CompressionCodec codec) {
      return ((ByteBuffDecompressionCodec) codec).createByteBuffDecompressor();
    }
  }

  /** A few KB of text with repeats, as in a small block. */
  private static byte[] text(int size) {
    StringBuilder sb = new StringBuilder();
    Random rnd = new Random(SEED);
    String[] words = { "row", "family", "qualifier", "value", "timestamp", "region", "store" };
    while (sb.length() < size) {
      sb.append(words[rnd.nextInt(words.length)]).append('-').append(rnd.nextInt(1000))
        .append(rnd.nextBoolean() ? ' ' : '/');
    }
    return Arrays.copyOf(sb.toString().getBytes(StandardCharsets.UTF_8), size);
  }

  private static byte[] random(int size, long seed) {
    byte[] b = new byte[size];
    new Random(seed).nextBytes(b);
    return b;
  }

  private static byte[] repetitive(int size) {
    byte[] record = "0123456789abcdef-repeated-record-".getBytes(StandardCharsets.UTF_8);
    byte[] b = new byte[size];
    for (int i = 0; i < size; i++) {
      b[i] = record[i % record.length];
    }
    return b;
  }

  /** Inputs of different kinds and sizes. */
  private static List<byte[]> inputs() {
    List<byte[]> inputs = new ArrayList<>();
    inputs.add(new byte[0]);
    inputs.add(new byte[] { 42 });
    inputs.add(text(4000));
    inputs.add(text(64 * 1024));
    inputs.add(random(64 * 1024, SEED + 1));
    inputs.add(repetitive(64 * 1024));
    // Larger than the default buffer size, so one write becomes a block of several chunks
    inputs.add(text(700 * 1024));
    return inputs;
  }

  /**
   * Every codec, every input written in one write and in many small writes, read into every
   * combination of buffer kinds, gives the stream decompressor's result, and fails if the output
   * has room for more.
   */
  @Test
  public void testMatchesStreamDecompression() throws Exception {
    for (Codec c : Codec.values()) {
      CompressionCodec codec = c.newCodec();
      ByteBuffDecompressor decompressor = c.newByteBuffDecompressor(codec);
      int split = 0;
      for (byte[] data : inputs()) {
        for (int writeSize : new int[] { Integer.MAX_VALUE, 4096 }) {
          byte[] compressed = compress(codec, data, Math.min(writeSize, Math.max(1, data.length)));
          byte[] expected = streamDecompress(codec, compressed, data.length);
          assertArrayEquals(data, expected, c + ": stream round trip");
          for (Kind in : Kind.values()) {
            for (Kind out : Kind.values()) {
              String what = c + " length " + data.length + " write size " + writeSize + " from "
                + in + " to " + out;
              checkDecompress(decompressor, compressed, expected, in, out, 0, split++, what);
              assertNotFilledRejected(decompressor, compressed, expected.length, in, out, split++,
                what);
            }
          }
        }
      }
      decompressor.close();
    }
  }

  /** A small codec buffer size gives many blocks; the decompressor reads them all. */
  @Test
  public void testSmallBufferSize() throws Exception {
    for (Codec c : Codec.values()) {
      Configuration conf = new Configuration(false);
      conf.setInt(c.bufferSizeKey, 4096);
      CompressionCodec codec = c.newCodec(conf);
      ByteBuffDecompressor decompressor = c.newByteBuffDecompressor(codec);
      byte[] data = text(100 * 1024);
      for (int writeSize : new int[] { data.length, 1000, 3000 }) {
        byte[] compressed = compress(codec, data, writeSize);
        byte[] expected = streamDecompress(codec, compressed, data.length);
        assertArrayEquals(data, expected);
        for (Kind kind : new Kind[] { Kind.HEAP, Kind.DIRECT, Kind.MULTI_DIRECT }) {
          checkDecompress(decompressor, compressed, expected, kind, kind, 0, writeSize,
            c + " write size " + writeSize + " " + kind);
        }
      }
    }
  }

  /** Data written by one codec instance decompresses with a decompressor from another. */
  @Test
  public void testLargerWriterBufferSize() throws Exception {
    for (Codec c : Codec.values()) {
      Configuration conf = new Configuration(false);
      conf.setInt(c.bufferSizeKey, 1024 * 1024);
      byte[] data = text(900 * 1024);
      byte[] compressed = compress(c.newCodec(conf), data, data.length);
      // The reader's codec has the default, smaller, buffer size
      ByteBuffDecompressor decompressor = c.newByteBuffDecompressor(c.newCodec());
      for (Kind kind : new Kind[] { Kind.HEAP, Kind.DIRECT, Kind.MULTI_HEAP }) {
        checkDecompress(decompressor, compressed, data, kind, kind, 0, 1, c + " " + kind);
      }
    }
  }

  @Test
  public void testCapabilities() throws Exception {
    for (Codec c : Codec.values()) {
      ByteBuffDecompressor decompressor = c.newByteBuffDecompressor(c.newCodec());
      for (Kind in : Kind.values()) {
        for (Kind out : Kind.values()) {
          ByteBuff input = buff(in, new byte[16], 0, 0, 1);
          ByteBuff output = buff(out, new byte[16], 0, 0, 2);
          assertTrue(decompressor.canDecompress(output, input), c + " from " + in + " to " + out);
        }
      }
      // HBase does not hand out read-only buffers, but they cannot be written to
      ByteBuff readOnly = new SingleByteBuff(ByteBuffer.allocate(16).asReadOnlyBuffer());
      assertFalse(decompressor.canDecompress(readOnly, buff(Kind.HEAP, new byte[16], 0, 0, 1)),
        c + " to a read-only buffer");
    }
  }

  @Test
  public void testAllowSetting() throws Exception {
    ByteBuff heap = new SingleByteBuff(ByteBuffer.allocate(16));
    for (Codec c : Codec.values()) {
      ByteBuffDecompressionCodec codec = (ByteBuffDecompressionCodec) c.newCodec();
      Configuration off = new Configuration(false);
      off.setBoolean(c.allowKey, false);
      Compression.HFileDecompressionContext offContext =
        codec.getDecompressionContextFromConfiguration(off);
      Compression.HFileDecompressionContext onContext =
        codec.getDecompressionContextFromConfiguration(new Configuration(false));
      assertFalse(
        ((AircompressorHFileDecompressionContext) offContext).isAllowByteBuffDecompression());
      assertTrue(
        ((AircompressorHFileDecompressionContext) onContext).isAllowByteBuffDecompression());

      ByteBuffDecompressor decompressor = codec.createByteBuffDecompressor();
      assertSame(codec.getByteBuffDecompressorType(), decompressor.getClass());
      assertTrue(decompressor.canDecompress(heap, heap), c + ": allowed by default");
      decompressor.reinit(offContext);
      assertFalse(decompressor.canDecompress(heap, heap), c + ": not allowed by the context");
      decompressor.reinit(null);
      assertTrue(decompressor.canDecompress(heap, heap), c + ": no context means the default");
      decompressor.reinit(offContext);
      decompressor.reinit(onContext);
      assertTrue(decompressor.canDecompress(heap, heap), c + ": allowed by the context");
      assertThrows(IllegalArgumentException.class,
        () -> decompressor.reinit(new Compression.HFileDecompressionContext() {
          @Override
          public void close() {
          }

          @Override
          public long heapSize() {
            return 0;
          }
        }));

      // A codec configured with the setting off creates decompressors with it off by default
      ByteBuffDecompressor offByDefault =
        ((ByteBuffDecompressionCodec) c.newCodec(off)).createByteBuffDecompressor();
      assertFalse(offByDefault.canDecompress(heap, heap), c + ": off in the codec configuration");
      offByDefault.reinit(null);
      assertFalse(offByDefault.canDecompress(heap, heap), c + ": off in the codec configuration");
      offByDefault.reinit(onContext);
      assertTrue(offByDefault.canDecompress(heap, heap), c + ": allowed by the context");
    }
  }

  /**
   * Checks that decompression into an output with room for more than the data fails with an
   * IOException and leaves the positions of both buffers unchanged.
   */
  private static void assertNotFilledRejected(ByteBuffDecompressor decompressor, byte[] compressed,
    int length, Kind inKind, Kind outKind, int split, String what) {
    for (int extra : new int[] { 1, 13 }) {
      ByteBuff input = buff(inKind, compressed, INPUT_PAD, 5, split);
      ByteBuff output = buff(outKind, new byte[length + extra], OUTPUT_PAD, 9, split + 1);
      assertThrows(IOException.class,
        () -> decompressor.decompress(output, input, compressed.length),
        what + ": output " + extra + " bytes longer than the data");
      assertEquals(INPUT_PAD, input.position(), what + ": input position");
      assertEquals(OUTPUT_PAD, output.position(), what + ": output position");
    }
  }

  /** Writes the block framing: an uncompressed length followed by chunks. */
  private static final class Framing {
    private final ByteArrayOutputStream baos = new ByteArrayOutputStream();
    private final DataOutputStream out = new DataOutputStream(baos);

    Framing block(int uncompressedLength) throws IOException {
      out.writeInt(uncompressedLength);
      return this;
    }

    Framing chunk(byte[] chunk) throws IOException {
      return chunk(chunk.length, chunk);
    }

    Framing chunk(int length, byte[] chunk) throws IOException {
      out.writeInt(length);
      out.write(chunk);
      return this;
    }

    Framing raw(byte[] b) throws IOException {
      out.write(b);
      return this;
    }

    byte[] bytes() throws IOException {
      out.flush();
      return baos.toByteArray();
    }
  }

  /**
   * Returns the single chunk the codec writes for the data: the codec's own format, without the
   * framing.
   */
  private static byte[] chunkOf(Codec c, byte[] data) throws IOException {
    byte[] framed = compress(c.newCodec(), data, data.length);
    ByteBuffer bb = ByteBuffer.wrap(framed);
    assertEquals(data.length, bb.getInt());
    int length = bb.getInt();
    assertEquals(framed.length, 8 + length, "expected a single chunk");
    return Arrays.copyOfRange(framed, 8, framed.length);
  }

  /**
   * Checks that decompression fails with an IOException, for every buffer kind, and leaves the
   * positions of both buffers unchanged.
   */
  private static void assertRejected(ByteBuffDecompressor decompressor, byte[] compressed,
    int inputLength, int outputSpace, String what) {
    for (Kind kind : Kind.values()) {
      Kind outKind = kind.isMulti() ? Kind.DIRECT : Kind.MULTI_HEAP;
      ByteBuff input = buff(kind, compressed, INPUT_PAD, 4, 3);
      ByteBuff output = buff(outKind, new byte[outputSpace], OUTPUT_PAD, 0, 4);
      assertThrows(IOException.class, () -> decompressor.decompress(output, input, inputLength),
        what + " " + kind);
      assertEquals(INPUT_PAD, input.position(), what + " " + kind + ": input position");
      assertEquals(OUTPUT_PAD, output.position(), what + " " + kind + ": output position");
    }
  }

  @Test
  public void testMalformedFraming() throws Exception {
    byte[] data = text(5000);
    for (Codec c : Codec.values()) {
      ByteBuffDecompressor decompressor = c.newByteBuffDecompressor(c.newCodec());
      byte[] chunk = chunkOf(c, data);
      byte[] valid = new Framing().block(data.length).chunk(chunk).bytes();
      for (Kind kind : Kind.values()) {
        checkDecompress(decompressor, valid, data, kind, kind, 0, 5, c + " valid " + kind);
      }
      // A valid block followed by an empty block, as a stream finished after a large write ends
      byte[] trailingEmpty = new Framing().block(data.length).chunk(chunk).block(0).bytes();
      checkDecompress(decompressor, trailingEmpty, data, Kind.HEAP, Kind.DIRECT, 0, 6,
        c + " trailing empty block");
      // As for the stream, an empty block ends the data, and what follows it is not read
      CompressionCodec codec = c.newCodec();
      byte[] afterEnd =
        new Framing().block(data.length).chunk(chunk).block(0).raw(random(50, SEED + 4)).bytes();
      assertArrayEquals(data, streamDecompress(codec, afterEnd, data.length),
        c + " stream: bytes after an empty block");
      for (Kind kind : Kind.values()) {
        checkDecompress(decompressor, afterEnd, data, kind, kind, 0, 8,
          c + " bytes after an empty block " + kind);
        checkDecompress(decompressor, new Framing().block(0).raw(chunk).bytes(), new byte[0], kind,
          kind, 0, 9, c + " empty block first " + kind);
      }
      // As for the stream, a chunk of length zero is skipped
      byte[] emptyChunks = new Framing().block(data.length).chunk(0, new byte[0]).chunk(chunk)
        .chunk(0, new byte[0]).block(0).bytes();
      assertArrayEquals(data, streamDecompress(codec, emptyChunks, data.length),
        c + " stream: chunks of length zero");
      for (Kind kind : Kind.values()) {
        checkDecompress(decompressor, emptyChunks, data, kind, kind, 0, 10,
          c + " chunks of length zero " + kind);
      }
      // Two blocks
      byte[] twoBlocks =
        new Framing().block(data.length).chunk(chunk).block(data.length).chunk(chunk).bytes();
      byte[] twice = new byte[2 * data.length];
      System.arraycopy(data, 0, twice, 0, data.length);
      System.arraycopy(data, 0, twice, data.length, data.length);
      checkDecompress(decompressor, twoBlocks, twice, Kind.DIRECT, Kind.MULTI_HEAP, 0, 7,
        c + " two blocks");

      String p = c + ": ";
      // Every truncation of a single block
      for (int len = 1; len < valid.length; len++) {
        assertRejected(decompressor, Arrays.copyOf(valid, len), len, data.length,
          p + "truncated to " + len);
      }
      // The second of two blocks truncated
      for (int len : new int[] { valid.length + 1, valid.length + 4, valid.length + 7,
        twoBlocks.length - 1 }) {
        assertRejected(decompressor, Arrays.copyOf(twoBlocks, len), len, 2 * data.length,
          p + "second block truncated to " + len);
      }
      // The given input length is negative or larger than the input
      assertRejected(decompressor, valid, -1, data.length, p + "negative input length");
      assertRejected(decompressor, valid, valid.length + 5, data.length, p + "input too short");
      // Block lengths
      assertRejected(decompressor, new Framing().block(-1).chunk(chunk).bytes(), valid.length,
        data.length, p + "negative block length");
      assertRejected(decompressor, new Framing().block(Integer.MIN_VALUE).chunk(chunk).bytes(),
        valid.length, data.length, p + "negative block length");
      assertRejected(decompressor, valid, valid.length, data.length - 1,
        p + "block larger than the output space");
      // The data must fill the output
      assertRejected(decompressor, valid, valid.length, data.length + 1,
        p + "data shorter than the output space");
      assertRejected(decompressor, new Framing().block(0).raw(chunk).bytes(), valid.length,
        data.length, p + "empty block first");
      assertRejected(decompressor, new Framing().block(data.length).chunk(chunk).block(0).bytes(),
        valid.length + 4, 2 * data.length, p + "empty block before the data fills the output");
      assertRejected(decompressor, new Framing().block(Integer.MAX_VALUE).chunk(chunk).bytes(),
        valid.length, data.length, p + "block larger than the output space");
      assertRejected(decompressor, new Framing().block(data.length - 1).chunk(chunk).bytes(),
        valid.length, data.length + 100, p + "chunk larger than its block");
      assertRejected(decompressor, new Framing().block(data.length + 1).chunk(chunk).bytes(),
        valid.length, data.length + 100, p + "block longer than its chunks");
      // Chunk lengths
      assertRejected(decompressor, new Framing().block(data.length).chunk(0, new byte[0]).bytes(),
        8, data.length, p + "only a chunk of length zero");
      assertRejected(decompressor, new Framing().block(data.length).chunk(-1, chunk).bytes(),
        valid.length, data.length, p + "negative chunk length");
      assertRejected(decompressor,
        new Framing().block(data.length).chunk(Integer.MIN_VALUE, chunk).bytes(), valid.length,
        data.length, p + "negative chunk length");
      assertRejected(decompressor,
        new Framing().block(data.length).chunk(chunk.length + 1, chunk).bytes(), valid.length,
        data.length, p + "chunk longer than the input");
      assertRejected(decompressor,
        new Framing().block(data.length).chunk(Integer.MAX_VALUE, chunk).bytes(), valid.length,
        data.length, p + "chunk longer than the input");
      assertRejected(decompressor,
        new Framing().block(data.length).chunk(chunk.length - 1, chunk).bytes(), valid.length,
        data.length, p + "chunk shorter than its content");
      // A chunk that is not in the codec's format
      assertRejected(decompressor,
        new Framing().block(data.length).chunk(random(chunk.length, SEED + 2)).bytes(),
        valid.length, data.length, p + "random chunk");
      // A block header that is not followed by a chunk
      assertRejected(decompressor, new Framing().block(data.length).raw(new byte[3]).bytes(), 7,
        data.length, p + "partial chunk header");
    }
  }

  /**
   * Random corruption of the framing and of the chunks: decompression either fails with an
   * IOException or fills the output, never anything else.
   */
  @Test
  public void testCorruptedInput() throws Exception {
    byte[] data = text(20000);
    Random rnd = new Random(SEED + 3);
    for (Codec c : Codec.values()) {
      CompressionCodec codec = c.newCodec();
      ByteBuffDecompressor decompressor = c.newByteBuffDecompressor(codec);
      byte[] valid = compress(codec, data, 3000);
      for (int trial = 0; trial < 500; trial++) {
        byte[] corrupt = valid.clone();
        int changes = 1 + rnd.nextInt(3);
        for (int i = 0; i < changes; i++) {
          // Favor the framing at the start, but corrupt anywhere
          int at = rnd.nextBoolean()
            ? rnd.nextInt(Math.min(16, corrupt.length))
            : rnd.nextInt(corrupt.length);
          corrupt[at] = (byte) rnd.nextInt(256);
        }
        Kind kind = Kind.values()[trial % Kind.values().length];
        Kind outKind = Kind.values()[(trial / 4) % Kind.values().length];
        ByteBuff input = buff(kind, corrupt, INPUT_PAD, 0, trial);
        ByteBuff output = buff(outKind, new byte[data.length], OUTPUT_PAD, 0, trial + 1);
        try {
          int n = decompressor.decompress(output, input, corrupt.length);
          assertEquals(data.length, n, c + " trial " + trial);
          assertEquals(OUTPUT_PAD + n, output.position());
        } catch (IOException e) {
          assertEquals(INPUT_PAD, input.position());
          assertEquals(OUTPUT_PAD, output.position());
        }
      }
    }
  }
}
