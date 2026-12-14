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

import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.blockCodec;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.codec;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.compress;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.concat;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.data;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.decompress;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.frameCodec;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.frameContentSizes;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.intBE;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.intLE;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.skippable;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.zstdJniStream;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.CompressionTestBase;
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.BlockDecompressorStream;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The two formats of {@link ZstdCodec} on the codec's streams and with its compressor and
 * decompressor objects: what each setting writes, that every reader reads both, that other
 * Zstandard implementations read the frames it writes and it reads theirs, and how detection treats
 * data that is in neither format.
 */
@Tag(SmallTests.TAG)
public class TestZstdCodecFormats extends CompressionTestBase {

  private static final int[] SIZES =
    { 0, 1, 3, 4, 5, 100, 4096, 65536, 262143, 262144, 262145, 700_000 };

  private static void assertRoundTrip(byte[] expected, byte[] compressed) throws IOException {
    assertArrayEquals(expected, decompress(frameCodec(), compressed), "frame codec reading");
    assertArrayEquals(expected, decompress(blockCodec(), compressed), "block codec reading");
  }

  @Test
  public void testDefaultWritesBlockFormat() throws Exception {
    ZstdCodec[] defaults = { new ZstdCodec(), new ZstdCodec() };
    defaults[1].setConf(new Configuration(false));
    for (ZstdCodec codec : defaults) {
      assertFalse(codec.isWritingFrames());
      for (int n : SIZES) {
        byte[] in = data(n, n);
        byte[] c = compress(codec, in);
        // The block format: one write is one block, which starts with its uncompressed length,
        // never a frame magic number
        assertEquals(n, intBE(c, 0), "size " + n);
        assertFalse(ZstdFormat.isFrameFormat(intBE(c, 0)), "size " + n);
        assertArrayEquals(compress(blockCodec(), in), c, "size " + n);
        assertRoundTrip(in, c);
      }
    }
  }

  @Test
  public void testFrameFormatSetting() throws Exception {
    ZstdCodec codec = frameCodec();
    assertTrue(codec.isWritingFrames());
    for (int n : SIZES) {
      byte[] in = data(n, n);
      byte[] c = compress(codec, in);
      int buffer = ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT;
      if (n == 0) {
        assertArrayEquals(ZstdFrameCompressorStream.emptyFrame(), c);
      } else if (n <= buffer) {
        assertEquals(ZstdFormatTestUtil.MAGIC, intLE(c, 0), "size " + n);
      } else {
        // A frame written in chunks follows the skippable frame
        byte[] prefix = ZstdFrameCompressorStream.chunkedFramePrefix();
        assertArrayEquals(prefix, Arrays.copyOf(c, prefix.length), "size " + n);
        assertEquals(ZstdFormatTestUtil.MAGIC, intLE(c, prefix.length), "size " + n);
      }
      // One frame, recording its content size when the data fits the buffer
      List<Long> sizes = frameContentSizes(c);
      assertEquals(Arrays.asList(n <= buffer ? (long) n : -1L), sizes, "size " + n);
      assertRoundTrip(in, c);
      // libzstd reads it as a Zstandard stream
      try (InputStream zin = new ZstdInputStream(new ByteArrayInputStream(c))) {
        assertArrayEquals(in, ZstdFormatTestUtil.readAll(zin), "zstd-jni reading size " + n);
      }
    }
  }

  @Test
  public void testBlockFormatSetting() throws Exception {
    ZstdCodec codec = blockCodec();
    for (int n : SIZES) {
      byte[] in = data(n, n);
      byte[] c = compress(codec, in);
      // One write is one block, which starts with its uncompressed length
      assertEquals(n, intBE(c, 0), "size " + n);
      assertRoundTrip(in, c);
      // Hadoop's block decompressor stream reads it
      try (CompressionInputStream bin = new BlockDecompressorStream(new ByteArrayInputStream(c),
        codec.createDecompressor(), 256 * 1024)) {
        assertArrayEquals(in, ZstdFormatTestUtil.readAll(bin), "size " + n);
      }
    }
  }

  @Test
  public void testBlockFormatCodecStreams() throws Exception {
    codecSmallTest(blockCodec());
    codecLargeTest(blockCodec(), 2);
    codecSmallOutputBufferTest(blockCodec());
    codecSmallOutputBufferTest(frameCodec());
  }

