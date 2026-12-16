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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.Supplier;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests the limit on what one chunk of the block format may decompress to, and on the length of a
 * compressed chunk, which the Java codecs derive from their buffer size, see {@link ChunkLimits}.
 */
@Tag(MediumTests.TAG)
public class TestChunkLimits {

  private static final int DEFAULT_BUFFER_SIZE = 256 * 1024;
  /** The limit for the default buffer size, and for any smaller one. */
  private static final int LIMIT = 64 * 1024 * 1024;
  private static final int ZSTD_BLOCK = 128 * 1024;

  @Test
  public void testLimitsFollowTheBufferSize() {
    assertEquals(LIMIT, ChunkLimits.maxDecompressedLength(DEFAULT_BUFFER_SIZE));
    assertEquals(LIMIT, ChunkLimits.maxDecompressedLength(1));
    assertEquals(LIMIT, ChunkLimits.maxDecompressedLength(4096));
    assertEquals(4 * LIMIT, ChunkLimits.maxDecompressedLength(1024 * 1024));
    assertEquals(Integer.MAX_VALUE - 8, ChunkLimits.maxDecompressedLength(1 << 28));
    assertEquals(LIMIT + LIMIT / 4 + 1024, ChunkLimits.maxCompressedLength(DEFAULT_BUFFER_SIZE));
    assertEquals(Integer.MAX_VALUE - 8, ChunkLimits.maxCompressedLength(1 << 28));
  }

  /**
   * The buffer in which a decompressor accumulates a chunk grows to a capacity an array can have
   * for every chunk length the streams accept, whatever the buffer size.
   */
  @Test
  public void testInputBufferGrowth() {
    final int max = Integer.MAX_VALUE - 8;
    // The next power of two, while that is less than 2^30
    assertEquals(2, ChunkLimits.grownInputCapacity(1, 1));
    assertEquals(1 << 19, ChunkLimits.grownInputCapacity(DEFAULT_BUFFER_SIZE + 1, 1));
    assertEquals(1 << 30, ChunkLimits.grownInputCapacity((1 << 30) - 1, 5));
    // From 2^30, what is needed
    assertEquals(1 << 30, ChunkLimits.grownInputCapacity(1L << 30, 5));
    assertEquals((1 << 30) + 1, ChunkLimits.grownInputCapacity(1L << 31, (1 << 30) + 1));
    assertEquals(max, ChunkLimits.grownInputCapacity(2L * max, max));
    assertThrows(IllegalArgumentException.class,
      () -> ChunkLimits.grownInputCapacity(2L * max, max + 1L));
    for (int bufferSize : new int[] { 1, 4096, DEFAULT_BUFFER_SIZE, 3343018, 3343019, 4 << 20,
      8 << 20, 1 << 28, 1 << 30, max }) {
      int limit = ChunkLimits.maxCompressedLength(bufferSize);
      for (long length : new long[] { bufferSize + 1L, (1L << 30) - bufferSize - 1,
        (1L << 30) - bufferSize, (1L << 30) - bufferSize + 1, 1L << 30, (1L << 31) - bufferSize - 1,
        (1L << 31) - bufferSize, limit - 1L, limit }) {
        if (length <= bufferSize || length > limit) {
          continue;
        }
        // As the decompressors call it: for a buffer of the buffer size, empty or holding nothing
        int capacity = ChunkLimits.grownInputCapacity(bufferSize + length, length);
        assertTrue(capacity >= length && capacity <= max,
          "capacity " + capacity + " for a chunk of " + length + ", buffer size " + bufferSize);
        capacity = ChunkLimits.grownInputCapacity(length, length);
        assertTrue(capacity >= length && capacity <= max,
          "capacity " + capacity + " for a chunk of " + length);
      }
    }
  }

  private static CompressionCodec codec(Supplier<CompressionCodec> supplier, String key,
    int bufferSize) {
    Configuration conf = new Configuration(false);
    if (bufferSize > 0) {
      conf.setInt(key, bufferSize);
    }
    CompressionCodec codec = supplier.get();
    ((Configurable) codec).setConf(conf);
    return codec;
  }

  private static byte value(long i) {
    return (byte) ((i >>> 10) * 31 + (i & 7));
  }

  /**
   * Writes the given number of bytes with one write to a codec whose buffer holds them all, so that
   * the stream has one chunk.
   */
  private static byte[] writeOneChunk(Supplier<CompressionCodec> supplier, String key, int length)
    throws IOException {
    byte[] data = new byte[length];
    for (int i = 0; i < length; i++) {
      data[i] = value(i);
    }
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (CompressionOutputStream out =
      codec(supplier, key, 128 * 1024 * 1024).createOutputStream(compressed)) {
      out.write(data, 0, length);
    }
    byte[] stream = compressed.toByteArray();
    int chunk = ((stream[4] & 0xFF) << 24) | ((stream[5] & 0xFF) << 16) | ((stream[6] & 0xFF) << 8)
      | (stream[7] & 0xFF);
    assertEquals(stream.length - 8, chunk, "the stream has one chunk");
    return stream;
  }

