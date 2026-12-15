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

import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.concat;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.data;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.frameCodec;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.putIntLE;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.zstdJniStream;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.luben.zstd.ZstdCompressCtx;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdStreamDecoder;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The Java Zstandard decoders check each frame's window when they read its header, check every
 * block size against the frame's largest block size, verify a declared content size, and size the
 * streaming decoder's buffers by the data decoded: on every decode path, the one-shot decoder, the
 * streaming decoder, the codec's streams in both formats and the ByteBuff decompressor in both
 * formats.
 */
@Tag(SmallTests.TAG)
public class TestZstdFrameLimits {

  private static final byte[] MAGIC = { 0x28, (byte) 0xB5, 0x2F, (byte) 0xFD };
  private static final int RAW = 0;
  private static final int RLE = 1;
  private static final int COMPRESSED = 2;
  private static final int MAX_BLOCK = 128 * 1024;
  /** The window descriptor of a 2 MiB window. */
  private static final int WINDOW_2M = 0x58;
  /** The window descriptor of the largest accepted window, 2^27. */
  private static final int WINDOW_LIMIT = 0x88;

  // Frame construction

  private static byte[] blockHeader(boolean last, int type, int size) {
    int h = (last ? 1 : 0) | type << 1 | size << 3;
    return new byte[] { (byte) h, (byte) (h >>> 8), (byte) (h >>> 16) };
  }

  private static byte[] rawBlock(boolean last, byte[] content) {
    return concat(blockHeader(last, RAW, content.length), content);
  }

  private static byte[] rleBlock(boolean last, int size, int value) {
    return concat(blockHeader(last, RLE, size), new byte[] { (byte) value });
  }

  /**
   * A last or not last compressed block of four raw literals, ABCD, and one sequence, with
   * predefined tables in RLE mode: four literals, the given offset code and extra bits, and a match
   * of three bytes. Offset code 10 with 10 extra bits of value v is the offset 1021 + v.
   */
  private static byte[] sequenceBlock(boolean last, int offsetCode, int extraBits, int extra) {
    byte[] literals = { 0x20, 'A', 'B', 'C', 'D' };
    // one sequence; literal length, offset and match length modes RLE; their symbols
    byte[] sequences = { 1, 0x54, 4, (byte) offsetCode, 0 };
    int v = (1 << extraBits) | extra;
    byte[] bits =
      extraBits < 8 ? new byte[] { (byte) v } : new byte[] { (byte) v, (byte) (v >>> 8) };
    byte[] body = concat(literals, sequences, bits);
    return concat(blockHeader(last, COMPRESSED, body.length), body);
  }

  /** A frame with no content size, the given window descriptor, and the given blocks. */
  private static byte[] windowFrame(int windowDescriptor, byte[]... blocks) {
    return concat(MAGIC, new byte[] { 0x00, (byte) windowDescriptor }, concat(blocks));
  }

  /** A single segment frame with an eight byte content size and the given blocks. */
  private static byte[] singleSegmentFrame(long contentSize, byte[]... blocks) {
    byte[] fcs = new byte[8];
    for (int i = 0; i < 8; i++) {
      fcs[i] = (byte) (contentSize >>> (8 * i));
    }
    return concat(MAGIC, new byte[] { (byte) 0xE0 }, fcs, concat(blocks));
  }

  /** A frame with a 2 MiB window, a four byte content size, and the given blocks. */
  private static byte[] sizedFrame(long contentSize, byte[]... blocks) {
    byte[] fcs = new byte[4];
    putIntLE(fcs, 0, (int) contentSize);
    return concat(MAGIC, new byte[] { (byte) 0x80, WINDOW_2M }, fcs, concat(blocks));
  }

