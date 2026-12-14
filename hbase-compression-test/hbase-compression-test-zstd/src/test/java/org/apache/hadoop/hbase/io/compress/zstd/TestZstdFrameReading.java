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
package org.apache.hadoop.hbase.io.compress.zstd;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.DictionaryCache;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The zstd-jni codec reads both Zstandard formats on every read path: its input streams, the
 * ByteBuff decompressor, and the ByteBuff decompressor configured from an HFile decompression
 * context, with and without a dictionary. Frame format data is read without a dictionary; block
 * format data with the configured one.
 */
@Tag(SmallTests.TAG)
public class TestZstdFrameReading {

  private static final String DICTIONARY_PATH = DictionaryCache.RESOURCE_SCHEME + "zstd.test.dict";

  private static byte[] data(int n, long seed) {
    Random r = new Random(seed);
    byte[] b = new byte[n];
    String[] words = { "hbase", "region", "server", "block", "cell", "family", "qualifier" };
    int i = 0;
    while (i < n) {
      if (r.nextInt(8) == 0) {
        b[i++] = (byte) r.nextInt();
      } else {
        for (char c : words[r.nextInt(words.length)].toCharArray()) {
          if (i < n) {
            b[i++] = (byte) c;
          }
        }
      }
    }
    return b;
  }

  private static ZstdCodec codec(boolean dictionary) {
    Configuration conf = new Configuration();
    if (dictionary) {
      conf.set(ZstdCodec.ZSTD_DICTIONARY_KEY, DICTIONARY_PATH);
    }
    ZstdCodec codec = new ZstdCodec();
    codec.setConf(conf);
    return codec;
  }