  /** Reads the stream to its end, checks the data read with the given check, and counts it. */
  private static long read(CompressionCodec codec, Decompressor decompressor, byte[] stream,
    boolean generated) throws IOException {
    long total = 0;
    byte[] buffer = new byte[1 << 16];
    InputStream raw = new ByteArrayInputStream(stream);
    try (CompressionInputStream in = decompressor == null
      ? codec.createInputStream(raw)
      : codec.createInputStream(raw, decompressor)) {
      int n;
      while ((n = in.read(buffer, 0, buffer.length)) > 0) {
        for (int i = 0; i < n; i++) {
          if (buffer[i] != (generated ? value(total + i) : (byte) 0x5a)) {
            throw new AssertionError("wrong data at " + (total + i));
          }
        }
        total += n;
      }
    }
    return total;
  }

  private static void assertNamesLimit(IOException e, String key, int limit) {
    String message = String.valueOf(e.getMessage());
    assertTrue(message.contains(key) && message.contains("limit of " + limit + " bytes"), message);
  }

  /**
   * A chunk a writer with a large buffer wrote: read with the default buffer size when it
   * decompresses to the limit, refused when it decompresses to one byte more, and read again by a
   * codec with a larger buffer size.
   */
  private static void checkWrittenChunks(Supplier<CompressionCodec> supplier, String key)
    throws IOException {
    CompressionCodec reader = codec(supplier, key, 0);
    String name = reader.getClass().getSimpleName();
    byte[] atLimit = writeOneChunk(supplier, key, LIMIT);
    assertEquals(LIMIT, read(reader, null, atLimit, true), name);
    // a small buffer size does not lower the limit
    assertEquals(LIMIT, read(codec(supplier, key, 4096), null, atLimit, true), name);

    byte[] overLimit = writeOneChunk(supplier, key, LIMIT + 1);
    HadoopDecompressor<?> decompressor = (HadoopDecompressor<?>) reader.createDecompressor();
    IOException e =
      assertThrows(IOException.class, () -> read(reader, decompressor, overLimit, true), name);
    assertNamesLimit(e, key, LIMIT);
    assertTrue(decompressor.outputBufferCapacity() <= LIMIT,
      name + ": an output buffer of " + decompressor.outputBufferCapacity());

    assertEquals(LIMIT + 1,
      read(codec(supplier, key, 2 * DEFAULT_BUFFER_SIZE), null, overLimit, true), name);
  }

  @Test
  public void testLz4() throws IOException {
    checkWrittenChunks(Lz4Codec::new, Lz4Codec.LZ4_BUFFER_SIZE_KEY);
  }

  @Test
  public void testSnappy() throws IOException {
    checkWrittenChunks(SnappyCodec::new, SnappyCodec.SNAPPY_BUFFER_SIZE_KEY);
  }

  @Test
  public void testLzo() throws IOException {
    checkWrittenChunks(LzoCodec::new, LzoCodec.LZO_BUFFER_SIZE_KEY);
  }

  @Test
  public void testZstd() throws IOException {
    checkWrittenChunks(ZstdCodec::new, ZstdCodec.ZSTD_BUFFER_SIZE_KEY);
  }

  private static void writeInt(ByteArrayOutputStream out, int value) {
    out.write(value >>> 24);
    out.write(value >>> 16);
    out.write(value >>> 8);
    out.write(value);
  }

  /**
   * A block format stream of one chunk, a Zstandard frame of blocks that each repeat one byte, four
   * bytes for 128 KiB of data, with or without the content size in the frame header.
   */
  private static byte[] zstdRepeats(long length, boolean contentSize) {
    ByteArrayOutputStream frame = new ByteArrayOutputStream();
    writeInt(frame, 0x28B52FFD);
    // a window of 128 KiB, and an eight byte content size if there is one
    frame.write(contentSize ? 0xC0 : 0x00);
    frame.write(0x38);
    if (contentSize) {
      for (int i = 0; i < 8; i++) {
        frame.write((int) (length >>> (8 * i)));
      }
    }
    long left = length;
    do {
      int size = (int) Math.min(left, ZSTD_BLOCK);
      left -= size;
      int header = (size << 3) | (1 << 1) | (left == 0 ? 1 : 0);
      frame.write(header);
      frame.write(header >>> 8);
      frame.write(header >>> 16);
      frame.write(0x5a);
    } while (left > 0);
    ByteArrayOutputStream stream = new ByteArrayOutputStream();
    writeInt(stream, (int) Math.min(length, (1 << 29) - 1));
    writeInt(stream, frame.size());
    stream.write(frame.toByteArray(), 0, frame.size());
    return stream.toByteArray();
  }