  @Test
  public void testLevels() throws Exception {
    byte[] in = data(300_000, 7);
    for (int level : new int[] { -7, -5, -1, 1, 2, 3, 4, 5, 6, 7, 9, 12, 13, 15, 16, 17, 19, 22 }) {
      for (String format : new String[] { ZstdFormat.FRAME, ZstdFormat.BLOCK }) {
        byte[] c = compress(codec(format, 0, level), in);
        assertRoundTrip(in, c);
        if (format.equals(ZstdFormat.FRAME)) {
          assertArrayEquals(in, Zstd.decompress(c, in.length), "zstd-jni, level " + level);
        }
      }
    }
  }

  @Test
  public void testFrameSize() throws Exception {
    // One frame per finish: with its content size when the data fits the frame size, written in
    // chunks without content size when there is more
    ZstdCodec codec = codec(ZstdFormat.FRAME, 4096, 3);
    byte[] in = data(10_000, 3);
    // Written in pieces that do not align with the chunks
    byte[] c = compress(codec, Arrays.copyOfRange(in, 0, 1000), Arrays.copyOfRange(in, 1000, 9000),
      Arrays.copyOfRange(in, 9000, 10_000));
    assertEquals(Arrays.asList(-1L), frameContentSizes(c));
    assertRoundTrip(in, c);
    assertArrayEquals(in,
      ZstdFormatTestUtil.readAll(new ZstdInputStream(new ByteArrayInputStream(c))));
    for (int n : new int[] { 4095, 4096 }) {
      c = compress(codec, Arrays.copyOf(in, n));
      assertEquals(Arrays.asList((long) n), frameContentSizes(c));
      assertRoundTrip(Arrays.copyOf(in, n), c);
    }
    for (int n : new int[] { 4097, 8192, 8193 }) {
      c = compress(codec, Arrays.copyOf(in, n));
      assertEquals(Arrays.asList(-1L), frameContentSizes(c));
      assertRoundTrip(Arrays.copyOf(in, n), c);
    }
  }