  /** Plain Zstandard frames, as a streaming compressor writes them, without content size. */
  private static byte[] streamFrames(byte[] data, int level, boolean checksum) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZstdOutputStream out = new ZstdOutputStream(baos, level)) {
      out.setChecksum(checksum);
      out.write(data);
    }
    return baos.toByteArray();
  }

  private static byte[] skippable(int length) {
    byte[] b = new byte[8 + length];
    ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(0x184D2A53).putInt(length);
    return b;
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      baos.write(p, 0, p.length);
    }
    return baos.toByteArray();
  }

  private static byte[] blockFormat(ZstdCodec codec, byte[] data) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    Compressor c = codec.createCompressor();
    try (CompressionOutputStream out = codec.createOutputStream(baos, c)) {
      out.write(data);
    }
    return baos.toByteArray();
  }

  private static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[4096];
    int n;
    while ((n = in.read(buf, 0, buf.length)) >= 0) {
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  private static byte[] stream(ZstdCodec codec, Decompressor d, byte[] compressed)
    throws IOException {
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(compressed), d)) {
      return readAll(in);
    }
  }

  private static byte[] byteBuff(ZstdByteBuffDecompressor d, byte[] compressed, int outputSize,
    boolean directIn, boolean directOut) throws IOException {
    ByteBuffer in = directIn
      ? ByteBuffer.allocateDirect(compressed.length)
      : ByteBuffer.allocate(compressed.length);
    in.put(compressed).flip();
    ByteBuffer out =
      directOut ? ByteBuffer.allocateDirect(outputSize) : ByteBuffer.allocate(outputSize);
    int n = d.decompress(new SingleByteBuff(out), new SingleByteBuff(in), compressed.length);
    assertEquals(outputSize, n);
    assertEquals(compressed.length, in.position());
    assertEquals(outputSize, out.position());
    byte[] b = new byte[n];
    out.flip();
    out.get(b);
    return b;
  }

  /** Frame format inputs and what they decompress to. */
  private static List<byte[][]> frameInputs() throws IOException {
    List<byte[][]> inputs = new ArrayList<>();
    byte[] a = data(100_000, 1);
    byte[] b = data(5000, 2);
    inputs.add(new byte[][] { streamFrames(a, 3, false), a });
    inputs.add(new byte[][] { streamFrames(a, 19, true), a });
    inputs.add(new byte[][] { Zstd.compress(b, 1), b });
    inputs
      .add(new byte[][] { concat(Zstd.compress(a, 3), streamFrames(b, 6, true)), concat(a, b) });
    inputs.add(new byte[][] { concat(skippable(10), Zstd.compress(b, 3), skippable(0)), b });
    inputs.add(new byte[][] { concat(Zstd.compress(new byte[0], 3), Zstd.compress(b, 3)), b });
    return inputs;
  }

  @Test
  public void testStreams() throws IOException {
    for (boolean dictionary : new boolean[] { false, true }) {
      ZstdCodec codec = codec(dictionary);
      // One pooled decompressor for frames and block format data, in turn
      Decompressor d = codec.createDecompressor();
      byte[] block = data(300_000, 3);
      byte[] blockCompressed = blockFormat(codec, block);
      for (byte[][] input : frameInputs()) {
        d.reset();
        assertArrayEquals(input[1], stream(codec, d, input[0]), "dictionary " + dictionary);
        d.reset();
        assertArrayEquals(block, stream(codec, d, blockCompressed), "dictionary " + dictionary);
      }
      // A frame that needs a dictionary is not read, with the dictionary configured or not
      byte[] dictFrame = Zstd.compressUsingDict(data(5000, 4), dictionaryBytes(), 3);
      assertThrows(IOException.class, () -> stream(codec, codec.createDecompressor(), dictFrame));
    }
  }

  private static byte[] dictionaryBytes() {
    return ZstdCodec.getDictionary(codec(true).getConf());
  }

  @Test
  public void testByteBuff() throws IOException {
    for (boolean dictionary : new boolean[] { false, true }) {
      ZstdCodec codec = codec(dictionary);
      byte[] block = data(300_000, 3);
      byte[] blockCompressed = blockFormat(codec, block);
      try (ZstdByteBuffDecompressor d =
        (ZstdByteBuffDecompressor) codec.createByteBuffDecompressor()) {
        for (byte[][] input : frameInputs()) {
          for (int k = 0; k < 4; k++) {
            boolean directIn = (k & 1) != 0;
            boolean directOut = (k & 2) != 0;
            String what = "dictionary " + dictionary + " direct " + directIn + " " + directOut;
            assertArrayEquals(input[1], byteBuff(d, input[0], input[1].length, directIn, directOut),
              what);
            assertArrayEquals(block,
              byteBuff(d, blockCompressed, block.length, directIn, directOut), what);
          }
        }
        // Frames must fill the output exactly
        byte[] b = data(5000, 2);
        byte[] frame = Zstd.compress(b, 3);
        assertThrows(IOException.class, () -> byteBuff(d, frame, 4999, false, false));
        assertThrows(IOException.class, () -> byteBuff(d, frame, 5001, false, false));
        // Malformed frames fail with an IOException
        byte[] truncated = Arrays.copyOf(frame, frame.length - 3);
        assertThrows(IOException.class, () -> byteBuff(d, truncated, 5000, false, false));
        // and the decompressor reads on
        assertArrayEquals(b, byteBuff(d, frame, 5000, true, false));
      }
    }
  }

  @Test
  public void testHFileDecompressionContext() throws IOException {
    // The ByteBuff decompressor as HFile reading configures it, with and without a dictionary
    ZstdCodec plain = codec(false);
    ZstdCodec withDict = codec(true);
    byte[] block = data(200_000, 5);
    byte[] plainBlocks = blockFormat(plain, block);
    byte[] dictBlocks = blockFormat(withDict, block);
    byte[] frames = streamFrames(block, 3, true);
    try (
      ZstdByteBuffDecompressor d = (ZstdByteBuffDecompressor) plain.createByteBuffDecompressor()) {
      for (int round = 0; round < 2; round++) {
        d.reinit(ZstdHFileDecompressionContext.fromConfiguration(withDict.getConf()));
        assertArrayEquals(block, byteBuff(d, dictBlocks, block.length, false, false));
        assertArrayEquals(block, byteBuff(d, frames, block.length, false, true));
        assertArrayEquals(block, byteBuff(d, dictBlocks, block.length, true, true));
        d.reinit(ZstdHFileDecompressionContext.fromConfiguration(plain.getConf()));
        assertArrayEquals(block, byteBuff(d, plainBlocks, block.length, false, false));
        assertArrayEquals(block, byteBuff(d, frames, block.length, true, false));
      }
    }
  }

  @Test
  public void testBlockFormat() throws IOException {
    // Block format data written by this codec reads on every path, including data whose first
    // block length is small, and empty data
    ZstdCodec codec = codec(false);
    for (int n : new int[] { 0, 1, 3, 4, 255, 70_000, 600_000 }) {
      byte[] in = data(n, n);
      byte[] c = blockFormat(codec, in);
      assertArrayEquals(in, stream(codec, codec.createDecompressor(), c), "size " + n);
      if (n > 0) {
        try (ZstdByteBuffDecompressor d =
          (ZstdByteBuffDecompressor) codec.createByteBuffDecompressor()) {
          assertArrayEquals(in, byteBuff(d, c, n, false, false), "size " + n);
        }
      }
    }
  }

  /** Returns segments one at a time, reporting the end of the data between them. */
  private static final class SegmentedStream extends InputStream {
    private final List<byte[]> segments = new ArrayList<>();
    private int segment = -1;
    private int pos;

    void add(byte[] b) {
      segments.add(b);
    }

    void next() {
      segment++;
      pos = 0;
    }

    @Override
    public int read() {
      byte[] b = new byte[1];
      return read(b, 0, 1) < 0 ? -1 : b[0] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (segment < 0 || segment >= segments.size() || pos == segments.get(segment).length) {
        return -1;
      }
      int n = Math.min(len, segments.get(segment).length - pos);
      System.arraycopy(segments.get(segment), pos, b, off, n);
      pos += n;
      return n;
    }
  }

  @Test
  public void testValuesOneAtATime() throws IOException {
    // As WAL values are read: one long-lived stream over one value at a time, each value one frame
    // or one block format stream, each read exactly, with no read past its end. The frame format
    // context is created once, by the first frame, and belongs to the decompressor
    ZstdCodec codec = codec(false);
    for (boolean frames : new boolean[] { true, false }) {
      SegmentedStream lower = new SegmentedStream();
      List<byte[]> values = new ArrayList<>();
      for (int i = 0; i < 20; i++) {
        byte[] v = data(1 + i * 997, i);
        values.add(v);
        lower.add(frames ? Zstd.compress(v, 3) : blockFormat(codec, v));
      }
      int created = ZstdDecompressor.CREATED_FRAME_CONTEXTS.get();
      int live = ZstdDecompressor.LIVE_FRAME_CONTEXTS.get();
      Decompressor d = codec.createDecompressor();
      CompressionInputStream in = codec.createInputStream(lower, d);
      // A read before any data returns -1
      assertEquals(-1, in.read(new byte[10], 0, 10));
      for (byte[] v : values) {
        lower.next();
        byte[] out = new byte[v.length];
        int done = 0;
        while (done < v.length) {
          int n = in.read(out, done, v.length - done);
          assertTrue(n > 0, "frames " + frames);
          done += n;
        }
        assertArrayEquals(v, out, "frames " + frames);
      }
      assertEquals(frames ? 1 : 0, ZstdDecompressor.CREATED_FRAME_CONTEXTS.get() - created);
      in.close();
      d.reset();
      assertEquals(frames ? 1 : 0, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get() - live);
      d.end();
      assertEquals(live, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get());
    }
  }

  @Test
  public void testFrameContextBelongsToDecompressor() throws IOException {
    // As a WAL reader that is closed without closing its value stream reads: each stream reads one
    // value exactly, is never closed, and its decompressor is reset, as the codec pool resets a
    // decompressor returned to it, and lent to the next stream. Only the decompressor holds a frame
    // format context, which reset keeps and end frees
    ZstdCodec codec = codec(false);
    int live = ZstdDecompressor.LIVE_FRAME_CONTEXTS.get();
    Decompressor d = codec.createDecompressor();
    for (int i = 0; i < 50; i++) {
      byte[] v = data(100_000 + i, i);
      SegmentedStream lower = new SegmentedStream();
      lower.add(Zstd.compress(v, 3));
      lower.next();
      CompressionInputStream in = codec.createInputStream(lower, d);
      byte[] out = new byte[v.length];
      int done = 0;
      while (done < v.length) {
        done += in.read(out, done, v.length - done);
      }
      assertArrayEquals(v, out);
      d.reset();
      assertTrue(ZstdDecompressor.LIVE_FRAME_CONTEXTS.get() - live <= 1,
        "live frame contexts " + (ZstdDecompressor.LIVE_FRAME_CONTEXTS.get() - live));
    }
    d.end();
    assertEquals(live, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get());
    // A stream created without a decompressor ends its own on close
    byte[] v = data(10_000, 1);
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(Zstd.compress(v, 3)))) {
      assertArrayEquals(v, readAll(in));
      assertEquals(1, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get() - live);
    }
    assertEquals(live, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get());
  }

  @Test
  public void testFrameContextFreedAfterLargeFrame() throws IOException {
    // Reset keeps the frame format context after frames of at most 1 MiB, and frees it after a
    // larger one, with the native memory that frame needed
    ZstdCodec codec = codec(false);
    int live = ZstdDecompressor.LIVE_FRAME_CONTEXTS.get();
    int created = ZstdDecompressor.CREATED_FRAME_CONTEXTS.get();
    Decompressor d = codec.createDecompressor();
    byte[] small = data(ZstdDecompressor.FRAME_CONTEXT_RETAINED_OUTPUT, 1);
    assertArrayEquals(small, stream(codec, d, Zstd.compress(small, 3)));
    d.reset();
    assertEquals(1, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get() - live);
    assertArrayEquals(small, stream(codec, d, Zstd.compress(small, 3)));
    assertEquals(1, ZstdDecompressor.CREATED_FRAME_CONTEXTS.get() - created);
    byte[] large = data(ZstdDecompressor.FRAME_CONTEXT_RETAINED_OUTPUT + 1, 2);
    assertArrayEquals(large, stream(codec, d, streamFrames(large, 3, false)));
    d.reset();
    assertEquals(live, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get());
    // and the next frame read starts a new one
    assertArrayEquals(small, stream(codec, d, Zstd.compress(small, 3)));
    assertEquals(2, ZstdDecompressor.CREATED_FRAME_CONTEXTS.get() - created);
    d.end();
    assertEquals(live, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get());
  }

  /**
   * A frame of one raw block holding the data, whose header, after the magic number, is the given
   * bytes: the frame header descriptor, then the window descriptor and the content size as the
   * descriptor says.
   */
  private static byte[] rawBlockFrame(byte[] data, int... header) {
    byte[] b = new byte[4 + header.length + 3 + data.length];
    ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(0xFD2FB528);
    for (int i = 0; i < header.length; i++) {
      b[4 + i] = (byte) header[i];
    }
    // Last block, raw, of the data's length
    int blockHeader = 1 | data.length << 3;
    int pos = 4 + header.length;
    b[pos] = (byte) blockHeader;
    b[pos + 1] = (byte) (blockHeader >>> 8);
    b[pos + 2] = (byte) (blockHeader >>> 16);
    System.arraycopy(data, 0, b, pos + 3, data.length);
    return b;
  }

  /** Streaming frames without content size, with the given window. */
  private static byte[] streamFramesWithWindow(byte[] data, int windowLog) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZstdOutputStream out = new ZstdOutputStream(baos, 3)) {
      out.setWindowLog(windowLog);
      out.write(data);
    }
    return baos.toByteArray();
  }

  /** Returns at most one byte per read. */
  private static final class OneByteStream extends InputStream {
    private final byte[] b;
    private int pos;

    OneByteStream(byte[] b) {
      this.b = b;
    }

    @Override
    public int read() {
      return pos < b.length ? b[pos++] & 0xFF : -1;
    }

    @Override
    public int read(byte[] buf, int off, int len) {
      if (len == 0) {
        return 0;
      }
      int c = read();
      if (c < 0) {
        return -1;
      }
      buf[off] = (byte) c;
      return 1;
    }
  }

  @Test
  public void testFrameContextFreedAfterLargeWindow() throws IOException {
    // Reset frees the frame format context after a frame that declared a window larger than the
    // retained size, bounded by its content size, however small the frame, and keeps it after
    // frames that declared at most that. The header is read wherever the input is split, after a
    // skippable frame, and in a frame that follows another
    ZstdCodec codec = codec(false);
    byte[] v = data(1000, 9);
    int fcs = v.length - 256;
    byte[] small = Zstd.compress(v, 3);
    byte[] window27 = rawBlockFrame(v, 0x00, 0x88);
    List<Object[]> cases = new ArrayList<>();
    // window 2^20
    cases.add(new Object[] { rawBlockFrame(v, 0x00, 0x50), v, false });
    // window 2^27, content size 1000 in two bytes
    cases.add(new Object[] { rawBlockFrame(v, 0x40, 0x88, fcs & 0xFF, fcs >>> 8), v, false });
    // a single segment frame with content size, written by the one-shot compressor
    cases.add(new Object[] { small, v, false });
    cases.add(new Object[] { streamFramesWithWindow(v, 20), v, false });
    // window 2^27, 2^20 + 2^17, and the default window of a streaming compressor at level 3, 2^21
    cases.add(new Object[] { window27, v, true });
    cases.add(new Object[] { rawBlockFrame(v, 0x00, 0x51), v, true });
    cases.add(new Object[] { streamFrames(v, 3, false), v, true });
    cases.add(new Object[] { concat(skippable(10), window27), v, true });
    cases.add(new Object[] { concat(small, window27), concat(v, v), true });
    cases.add(new Object[] { concat(small, skippable(3), small), concat(v, v), false });
    for (Object[] c : cases) {
      byte[] compressed = (byte[]) c[0];
      byte[] expected = (byte[]) c[1];
      boolean freed = (Boolean) c[2];
      for (boolean oneByte : new boolean[] { false, true }) {
        String what = "case " + cases.indexOf(c) + ", one byte reads " + oneByte;
        int live = ZstdDecompressor.LIVE_FRAME_CONTEXTS.get();
        Decompressor d = codec.createDecompressor();
        InputStream lower =
          oneByte ? new OneByteStream(compressed) : new ByteArrayInputStream(compressed);
        try (CompressionInputStream in = codec.createInputStream(lower, d)) {
          assertArrayEquals(expected, readAll(in), what);
        }
        d.reset();
        assertEquals(freed ? 0 : 1, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get() - live, what);
        d.end();
        assertEquals(live, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get(), what);
      }
    }
  }

  @Test
  public void testReadAfterContextFreed() throws IOException {
    // A stream whose decompressor freed the frame format context, by a reset after a frame larger
    // than the retained size or by end, fails its next read with an IOException, and reads again
    // after its state is reset
    ZstdCodec codec = codec(false);
    byte[] large = data(3 * ZstdDecompressor.FRAME_CONTEXT_RETAINED_OUTPUT, 1);
    byte[] small = data(10_000, 2);
    for (boolean end : new boolean[] { false, true }) {
      SegmentedStream lower = new SegmentedStream();
      lower.add(streamFrames(large, 3, false));
      lower.add(Zstd.compress(small, 3));
      lower.next();
      Decompressor d = codec.createDecompressor();
      CompressionInputStream in = codec.createInputStream(lower, d);
      byte[] part = new byte[2 * ZstdDecompressor.FRAME_CONTEXT_RETAINED_OUTPUT];
      int done = 0;
      while (done < part.length) {
        done += in.read(part, done, part.length - done);
      }
      assertArrayEquals(Arrays.copyOf(large, part.length), part);
      if (end) {
        d.end();
      } else {
        d.reset();
      }
      assertNull(((ZstdDecompressor) d).frameContext(), "end " + end);
      assertThrows(IOException.class, () -> in.read(part, 0, 1000), "end " + end);
      assertThrows(IOException.class, () -> in.read(part, 0, 1000), "end " + end);
      if (!end) {
        lower.next();
        in.resetState();
        assertArrayEquals(small, readAll(in));
      }
      in.close();
      d.end();
    }
  }

  @Test
  public void testResetState() throws IOException {
    // resetState detects the format again
    ZstdCodec codec = codec(false);
    byte[] a = data(10_000, 1);
    byte[] b = data(20_000, 2);
    SegmentedStream lower = new SegmentedStream();
    lower.add(Zstd.compress(a, 3));
    lower.add(blockFormat(codec, b));
    lower.add(Zstd.compress(b, 3));
    CompressionInputStream in = codec.createInputStream(lower, codec.createDecompressor());
    for (byte[] expected : new byte[][] { a, b, b }) {
      lower.next();
      in.resetState();
      assertArrayEquals(expected, readAll(in));
    }
    in.close();
  }

  @Test
  public void testWindowLimit() throws IOException {
    // A frame declaring a window over 2^27 is refused by the stream decoder, and a window of 2^27
    // is read. The frames are one frame without a content size, whose window descriptor is set to
    // each size; a window larger than the data needs is valid.
    byte[] in = data(200_000, 7);
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZstdOutputStream out = new ZstdOutputStream(baos, 3)) {
      out.write(in);
    }
    byte[] c = baos.toByteArray();
    // Neither a single segment nor a content size, so a window descriptor follows
    assertEquals(0, c[4]);
    ZstdCodec codec = codec(false);
    byte[] large = c.clone();
    large[5] = (byte) ((28 - 10) << 3);
    assertThrows(IOException.class, () -> stream(codec, codec.createDecompressor(), large));
    byte[] limit = c.clone();
    limit[5] = (byte) ((ZstdFormat.MAX_WINDOW_LOG - 10) << 3);
    assertArrayEquals(in, stream(codec, codec.createDecompressor(), limit));
  }

  @Test
  public void testOutputBufferBoundary() throws IOException {
    // Frames that end exactly when the output buffer fills, alone and followed by another frame
    ZstdCodec codec = codec(false);
    int b = ZstdDecompressorStream.FRAME_OUTPUT_BUFFER;
    for (int n : new int[] { b - 1, b, b + 1, 2 * b, 3 * b }) {
      byte[] in = new byte[n];
      for (int i = 0; i < n; i++) {
        in[i] = (byte) (i % 4093);
      }
      byte[] c = Zstd.compress(in, 3);
      assertArrayEquals(in, stream(codec, codec.createDecompressor(), c), "size " + n);
      assertArrayEquals(concat(in, in), stream(codec, codec.createDecompressor(), concat(c, c)),
        "size " + n + ", two frames");
    }
  }

  @Test
  public void testMalformedFrames() throws IOException {
    ZstdCodec codec = codec(false);
    byte[] in = data(50_000, 8);
    byte[] c = Zstd.compress(in, 3);
    // Truncated inside a frame, or after the magic number only, or trailing bytes too few for a
    // frame, or part of a second frame
    for (byte[] bad : new byte[][] { Arrays.copyOf(c, c.length - 1), Arrays.copyOf(c, 4),
      Arrays.copyOf(c, 7), concat(c, new byte[] { 0x28, (byte) 0xB5 }),
      concat(c, Arrays.copyOf(c, 3000)), concat(c, Arrays.copyOf(c, c.length - 1)) }) {
      assertThrows(IOException.class, () -> stream(codec, codec.createDecompressor(), bad),
        "length " + bad.length);
    }
  }

  @Test
  public void testNoProgress() {
    // An underlying stream that returns no data, after some, fails the read rather than looping
    ZstdCodec codec = codec(false);
    byte[] frame = Zstd.compress(data(5000, 9), 3);
    for (int prefix : new int[] { 0, 2, 4, 10 }) {
      byte[] start = Arrays.copyOf(frame, prefix);
      InputStream stalling = new InputStream() {
        private int pos;

        @Override
        public int read() {
          throw new UnsupportedOperationException();
        }

        @Override
        public int read(byte[] b, int off, int len) {
          if (pos < start.length) {
            int n = Math.min(len, start.length - pos);
            System.arraycopy(start, pos, b, off, n);
            pos += n;
            return n;
          }
          return 0;
        }
      };
      assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
        CompressionInputStream in = codec.createInputStream(stalling, codec.createDecompressor());
        IOException e = assertThrows(IOException.class, () -> readAll(in), "prefix " + prefix);
        assertTrue(e.getMessage().contains("no data"), e.toString());
      });
    }
  }
}