  /** Chunks that decompress to just under, exactly and just over the limit. */
  @Test
  public void testZstdChunkAtTheLimit() throws IOException {
    for (boolean contentSize : new boolean[] { true, false }) {
      String name = contentSize ? "with content size" : "without content size";
      CompressionCodec reader = codec(ZstdCodec::new, ZstdCodec.ZSTD_BUFFER_SIZE_KEY, 0);
      assertEquals(LIMIT - 1, read(reader, null, zstdRepeats(LIMIT - 1, contentSize), false), name);
      assertEquals(LIMIT, read(reader, null, zstdRepeats(LIMIT, contentSize), false), name);
      byte[] over = zstdRepeats(LIMIT + 1, contentSize);
      IOException e = assertThrows(IOException.class, () -> read(reader, null, over, false), name);
      assertNamesLimit(e, ZstdCodec.ZSTD_BUFFER_SIZE_KEY, LIMIT);
      // a larger buffer size raises the limit
      assertEquals(LIMIT + 1,
        read(codec(ZstdCodec::new, ZstdCodec.ZSTD_BUFFER_SIZE_KEY, 2 * DEFAULT_BUFFER_SIZE), null,
          over, false),
        name);
    }
  }

  /**
   * A chunk of a few KiB that decompresses to 1 GiB. With the content size in the frame header it
   * is refused before anything is allocated for it; without, when the data decoded reaches the
   * limit, in a buffer no larger than the limit.
   */
  @Test
  public void testZstdSmallChunkOfMuchData() throws IOException {
    for (boolean contentSize : new boolean[] { true, false }) {
      String name = contentSize ? "with content size" : "without content size";
      byte[] stream = zstdRepeats(1L << 30, contentSize);
      assertTrue(stream.length < 40000, "a stream of " + stream.length + " bytes");
      CompressionCodec reader = codec(ZstdCodec::new, ZstdCodec.ZSTD_BUFFER_SIZE_KEY, 0);
      HadoopDecompressor<?> decompressor = (HadoopDecompressor<?>) reader.createDecompressor();
      IOException e =
        assertThrows(IOException.class, () -> read(reader, decompressor, stream, false), name);
      assertNamesLimit(e, ZstdCodec.ZSTD_BUFFER_SIZE_KEY, LIMIT);
      int capacity = decompressor.outputBufferCapacity();
      if (contentSize) {
        assertEquals(DEFAULT_BUFFER_SIZE, capacity, name);
      } else {
        assertTrue(capacity <= LIMIT, name + ": an output buffer of " + capacity);
      }
    }
  }

  /**
   * A Snappy chunk that records a length above the limit is refused before anything is allocated
   * for it.
   */
  @Test
  public void testSnappyRecordedLengthAboveTheLimit() throws IOException {
    ByteArrayOutputStream stream = new ByteArrayOutputStream();
    int chunk = 4 * 1024 * 1024;
    writeInt(stream, LIMIT + 1);
    writeInt(stream, chunk);
    // the length, as a varint, and then literals
    for (int length = LIMIT + 1; length != 0; length >>>= 7) {
      stream.write((length & 0x7F) | (length > 0x7F ? 0x80 : 0));
    }
    while (stream.size() < 8 + chunk) {
      stream.write(0);
    }
    CompressionCodec reader = codec(SnappyCodec::new, SnappyCodec.SNAPPY_BUFFER_SIZE_KEY, 0);
    HadoopDecompressor<?> decompressor = (HadoopDecompressor<?>) reader.createDecompressor();
    IOException e = assertThrows(IOException.class,
      () -> read(reader, decompressor, stream.toByteArray(), false));
    assertNamesLimit(e, SnappyCodec.SNAPPY_BUFFER_SIZE_KEY, LIMIT);
    assertEquals(DEFAULT_BUFFER_SIZE, decompressor.outputBufferCapacity());
  }

  /** A compressed chunk length above the limit is refused before the chunk is read. */
  @Test
  public void testCompressedChunkLengthAboveTheLimit() throws IOException {
    int limit = ChunkLimits.maxCompressedLength(DEFAULT_BUFFER_SIZE);
    Object[][] codecs =
      { { (Supplier<CompressionCodec>) Lz4Codec::new, Lz4Codec.LZ4_BUFFER_SIZE_KEY },
        { (Supplier<CompressionCodec>) SnappyCodec::new, SnappyCodec.SNAPPY_BUFFER_SIZE_KEY },
        { (Supplier<CompressionCodec>) LzoCodec::new, LzoCodec.LZO_BUFFER_SIZE_KEY },
        { (Supplier<CompressionCodec>) BrotliCodec::new, BrotliCodec.BROTLI_BUFFER_SIZE_KEY },
        { (Supplier<CompressionCodec>) ZstdCodec::new, ZstdCodec.ZSTD_BUFFER_SIZE_KEY } };
    for (Object[] c : codecs) {
      @SuppressWarnings("unchecked")
      Supplier<CompressionCodec> supplier = (Supplier<CompressionCodec>) c[0];
      String key = (String) c[1];
      for (int length : new int[] { limit + 1, Integer.MAX_VALUE }) {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        writeInt(stream, 1000);
        writeInt(stream, length);
        stream.write(new byte[100], 0, 100);
        CompressionCodec reader = codec(supplier, key, 0);
        IOException e = assertThrows(IOException.class,
          () -> read(reader, null, stream.toByteArray(), false), key);
        String message = String.valueOf(e.getMessage());
        assertTrue(message.contains("compressed chunk length " + length) && message.contains(key),
          message);
      }
    }
  }
}