  /**
   * In the block format a buffer size whose largest block holds no input is refused when the stream
   * is created, and the smallest size that works writes data that reads back. The frame format
   * works at those sizes.
   */
  @Test
  public void testBlockFormatRefusesBufferTooSmallForABlock() throws Exception {
    byte[] in = data(300, 4);
    for (int bufferSize : new int[] { 1, 2, 37, 38 }) {
      String what = "buffer " + bufferSize;
      ZstdCodec block = codec(ZstdFormat.BLOCK, bufferSize, 3);
      IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> block.createOutputStream(new ByteArrayOutputStream()), what);
      assertTrue(e.getMessage().contains(String.valueOf(bufferSize)), e.toString());
      assertTrue(e.getMessage().contains("39"), e.toString());
      Compressor compressor = block.createCompressor();
      e = assertThrows(IllegalArgumentException.class,
        () -> new ZstdBlockCompressorStream(new ByteArrayOutputStream(), compressor, bufferSize,
          CompressionUtil.compressionOverhead(bufferSize)),
        what);
      assertTrue(e.getMessage().contains(String.valueOf(bufferSize)), e.toString());
      assertRoundTrip(in, compress(codec(ZstdFormat.FRAME, bufferSize, 3), in));
    }
    ZstdCodec block = codec(ZstdFormat.BLOCK, 39, 3);
    assertArrayEquals(in, decompress(block, compress(block, in)));
    assertArrayEquals(in, decompress(blockCodec(), compress(block, in)));
  }

  @Test
  public void testFinishAndResetState() throws Exception {
    ZstdCodec codec = frameCodec();
    byte[] a = data(1000, 1);
    byte[] b = data(2000, 2);
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    Compressor compressor = codec.createCompressor();
    CompressionOutputStream out = codec.createOutputStream(baos, compressor);
    out.write(a);
    out.flush();
    // As with Hadoop's codec, flush does not complete a frame
    assertEquals(0, baos.size());
    out.finish();
    int first = baos.size();
    assertTrue(first > 0);
    // Finishing again writes nothing, and writing is refused until the state is reset
    out.finish();
    assertEquals(first, baos.size());
    assertThrows(IOException.class, () -> out.write(b));
    out.resetState();
    out.write(b);
    out.finish();
    int second = baos.size();
    out.resetState();
    // A finish with no data since the reset writes an empty frame, as Hadoop's codec does
    out.finish();
    assertEquals(second + ZstdFrameCompressorStream.emptyFrame().length, baos.size());
    out.close();
    byte[] c = baos.toByteArray();
    assertEquals(Arrays.asList(1000L, 2000L, 0L), frameContentSizes(c));
    assertRoundTrip(concat(a, b), c);
    // resetState discards data not yet in a frame
    baos.reset();
    CompressionOutputStream out2 = codec.createOutputStream(baos, codec.createCompressor());
    out2.write(a);
    out2.resetState();
    out2.write(b);
    out2.close();
    assertRoundTrip(b, baos.toByteArray());
  }

  @Test
  public void testOneCompressorForBothFormats() throws Exception {
    // A pooled compressor serves streams of either format
    Compressor compressor = frameCodec().createCompressor();
    byte[] in = data(100_000, 9);
    for (ZstdCodec codec : new ZstdCodec[] { frameCodec(), blockCodec(), frameCodec() }) {
      compressor.reset();
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      try (CompressionOutputStream out = codec.createOutputStream(baos, compressor)) {
        out.write(in);
      }
      assertRoundTrip(in, baos.toByteArray());
    }
  }

  @Test
  public void testOneDecompressorForBothFormats() throws Exception {
    // A pooled decompressor serves streams of either format, and keeps the frame decoder
    ZstdCodec codec = frameCodec();
    Decompressor d = codec.createDecompressor();
    byte[] small = data(5000, 1);
    byte[] large = data(3_000_000, 2);
    byte[][] inputs = { small, large, small, large, small };
    for (int i = 0; i < inputs.length; i++) {
      for (ZstdCodec writer : new ZstdCodec[] { frameCodec(), blockCodec() }) {
        d.reset();
        assertArrayEquals(inputs[i], decompress(codec, d, compress(writer, inputs[i])));
      }
      d.reset();
      // A large window, from a streaming compressor at level 22
      assertArrayEquals(inputs[i], decompress(codec, d, zstdJniStream(inputs[i], 22, false)));
    }
  }

  @Test
  public void testResetReleasesFrameDecoderBuffers() throws Exception {
    // A pooled decompressor that read a frame with a large window keeps at most the retained
    // amount once reset, as the codec pool resets it when it is returned
    ZstdCodec codec = frameCodec();
    ZstdCodec.HadoopZstdDecompressor d =
      (ZstdCodec.HadoopZstdDecompressor) codec.createDecompressor();
    byte[] in = data(6_000_000, 3);
    // Streamed at level 19, with an 8 MiB window and no content size, so the decoder holds its
    // window buffer until the window is full
    assertArrayEquals(in, decompress(codec, d, zstdJniStream(in, 19, false)));
    long used = d.getStreamDecoder().bufferCapacity();
    assertTrue(used > 4L * ZstdCodec.STREAM_DECODER_RETAINED_BUFFER, "used " + used);
    d.reset();
    long kept = d.getStreamDecoder().bufferCapacity();
    assertTrue(kept <= 2L * ZstdCodec.STREAM_DECODER_RETAINED_BUFFER, "kept " + kept);
    // and it reads the next stream after the reset
    assertArrayEquals(in, decompress(codec, d, zstdJniStream(in, 19, false)));
    byte[] small = data(10_000, 4);
    d.reset();
    assertArrayEquals(small, decompress(codec, d, compress(frameCodec(), small)));
  }

  @Test
  public void testReadsStreamingFrames() throws Exception {
    // Frames without a content size, with windows as Hadoop's native codec writes them
    byte[] in = data(1_500_000, 11);
    for (int level : new int[] { -5, 1, 3, 9, 19, 20, 22 }) {
      for (boolean checksum : new boolean[] { false, true }) {
        byte[] c = zstdJniStream(in, level, checksum);
        assertEquals(Collections.singletonList(-1L), frameContentSizes(c));
        assertRoundTrip(in, c);
      }
    }
  }

  @Test
  public void testConcatenatedAndSkippableFrames() throws Exception {
    byte[] a = data(5000, 1);
    byte[] b = data(7000, 2);
    byte[] fa = Zstd.compress(a, 3);
    byte[] fb = zstdJniStream(b, 1, true);
    byte[] empty = Zstd.compress(new byte[0], 3);
    assertArrayEquals(ZstdFrameCompressorStream.emptyFrame(), empty);
    byte[] s0 = skippable(0, "skippable".getBytes(StandardCharsets.US_ASCII));
    byte[] s15 = skippable(15, new byte[70_000]);
    byte[] sEmpty = skippable(7, new byte[0]);
    assertRoundTrip(concat(a, b), concat(fa, fb));
    assertRoundTrip(concat(a, b, a, b), concat(fa, fb, fa, fb));
    assertRoundTrip(a, concat(s0, fa));
    assertRoundTrip(concat(a, b), concat(fa, s15, fb));
    assertRoundTrip(a, concat(fa, sEmpty));
    assertRoundTrip(new byte[0], s0);
    assertRoundTrip(new byte[0], concat(s15, sEmpty));
    assertRoundTrip(new byte[0], empty);
    assertRoundTrip(concat(a, b), concat(empty, fa, empty, empty, fb, empty));
  }

  @Test
  public void testEmptyAndShortInput() throws Exception {
    for (ZstdCodec codec : new ZstdCodec[] { frameCodec(), blockCodec() }) {
      // Empty data decompresses to nothing in both formats
      assertArrayEquals(new byte[0], decompress(codec, new byte[0]));
      // One to three bytes are too short for either format
      for (byte[] in : new byte[][] { { 0 }, { 0, 0 }, { 0x28, (byte) 0xB5, 0x2F },
        { 0x50, 0x2A, 0x4D } }) {
        assertThrows(EOFException.class, () -> decompress(codec, in), Arrays.toString(in));
      }
    }
  }

  @Test
  public void testTruncatedAndTrailingData() throws Exception {
    byte[] a = data(5000, 1);
    byte[] fa = Zstd.compress(a, 3);
    ZstdCodec codec = frameCodec();
    // The magic number alone, or a frame cut short
    assertThrows(EOFException.class, () -> decompress(codec, Arrays.copyOf(fa, 4)));
    assertThrows(EOFException.class, () -> decompress(codec, Arrays.copyOf(fa, fa.length - 1)));
    assertThrows(EOFException.class,
      () -> decompress(codec, Arrays.copyOf(skippable(0, new byte[100]), 50)));
    // Bytes after the last frame that are not a frame
    assertThrows(EOFException.class, () -> decompress(codec, concat(fa, new byte[] { 1, 2, 3 })));
    assertThrows(IOException.class, () -> decompress(codec, concat(fa, new byte[4])));
    assertThrows(IOException.class,
      () -> decompress(codec, concat(fa, new byte[] { 0, 0, 0, 5, 0, 0, 0, 1, 0 })));
  }

  @Test
  public void testInvalidFrames() throws Exception {
    ZstdCodec codec = frameCodec();
    byte[] a = data(5000, 1);
    try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
      ctx.setLevel(3);
      ctx.setChecksum(true);
      byte[] c = ctx.compress(a);
      assertRoundTrip(a, c);
      c[c.length - 1] ^= 1;
      assertThrows(IOException.class, () -> decompress(codec, c));
    }
    // A frame that needs a dictionary, as the zstd-jni codec writes with one configured
    byte[] fd = Zstd.compressUsingDict(a, ZstdFormatTestUtil.trainedDictionary(), 3);
    IOException e = assertThrows(IOException.class, () -> decompress(codec, fd));
    assertTrue(String.valueOf(e.getCause()).contains("dictionar"), String.valueOf(e.getCause()));
  }

  @Test
  public void testBlockLengthLimit() throws Exception {
    ZstdCodec codec = frameCodec();
    byte[] chunk = Zstd.compress(data(100, 1), 3);
    // Block lengths of the limit or more, including ones whose bytes resemble the frame magic, are
    // refused as the first length of a stream
    for (int length : new int[] { ZstdFormat.MAX_BLOCK_LENGTH, 0x28B52FFC, 0x28B52FFE, 0x28B500FD,
      0x4D2A4D18, 0x602A4D18, 0x7FFFFFFF, -1, 0x80000000 }) {
      byte[] in = new byte[8 + chunk.length];
      in[0] = (byte) (length >>> 24);
      in[1] = (byte) (length >>> 16);
      in[2] = (byte) (length >>> 8);
      in[3] = (byte) length;
      in[7] = (byte) chunk.length;
      System.arraycopy(chunk, 0, in, 8, chunk.length);
      IOException e = assertThrows(IOException.class, () -> decompress(codec, in));
      assertTrue(e.getMessage().contains("block length"), e.getMessage());
    }
  }

  @Test
  public void testBlockLengthResemblingMagic() throws Exception {
    // A valid block whose length field holds the first three bytes of the frame magic, shifted
    int n = 0x0028B52F;
    byte[] in = data(n, 1);
    byte[] c = compress(blockCodec(), in);
    assertEquals(0x00, c[0]);
    assertEquals(0x28, c[1]);
    assertEquals((byte) 0xB5, c[2]);
    assertEquals(0x2F, c[3]);
    assertRoundTrip(in, c);
  }

  @Test
  public void testZeroLengthBlocksAndChunks() throws Exception {
    ZstdCodec codec = frameCodec();
    byte[] a = data(1000, 1);
    byte[] fa = Zstd.compress(a, 3);
    // An empty block format stream, as the block format writes for no data
    assertArrayEquals(new byte[4], compress(blockCodec()));
    assertArrayEquals(new byte[0], decompress(codec, new byte[4]));
    // A block whose data follows a chunk of length zero, which is skipped
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(baos);
    out.writeInt(a.length);
    out.writeInt(0);
    out.writeInt(fa.length);
    out.write(fa);
    out.flush();
    assertArrayEquals(a, decompress(codec, baos.toByteArray()));
  }

  @Test
  public void testLargeWritesSplitIntoBlocks() throws Exception {
    ZstdCodec codec = blockCodec();
    byte[] in = data(1_000_000, 4);
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (CompressionOutputStream out = new ZstdBlockCompressorStream(baos, codec.createCompressor(),
      65536, 65536 / 6 + 32, 300_000)) {
      out.write(in);
    }
    byte[] c = baos.toByteArray();
    // The first block holds the first piece
    assertEquals(300_000, intBE(c, 0));
    assertRoundTrip(in, c);
    try (CompressionInputStream bin =
      new BlockDecompressorStream(new ByteArrayInputStream(c), codec.createDecompressor(), 65536)) {
      assertArrayEquals(in, ZstdFormatTestUtil.readAll(bin));
    }
  }

  @Test
  public void testReadsPiecewise() throws Exception {
    // Reads of one byte and of odd sizes, through both formats
    byte[] in = data(600_000, 6);
    for (byte[] c : new byte[][] { compress(frameCodec(), in), compress(blockCodec(), in),
      zstdJniStream(in, 3, true) }) {
      ZstdCodec codec = frameCodec();
      try (CompressionInputStream cin =
        codec.createInputStream(new ByteArrayInputStream(c), codec.createDecompressor())) {
        byte[] out = new byte[in.length];
        int off = 0;
        int[] pieces = { 1, 7, 4093, 1, 65536, 3 };
        for (int i = 0; off < out.length; i++) {
          int want = Math.min(pieces[i % pieces.length], out.length - off);
          if (want == 1) {
            int x = cin.read();
            assertTrue(x >= 0);
            out[off++] = (byte) x;
          } else {
            int r = cin.read(out, off, want);
            assertTrue(r > 0);
            off += r;
          }
        }
        assertEquals(-1, cin.read());
        assertArrayEquals(in, out);
      }
    }
  }

  @Test
  public void testSegmentedInput() throws Exception {
    // As WAL value compression reads: one stream over values whose bytes arrive one value at a
    // time, the underlying stream reporting its end between values
    for (ZstdCodec writer : new ZstdCodec[] { frameCodec(), blockCodec() }) {
      byte[][] values = new byte[40][];
      byte[][] compressed = new byte[values.length][];
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      CompressionOutputStream out = writer.createOutputStream(baos, writer.createCompressor());
      for (int i = 0; i < values.length; i++) {
        values[i] = data(i == 7 ? 300_000 : 1 + i * 97, i);
        out.write(values[i]);
        out.finish();
        out.resetState();
        compressed[i] = baos.toByteArray();
        baos.reset();
      }
      out.close();
      SegmentStream segments = new SegmentStream();
      ZstdCodec reader = frameCodec();
      CompressionInputStream in = reader.createInputStream(segments, reader.createDecompressor());
      for (int i = 0; i < values.length; i++) {
        segments.set(compressed[i]);
        byte[] v = new byte[values[i].length];
        int off = 0;
        while (off < v.length) {
          int r = in.read(v, off, v.length - off);
          assertTrue(r > 0, "value " + i);
          off += r;
        }
        assertArrayEquals(values[i], v, "value " + i);
        // A value of more than the buffer size leaves the block format's zero length behind
        int left = segments.available();
        assertTrue(left == 0 || left == 4 && !writer.isWritingFrames(),
          "value " + i + " left " + left);
        segments.skip(left);
      }
      in.close();
    }
  }

  @Test
  public void testBlockFormatReadAsHadoopReadsIt() throws Exception {
    // Block format data, read by this codec and by Hadoop's block decompressor stream with the
    // same decompressor class, gives the same results read for read, including at the end of the
    // data, after a block of length zero, and when the data is truncated
    ZstdCodec small = codec(ZstdFormat.BLOCK, 4096, 3);
    byte[] a = data(1000, 1);
    byte[] fa = Zstd.compress(a, 3);
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    DataOutputStream dout = new DataOutputStream(baos);
    dout.writeInt(a.length);
    dout.writeInt(0);
    dout.writeInt(fa.length);
    dout.write(fa);
    dout.flush();
    byte[] zeroChunk = baos.toByteArray();
    byte[] multi = compress(small, data(100_000, 2));
    byte[] large = compress(blockCodec(), data(1_000_000, 3));
    List<byte[]> inputs = new ArrayList<>();
    for (int n : new int[] { 0, 1, 1000, 65536, 65537, 300_000 }) {
      inputs.add(compress(blockCodec(), data(n, n)));
    }
    inputs.add(multi);
    inputs.add(large);
    inputs.add(zeroChunk);
    inputs.add(concat(multi, new byte[4], zeroChunk));
    inputs.add(concat(zeroChunk, new byte[4]));
    inputs.add(compress(small, data(5000, 5), data(70_000, 6)));
    for (byte[] c : new byte[][] { multi, large }) {
      inputs.add(Arrays.copyOf(c, c.length - 1));
      inputs.add(Arrays.copyOf(c, c.length - 5));
      inputs.add(Arrays.copyOf(c, 6));
      inputs.add(Arrays.copyOf(c, 10));
    }
    int[] pieces = { 1, 7, 4093, 65536, 3, 300_000 };
    for (int i = 0; i < inputs.size(); i++) {
      byte[] c = inputs.get(i);
      List<String> expected;
      try (CompressionInputStream hadoop = new BlockDecompressorStream(new ByteArrayInputStream(c),
        small.createDecompressor(), BlockDecompressorStreams.INITIAL_BUFFER_SIZE)) {
        expected = readTrace(hadoop, pieces);
      }
      ZstdCodec reader = frameCodec();
      try (CompressionInputStream ours =
        reader.createInputStream(new ByteArrayInputStream(c), reader.createDecompressor())) {
        assertEquals(expected, readTrace(ours, pieces), "input " + i);
      }
    }
  }

  /**
   * Reads to the end and twice more, and returns each read's result, the data read and what
   * available() reported after it.
   */
  private static List<String> readTrace(InputStream in, int[] pieces) throws IOException {
    List<String> trace = new ArrayList<>();
    byte[] buf = new byte[300_000];
    int ends = 0;
    for (int i = 0; ends < 3; i++) {
      int want = pieces[i % pieces.length];
      int r;
      String data;
      if (want == 1) {
        r = in.read();
        data = r < 0 ? "" : Integer.toString(r);
        r = r < 0 ? -1 : 1;
      } else {
        r = in.read(buf, 0, want);
        data = r <= 0 ? "" : Integer.toHexString(Arrays.hashCode(Arrays.copyOf(buf, r)));
      }
      if (r < 0) {
        ends++;
      }
      trace.add(r + ":" + data + ":" + in.available());
    }
    return trace;
  }

  @Test
  public void testLaterBlockAndChunkLengthsChecked() throws Exception {
    ZstdCodec codec = frameCodec();
    byte[] a = data(1000, 1);
    byte[] block = compress(blockCodec(), a);
    // Frame format data after block format data in one stream: its magic is read as a block
    // length, which is refused rather than read as a block
    IOException e =
      assertThrows(IOException.class, () -> decompress(codec, concat(block, compress(codec, a))));
    assertTrue(e.getMessage().contains("block length"), e.getMessage());
    // A later block length of the limit or more
    byte[] tooLong = new byte[4];
    tooLong[0] = (byte) (ZstdFormat.MAX_BLOCK_LENGTH >>> 24);
    e = assertThrows(IOException.class, () -> decompress(codec, concat(block, tooLong)));
    assertTrue(e.getMessage().contains("block length"), e.getMessage());
    // Chunk lengths below zero or above the largest a valid chunk can have
    for (int chunkLength : new int[] { -1, Integer.MIN_VALUE,
      ZstdDecompressorStream.MAX_CHUNK_LENGTH + 1, Integer.MAX_VALUE }) {
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      DataOutputStream out = new DataOutputStream(baos);
      out.writeInt(a.length);
      out.writeInt(chunkLength);
      out.write(new byte[16]);
      out.flush();
      e = assertThrows(IOException.class, () -> decompress(codec, baos.toByteArray()));
      assertTrue(e.getMessage().contains("chunk length"), e.getMessage());
    }
    // Every chunk a valid block can have is within the limit: the most a Zstandard frame of one
    // block of the largest length can take, by the reference library's bound
    long bound = ZstdFormat.MAX_BLOCK_LENGTH + (ZstdFormat.MAX_BLOCK_LENGTH >>> 8) + (128 << 10);
    assertTrue(bound <= ZstdDecompressorStream.MAX_CHUNK_LENGTH);
  }

  @Test
  public void testStreamBlockLengthBoundary() throws Exception {
    // A block length of 2^29 - 1 is accepted and sizes nothing: the stream reads the chunks that
    // follow, here one of 100 bytes, and the data ends where they do. 2^29 is refused before any
    // chunk is read.
    byte[] a = data(100, 1);
    byte[] chunk = Zstd.compress(a, 3);
    for (int length : new int[] { ZstdFormat.MAX_BLOCK_LENGTH - 1, ZstdFormat.MAX_BLOCK_LENGTH }) {
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      DataOutputStream out = new DataOutputStream(baos);
      out.writeInt(length);
      out.writeInt(chunk.length);
      out.write(chunk);
      out.flush();
      byte[] in = baos.toByteArray();
      for (ZstdCodec codec : new ZstdCodec[] { blockCodec(), frameCodec() }) {
        if (length < ZstdFormat.MAX_BLOCK_LENGTH) {
          assertArrayEquals(a, decompress(codec, in));
        } else {
          IOException e = assertThrows(IOException.class, () -> decompress(codec, in));
          assertTrue(e.getMessage().contains("block length"), e.getMessage());
        }
      }
    }
  }

  /** A stream over one segment at a time, which reports its end at the end of each. */
  private static final class SegmentStream extends InputStream {
    private byte[] buf = new byte[0];
    private int pos;

    void set(byte[] segment) {
      buf = segment;
      pos = 0;
    }

    @Override
    public int read() {
      return pos < buf.length ? buf[pos++] & 0xFF : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (pos >= buf.length) {
        return -1;
      }
      int n = Math.min(len, buf.length - pos);
      System.arraycopy(buf, pos, b, off, n);
      pos += n;
      return n;
    }

    @Override
    public long skip(long n) {
      int k = (int) Math.min(n, buf.length - pos);
      pos += k;
      return k;
    }

    @Override
    public int available() {
      return buf.length - pos;
    }
  }
}