  /** zstd-jni's frame for the data, at level 3. */
  private static byte[] jniFrame(byte[] in, boolean contentSize, boolean checksum) {
    try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
      ctx.setLevel(3);
      ctx.setContentSize(contentSize);
      ctx.setChecksum(checksum);
      return ctx.compress(in);
    }
  }

  /** The blocks of zstd-jni's frame for the data, which has no content size and no checksum. */
  private static byte[] jniBlocks(byte[] in) {
    byte[] f = jniFrame(in, false, false);
    // Magic, descriptor 0 (no single segment, no content size), window descriptor
    assertEquals(0, f[4]);
    return Arrays.copyOfRange(f, 6, f.length);
  }

  /** The data is in the block format: one block of the given length, one chunk. */
  private static byte[] inBlockFormat(int length, byte[] frame) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(baos);
    out.writeInt(length);
    out.writeInt(frame.length);
    out.write(frame);
    out.flush();
    return baos.toByteArray();
  }

  // Decode paths

  private static byte[] oneShot(byte[] frame, int outputSize) {
    byte[] out = new byte[outputSize];
    int n = new ZstdDecompressor().decompress(frame, 0, frame.length, out, 0, out.length);
    return Arrays.copyOf(out, n);
  }

  private static byte[] byteBuff(byte[] compressed, int outputSize) throws IOException {
    try (ByteBuffDecompressor d = frameCodec().createByteBuffDecompressor()) {
      ByteBuffer out = ByteBuffer.allocate(outputSize);
      int n = d.decompress(new SingleByteBuff(out), new SingleByteBuff(ByteBuffer.wrap(compressed)),
        compressed.length);
      return Arrays.copyOf(out.array(), n);
    }
  }

  private static byte[] streamDecoder(ZstdStreamDecoder decoder, byte[] frame) throws IOException {
    decoder.reset();
    ByteArrayInputStream in = new ByteArrayInputStream(frame);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    int n;
    while ((n = decoder.read(in, buf, 0, buf.length)) >= 0) {
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  /** Whether the exception or a cause mentions one of the reasons, separated by '|'. */
  private static boolean mentions(Throwable t, String reasons) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      for (String reason : reasons.split("\\|")) {
        if (String.valueOf(c.getMessage()).contains(reason)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Every decode path decodes the frame, alone and in the block format, to the expected data.
   */
  private static void assertDecodes(byte[] frame, byte[] expected, String what) throws IOException {
    assertArrayEquals(expected, oneShot(frame, expected.length), what + ": one-shot");
    assertArrayEquals(expected, streamDecoder(new ZstdStreamDecoder(0), frame),
      what + ": stream decoder");
    assertArrayEquals(expected, ZstdFormatTestUtil.decompress(frameCodec(), frame),
      what + ": codec stream");
    byte[] block = inBlockFormat(expected.length, frame);
    assertArrayEquals(expected, ZstdFormatTestUtil.decompress(frameCodec(), block),
      what + ": codec stream, block format");
    assertArrayEquals(expected, byteBuff(frame, expected.length), what + ": ByteBuff");
    assertArrayEquals(expected, byteBuff(block, expected.length),
      what + ": ByteBuff, block format");
  }

  /**
   * Every decode path refuses the frame, alone and in the block format, for the given reason, and
   * the streaming decoder has sized no buffer from it beyond its smallest input buffer and the
   * given window buffer bound.
   */
  private static void assertRejected(byte[] frame, int outputSize, String reason,
    long windowBufferBound, String what) throws IOException {
    MalformedInputException e =
      assertThrows(MalformedInputException.class, () -> oneShot(frame, outputSize), what);
    assertTrue(mentions(e, reason), what + ": one-shot: " + e);
    ZstdStreamDecoder decoder = new ZstdStreamDecoder(0);
    IOException io = assertThrows(IOException.class, () -> streamDecoder(decoder, frame), what);
    assertTrue(mentions(io, reason), what + ": stream decoder: " + io);
    assertTrue(decoder.bufferCapacity() <= 4096 + windowBufferBound,
      what + ": stream decoder buffers " + decoder.bufferCapacity());
    io = assertThrows(IOException.class, () -> ZstdFormatTestUtil.decompress(frameCodec(), frame),
      what);
    assertTrue(mentions(io, reason), what + ": codec stream: " + io);
    io = assertThrows(IOException.class, () -> byteBuff(frame, outputSize), what);
    assertTrue(mentions(io, reason), what + ": ByteBuff: " + io);
    // In the block format, the chunk decoders may find the frame malformed for another of its
    // faults first, when they size their output from it
    byte[] block = inBlockFormat(outputSize, frame);
    assertThrows(IOException.class, () -> ZstdFormatTestUtil.decompress(frameCodec(), block),
      what + ": codec stream, block format");
    assertThrows(IOException.class, () -> byteBuff(block, outputSize),
      what + ": ByteBuff, block format");
  }

  private static void assertRejected(byte[] frame, int outputSize, String reason, String what)
    throws IOException {
    assertRejected(frame, outputSize, reason, 0, what);
  }

  // Tests

  @Test
  public void testMatchesWithinWindow() throws Exception {
    // A frame with a 1 KiB window: two raw blocks of 1000 bytes, then four literals and a match of
    // three bytes. Every path decodes a match at an offset of the window, and refuses one that
    // starts more than the window before the block, though within the frame's output
    byte[] d = data(2000, 1);
    byte[] first = rawBlock(false, Arrays.copyOf(d, 1000));
    byte[] second = rawBlock(false, Arrays.copyOfRange(d, 1000, 2000));
    byte[] within = windowFrame(0x00, first, second, sequenceBlock(true, 10, 10, 3));
    int from = 2004 - 1024;
    byte[] expected =
      concat(d, new byte[] { 'A', 'B', 'C', 'D' }, Arrays.copyOfRange(d, from, from + 3));
    assertDecodes(within, expected, "match at an offset of the window");
    // offset 1029, from 975, one byte more than the window before the block
    byte[] beyond = windowFrame(0x00, first, second, sequenceBlock(true, 10, 10, 8));
    assertRejected(beyond, expected.length, "Input is corrupted", 4096,
      "match from before the window");
    // A match in a second frame that reaches into the first frame's output
    byte[] previous = windowFrame(0x00, first, rawBlock(true, Arrays.copyOfRange(d, 1000, 2000)));
    byte[] next = windowFrame(0x00, sequenceBlock(true, 10, 10, 0));
    byte[] both = concat(previous, next);
    assertThrows(MalformedInputException.class, () -> oneShot(both, 2007), "one-shot");
    assertThrows(IOException.class, () -> streamDecoder(new ZstdStreamDecoder(0), both), "stream");
    assertThrows(IOException.class, () -> byteBuff(both, 2007), "ByteBuff");
  }

  @Test
  public void testWindowLimit() throws Exception {
    byte[] content = data(5000, 1);
    byte[] compressed = jniBlocks(content);
    assertEquals(COMPRESSED, (compressed[0] >>> 1) & 3);
    byte[] rleContent = new byte[3000];
    Arrays.fill(rleContent, (byte) 'x');
    // The largest window is accepted, with raw, RLE and compressed blocks
    assertDecodes(windowFrame(WINDOW_LIMIT, rawBlock(true, content)), content, "raw at limit");
    assertDecodes(windowFrame(WINDOW_LIMIT, rleBlock(true, 3000, 'x')), rleContent, "RLE at limit");
    assertDecodes(windowFrame(WINDOW_LIMIT, compressed), content, "compressed at limit");
    // Larger windows are refused when the header is read, whatever the frame's blocks: one
    // eighth above the limit, twice it, 2^31, which does not fit an int, and the largest
    // descriptor, 2^41 + 7 * 2^38
    for (int descriptor : new int[] { 0x89, 0x90, 0xA8, 0xF8, 0xFF }) {
      String what = "window descriptor 0x" + Integer.toHexString(descriptor);
      assertRejected(windowFrame(descriptor, rawBlock(true, content)), content.length,
        "Window size too large", what + ", raw block");
      assertRejected(windowFrame(descriptor, rleBlock(true, 3000, 'x')), 3000,
        "Window size too large", what + ", RLE block");
      assertRejected(windowFrame(descriptor, compressed), content.length, "Window size too large",
        what + ", compressed block");
    }
  }

  @Test
  public void testSingleSegmentWindowLimit() throws Exception {
    byte[] content = data(1000, 2);
    // A single segment frame's window is its content size
    assertDecodes(singleSegmentFrame(content.length, rawBlock(true, content)), content,
      "single segment");
    for (long size : new long[] { (1L << 27) + 1, 1L << 32, 1L << 40, Long.MAX_VALUE }) {
      assertRejected(singleSegmentFrame(size, rawBlock(true, content)), content.length,
        "Window size too large", "single segment of declared size " + size);
    }
    // An eight byte content size of 2^63 or more is refused in any frame
    byte[] fcs = new byte[8];
    Arrays.fill(fcs, (byte) 0xFF);
    byte[] frame =
      concat(MAGIC, new byte[] { (byte) 0xC0, WINDOW_2M }, fcs, rawBlock(true, content));
    assertRejected(frame, content.length, "Content size out of range", "content size 2^64 - 1");
  }

  @Test
  public void testReservedBit() throws Exception {
    byte[] content = data(100, 3);
    byte[] frame = concat(MAGIC, new byte[] { 0x08, WINDOW_2M }, rawBlock(true, content));
    assertRejected(frame, content.length, "Reserved frame header bit", "reserved bit");
  }

  /**
   * Refused for a content size mismatch, which is found once blocks are decoded. A single segment
   * frame's window is its content size, so a block that decodes to more than a declared size that
   * is too small can also be refused for exceeding the window, or the output space sized from it.
   */
  private static void assertSizeRejected(byte[] frame, int outputSize, String what)
    throws IOException {
    assertRejected(frame, outputSize,
      "declare|Decoded block size too large|Output buffer too small",
      2L * (outputSize + MAX_BLOCK) + MAX_BLOCK, what);
  }

  @Test
  public void testContentSizeMismatch() throws Exception {
    byte[] content = data(1000, 4);
    // Raw blocks, in a frame with a window descriptor
    assertDecodes(sizedFrame(1000, rawBlock(true, content)), content, "declared size");
    for (long declared : new long[] { 0, 999, 1001, 1 << 20 }) {
      assertSizeRejected(sizedFrame(declared, rawBlock(true, content)), content.length,
        "raw block, declared " + declared);
      assertSizeRejected(
        sizedFrame(declared, rawBlock(false, Arrays.copyOf(content, 500)),
          rawBlock(true, Arrays.copyOfRange(content, 500, 1000))),
        content.length, "two raw blocks, declared " + declared);
    }
    // An empty frame that declares data
    assertSizeRejected(sizedFrame(5, rawBlock(true, new byte[0])), 5, "empty, declared 5");
    // RLE blocks
    byte[] rle = new byte[1000];
    Arrays.fill(rle, (byte) 7);
    assertDecodes(sizedFrame(1000, rleBlock(true, 1000, 7)), rle, "RLE, declared size");
    assertSizeRejected(sizedFrame(999, rleBlock(true, 1000, 7)), 1000, "RLE, declared 999");
    assertSizeRejected(sizedFrame(1001, rleBlock(true, 1000, 7)), 1000, "RLE, declared 1001");
    // Compressed blocks, in frames from zstd-jni with their content size changed: one block, and
    // several in one frame, single segment
    for (int n : new int[] { 5000, 300_000 }) {
      byte[] in = data(n, n);
      byte[] f = jniFrame(in, true, false);
      assertDecodes(f, in, "zstd-jni frame of " + n);
      int fhd = f[4] & 0xFF;
      int fcsOffset = 5 + ((fhd & 0x20) != 0 ? 0 : 1);
      int fcsDescriptor = fhd >>> 6;
      assertTrue(fcsDescriptor == 1 || fcsDescriptor == 2, "content size field " + fcsDescriptor);
      for (int delta : new int[] { -1, 1, -100, 50 }) {
        byte[] g = f.clone();
        int declared = n + delta;
        if (fcsDescriptor == 1) {
          // Two bytes, holding the size less 256
          g[fcsOffset] = (byte) (declared - 256);
          g[fcsOffset + 1] = (byte) ((declared - 256) >>> 8);
        } else {
          putIntLE(g, fcsOffset, declared);
        }
        assertSizeRejected(g, n, "zstd-jni frame of " + n + ", declared " + declared);
      }
    }
  }

  @Test
  public void testNoOutputSpace() throws Exception {
    // With no room for output, frames are still read and checked: empty frames decode, and
    // frames with data or malformed frames are refused
    assertArrayEquals(new byte[0], oneShot(ZstdFrameCompressorStream.emptyFrame(), 0));
    assertArrayEquals(new byte[0], byteBuff(ZstdFrameCompressorStream.emptyFrame(), 0));
    byte[] f = jniFrame(data(100, 9), true, false);
    assertThrows(MalformedInputException.class, () -> oneShot(f, 0));
    assertThrows(IOException.class, () -> byteBuff(f, 0));
    byte[] garbage = concat(MAGIC, new byte[] { 0x08, 0, 0, 0 });
    assertThrows(MalformedInputException.class, () -> oneShot(garbage, 0));
    assertThrows(IOException.class, () -> byteBuff(garbage, 0));
  }

  @Test
  public void testBlockSizeLimit() throws Exception {
    byte[] big = data(MAX_BLOCK + 1, 5);
    // A block of the largest size is accepted; one byte more is refused, for raw and RLE blocks
    assertDecodes(windowFrame(WINDOW_2M, rawBlock(true, Arrays.copyOf(big, MAX_BLOCK))),
      Arrays.copyOf(big, MAX_BLOCK), "raw block of 128 KiB");
    assertRejected(windowFrame(WINDOW_2M, rawBlock(true, big)), big.length, "Block size too large",
      "raw block of 128 KiB + 1");
    assertRejected(windowFrame(WINDOW_2M, rleBlock(true, MAX_BLOCK + 1, 1)), MAX_BLOCK + 1,
      "Block size too large", "RLE block of 128 KiB + 1");
    // A compressed block of 128 KiB + 1 is refused before it is read
    assertRejected(
      windowFrame(WINDOW_2M, blockHeader(true, COMPRESSED, MAX_BLOCK + 1), new byte[MAX_BLOCK + 1]),
      1000, "Block size too large", "compressed block of 128 KiB + 1");
    // A block may not exceed the window: here 1 KiB, the smallest
    byte[] small = Arrays.copyOf(big, 1025);
    assertDecodes(windowFrame(0x00, rawBlock(true, Arrays.copyOf(small, 1024))),
      Arrays.copyOf(small, 1024), "raw block of the 1 KiB window");
    assertRejected(windowFrame(0x00, rawBlock(true, small)), small.length, "Block size too large",
      "raw block larger than the window");
    // or a single segment frame's content size
    assertRejected(concat(MAGIC, new byte[] { 0x20, 10 }, rawBlock(true, Arrays.copyOf(big, 11))),
      11, "Block size too large", "raw block larger than the single segment");
  }

  @Test
  public void testBlockSizeCheckedBeforeInputIsBuffered() throws Exception {
    // A raw block that claims the largest size the block header can hold, 2^21 - 1, and is cut
    // short: refused as malformed, not read as truncated, and no input buffer is sized from it
    byte[] frame =
      concat(windowFrame(WINDOW_2M, blockHeader(true, RAW, (1 << 21) - 1)), new byte[10]);
    ZstdStreamDecoder decoder = new ZstdStreamDecoder(0);
    IOException e = assertThrows(IOException.class, () -> streamDecoder(decoder, frame));
    assertTrue(mentions(e, "Block size too large"), String.valueOf(e));
    assertTrue(decoder.bufferCapacity() <= 4096, "buffers " + decoder.bufferCapacity());
  }

  @Test
  public void testWindowBufferFollowsDecodedData() throws Exception {
    ZstdStreamDecoder decoder = new ZstdStreamDecoder(0);
    // A small frame with a content size gets a window buffer of that size, not one sized for a
    // largest block
    byte[] in = data(100, 6);
    byte[] f = jniFrame(in, true, false);
    int blockStart = 5 + ((f[4] & 0x20) != 0 ? 0 : 1) + 1;
    assertEquals(COMPRESSED, (f[blockStart] >>> 1) & 3);
    assertArrayEquals(in, streamDecoder(decoder, f));
    assertTrue(decoder.bufferCapacity() <= 4096 + 100, "buffers " + decoder.bufferCapacity());
    // A frame that declares the largest window, without a content size, gets a window buffer of
    // about what it decodes
    byte[] content = data(3000, 7);
    byte[] frame = windowFrame(WINDOW_LIMIT, rawBlock(false, Arrays.copyOf(content, 1000)),
      rawBlock(false, Arrays.copyOfRange(content, 1000, 2000)),
      rawBlock(true, Arrays.copyOfRange(content, 2000, 3000)));
    decoder = new ZstdStreamDecoder(0);
    assertArrayEquals(content, streamDecoder(decoder, frame));
    assertTrue(decoder.bufferCapacity() <= 4096 + 2 * 3000, "buffers " + decoder.bufferCapacity());
    // A streamed frame with the largest window, from zstd-jni at level 22, gets a window buffer of
    // at most twice what it decodes and one largest block
    in = data(700_000, 8);
    decoder = new ZstdStreamDecoder(0);
    assertArrayEquals(in, streamDecoder(decoder, zstdJniStream(in, 22, true)));
    assertTrue(decoder.bufferCapacity() <= 4096 + MAX_BLOCK + 2L * (in.length + MAX_BLOCK),
      "buffers " + decoder.bufferCapacity());
  }

  @Test
  public void testChunkBufferFollowsData() throws Exception {
    // A block format chunk length larger than the data that follows sizes the chunk buffer by at
    // most the codec's buffer size, or by twice the data read
    ZstdCodec codec = ZstdFormatTestUtil.blockCodec();
    long chunkLimit =
      ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT + (ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT >>> 8) + (128 << 10);
    // The longest chunk the default buffer size allows, and shorter ones
    int[][] cases = { { ChunkLimits.maxCompressedLength(ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT), 100 },
      { 10 << 20, 100 }, { 10 << 20, 3 << 20 } };
    for (int[] c : cases) {
      int chunkLength = c[0];
      int present = c[1];
      java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
      java.io.DataOutputStream out = new java.io.DataOutputStream(baos);
      out.writeInt(1000);
      out.writeInt(chunkLength);
      out.write(new byte[present]);
      out.flush();
      try (ZstdDecompressorStream in =
        new ZstdDecompressorStream(new java.io.ByteArrayInputStream(baos.toByteArray()),
          codec.createDecompressor(), ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT)) {
        // The data ends inside the chunk, which the stream reports as the end of the data
        assertEquals(-1, in.read(new byte[1000], 0, 1000));
        long capacity = in.chunkBufferCapacity();
        assertTrue(capacity <= Math.max(chunkLimit, 2L * present),
          "chunk length " + chunkLength + ", " + present + " bytes present: capacity " + capacity);
      }
    }
  }

  @Test
  public void testLargeChunkBufferFollowsData() throws Exception {
    // A block format chunk whose frame records no content size and has many small compressed
    // blocks counts as up to 128 KiB per block, here 500 MiB. The chunk is larger than the output
    // buffer, so it is decoded into a buffer that grows with the data decoded, and the first
    // malformed block fails it
    int blocks = 4000;
    ByteArrayOutputStream f = new ByteArrayOutputStream();
    // Magic, no content size, a 1 KiB window
    f.write(new byte[] { 0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x00, 0x00 });
    for (int i = 0; i < blocks; i++) {
      // A compressed block of one byte, whose literals section declares 31 raw literals
      int header = (1 << 3) | (2 << 1) | (i == blocks - 1 ? 1 : 0);
      f.write(
        new byte[] { (byte) header, (byte) (header >>> 8), (byte) (header >>> 16), (byte) 0xF8 });
    }
    byte[] block = inBlockFormat(1000, f.toByteArray());
    ZstdCodec codec = ZstdFormatTestUtil.blockCodec();
    ZstdCodec.HadoopZstdDecompressor d =
      (ZstdCodec.HadoopZstdDecompressor) codec.createDecompressor();
    try (java.io.InputStream in = codec.createInputStream(new ByteArrayInputStream(block), d)) {
      assertThrows(IOException.class, () -> in.read(new byte[1000], 0, 1000));
    }
    assertTrue(d.outputBufferCapacity() <= 2 * ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT,
      "output buffer " + d.outputBufferCapacity());
    // A valid chunk larger than the output buffer, without a content size, is read in full, and
    // the buffer it grows for is released on reset
    byte[] data = data(3 << 20, 5);
    block = inBlockFormat(data.length, jniFrame(data, false, true));
    d.reset();
    try (java.io.InputStream in = codec.createInputStream(new ByteArrayInputStream(block), d)) {
      byte[] out = new byte[data.length + 1];
      int n = 0;
      int m;
      while ((m = in.read(out, n, out.length - n)) > 0) {
        n += m;
      }
      assertEquals(data.length, n);
      assertArrayEquals(data, Arrays.copyOf(out, n));
    }
    assertTrue(d.outputBufferCapacity() <= 2 * data.length,
      "output buffer " + d.outputBufferCapacity());
    d.reset();
    assertEquals(ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT, d.outputBufferCapacity());
  }
}
