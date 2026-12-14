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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.function.Supplier;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdInputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdOutputStream;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Format validation tests for the decoders in {@code org.apache.hadoop.hbase.io.compress.pure.lib}.
 * <p>
 * Each decoder must reject input that does not follow its format with the exception it documents
 * for that purpose ({@link MalformedInputException}; the Snappy decoder also uses
 * {@link IllegalArgumentException} when the recorded length does not fit the output), and must
 * never fail in any other way. This is checked for truncated input, for input with corrupted bytes,
 * for corrupted length fields, and for matches that refer to data before the start of the output,
 * through the byte array API and the ByteBuffer API with heap and direct buffers.
 * <p>
 * All inputs are generated from fixed seeds.
 */
@Tag(SmallTests.TAG)
public class TestAircompressorFormatValidation {

  private static final long SEED = 0x466f726d61745631L;

  private static final int CORRUPTION_TRIALS = 1500;

  /** The block codecs under test. */
  enum Codec {
    LZ4(Lz4Compressor::new, Lz4Decompressor::new),
    LZO(LzoCompressor::new, LzoDecompressor::new),
    SNAPPY(SnappyCompressor::new, SnappyDecompressor::new),
    ZSTD(ZstdCompressor::new, ZstdDecompressor::new);

    final Supplier<Compressor> compressor;
    final Supplier<Decompressor> decompressor;

    Codec(Supplier<Compressor> compressor, Supplier<Decompressor> decompressor) {
      this.compressor = compressor;
      this.decompressor = decompressor;
    }
  }

  /** The ways the decoders are called. */
  enum Memory {
    ARRAY,
    HEAP_BUFFER,
    DIRECT_BUFFER
  }

  private static byte[] text(int size, long seed) {
    String[] words = { "region", "server", "table", "family", "qualifier", "timestamp", "value",
      "row", "cell", "block", "index", "bloom", "flush", "memstore", "compaction", "the", "a" };
    Random rand = new Random(seed);
    StringBuilder sb = new StringBuilder(size + 16);
    while (sb.length() < size) {
      sb.append(words[rand.nextInt(words.length)]).append(rand.nextInt(4) == 0 ? '\n' : ' ');
      if (rand.nextInt(8) == 0) {
        sb.append(rand.nextInt(100000));
      }
    }
    return Arrays.copyOf(sb.toString().getBytes(StandardCharsets.US_ASCII), size);
  }

  private static byte[] mixed(int size, long seed) {
    // Runs of repeated short patterns between random stretches, so that compressed output holds
    // literals and matches at short and long distances
    Random rand = new Random(seed);
    byte[] data = new byte[size];
    int i = 0;
    while (i < size) {
      int n = Math.min(size - i, 1 + rand.nextInt(200));
      if (rand.nextBoolean()) {
        byte[] pattern = new byte[1 + rand.nextInt(12)];
        rand.nextBytes(pattern);
        for (int j = 0; j < n; j++) {
          data[i + j] = pattern[j % pattern.length];
        }
      } else {
        for (int j = 0; j < n; j++) {
          data[i + j] = (byte) rand.nextInt(256);
        }
      }
      i += n;
    }
    return data;
  }

  private static byte[][] inputs() {
    return new byte[][] { text(3000, SEED), mixed(5000, SEED + 1), text(200, SEED + 2) };
  }

  private static byte[] compress(Codec codec, byte[] data) {
    Compressor compressor = codec.compressor.get();
    byte[] out = new byte[compressor.maxCompressedLength(data.length)];
    int n = compressor.compress(data, 0, data.length, out, 0, out.length);
    return Arrays.copyOf(out, n);
  }

  private static ByteBuffer buffer(Memory memory, int capacity) {
    return memory == Memory.DIRECT_BUFFER
      ? ByteBuffer.allocateDirect(capacity)
      : ByteBuffer.allocate(capacity);
  }

  /**
   * Decodes {@code input} into a fresh output of {@code capacity} bytes and returns the decoded
   * bytes. Inputs and outputs are placed at non-zero offsets.
   */
  private static byte[] decode(Codec codec, Memory memory, byte[] input, int capacity) {
    Decompressor decompressor = codec.decompressor.get();
    if (memory == Memory.ARRAY) {
      byte[] in = new byte[input.length + 7];
      System.arraycopy(input, 0, in, 3, input.length);
      byte[] out = new byte[capacity + 9];
      int n = decompressor.decompress(in, 3, input.length, out, 5, capacity);
      return Arrays.copyOfRange(out, 5, 5 + n);
    }
    ByteBuffer in = buffer(memory, input.length + 7);
    in.position(3);
    in.put(input);
    in.flip();
    in.position(3);
    ByteBuffer out = buffer(memory, capacity + 9);
    out.position(5);
    out.limit(5 + capacity);
    decompressor.decompress(in, out);
    byte[] result = new byte[out.position() - 5];
    out.flip();
    out.position(5);
    out.get(result);
    return result;
  }

  private static boolean isDocumentedFailure(Codec codec, RuntimeException e) {
    return e instanceof MalformedInputException
      || (codec == Codec.SNAPPY && e.getClass() == IllegalArgumentException.class);
  }

  /** Decodes and accepts either a result or a documented failure, and nothing else. */
  private static byte[] decodeOrReject(Codec codec, Memory memory, byte[] input, int capacity,
    String what) {
    try {
      byte[] result = decode(codec, memory, input, capacity);
      assertTrue(result.length <= capacity, what + ": output longer than its capacity");
      return result;
    } catch (RuntimeException e) {
      if (!isDocumentedFailure(codec, e)) {
        throw new AssertionError(what + ": unexpected " + e, e);
      }
      return null;
    }
  }

  private static void assertRejected(Codec codec, Memory memory, byte[] input, int capacity,
    String what) {
    try {
      byte[] result = decode(codec, memory, input, capacity);
      fail(what + ": expected the input to be rejected, but it decoded to " + result.length
        + " bytes");
    } catch (RuntimeException e) {
      if (!isDocumentedFailure(codec, e)) {
        throw new AssertionError(what + ": unexpected " + e, e);
      }
    }
  }

  @Test
  public void testValidInput() {
    // The baseline for the other tests: the unmodified input decodes in every mode
    for (Codec codec : Codec.values()) {
      for (byte[] data : inputs()) {
        byte[] compressed = compress(codec, data);
        for (Memory memory : Memory.values()) {
          assertArrayEquals(data, decode(codec, memory, compressed, data.length),
            codec + " " + memory);
        }
      }
    }
  }

  @Test
  public void testTruncatedInput() {
    for (Codec codec : Codec.values()) {
      for (byte[] data : inputs()) {
        byte[] compressed = compress(codec, data);
        for (Memory memory : Memory.values()) {
          for (int length = 0; length < compressed.length; length++) {
            String what = codec + " " + memory + " truncated to " + length + " of "
              + compressed.length + " bytes";
            byte[] result =
              decodeOrReject(codec, memory, Arrays.copyOf(compressed, length), data.length, what);
            // A prefix of a valid block can never reproduce all of the data
            assertTrue(result == null || result.length < data.length, what);
          }
        }
      }
    }
  }

  @Test
  public void testCorruptedInput() {
    Random rand = new Random(SEED + 10);
    for (Codec codec : Codec.values()) {
      for (byte[] data : inputs()) {
        byte[] compressed = compress(codec, data);
        for (int trial = 0; trial < CORRUPTION_TRIALS; trial++) {
          byte[] corrupt = compressed.clone();
          int changes = 1 + rand.nextInt(3);
          for (int i = 0; i < changes; i++) {
            corrupt[rand.nextInt(corrupt.length)] = (byte) rand.nextInt(256);
          }
          Memory memory = Memory.values()[trial % Memory.values().length];
          // Decode into exactly enough space, and into much more than enough
          int capacity = rand.nextBoolean() ? data.length : data.length * 3 + 64;
          decodeOrReject(codec, memory, corrupt, capacity,
            codec + " " + memory + " corruption trial " + trial);
        }
      }
    }
  }

  private static byte[] bytes(int... values) {
    byte[] b = new byte[values.length];
    for (int i = 0; i < values.length; i++) {
      b[i] = (byte) values[i];
    }
    return b;
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.write(part, 0, part.length);
    }
    return out.toByteArray();
  }

  /**
   * A Zstandard frame of one compressed block with no checksum, a 1 KiB window and a four byte
   * content size. The window, not the content size, limits the block size, so that hand-built
   * blocks larger than their content are within the limit.
   */
  private static byte[] zstdFrame(int contentSize, byte[] block) {
    int header = 1 | (2 << 1) | (block.length << 3); // last block, compressed, block size
    return concat(zstdFrameHeader(contentSize),
      bytes(header & 0xFF, (header >>> 8) & 0xFF, (header >>> 16) & 0xFF), block);
  }

  /** The magic number and the frame header of {@link #zstdFrame}. */
  private static byte[] zstdFrameHeader(int contentSize) {
    return concat(bytes(0x28, 0xB5, 0x2F, 0xFD), // magic number
      bytes(0x80, 0x00), // four byte content size, not single segment; 1 KiB window
      bytes(contentSize & 0xFF, (contentSize >>> 8) & 0xFF, (contentSize >>> 16) & 0xFF,
        contentSize >>> 24));
  }

  /**
   * A compressed block holding no literals and one sequence: literal length 0, match length 3, and
   * the given offset code with its extra bits, all symbols coded in RLE mode.
   */
  private static byte[] zstdBlockOneSequence(int offsetCode, int extraBits) {
    return concat(bytes(0x00), // raw literals, size 0
      bytes(0x01), // one sequence
      bytes(0x54), // RLE mode for literal lengths, offsets and match lengths
      bytes(0x00, offsetCode, 0x00), // the RLE symbols: literal length, offset, match length codes
      // The bit stream holds only the offset's extra bits, under the end mark
      bytes((1 << offsetCode) | extraBits));
  }

  @Test
  public void testCorruptedLengths() {
    byte[] data = text(3000, SEED + 20);
    for (Memory memory : Memory.values()) {
      // LZ4: a literal length that runs past the end of the input
      assertRejected(Codec.LZ4, memory, bytes(0xF0, 0xFF, 0xFF, 0xFF, 0x10, 'a', 'b', 'c'), 4096,
        "LZ4 literal length past the input " + memory);
      // LZ4: a match length that runs past the end of the output
      byte[] lz4 = concat(bytes(0x1F, 'a', 0x01, 0x00, 0xFF, 0xFF, 0x00),
        bytes(0x50, 'b', 'c', 'd', 'e', 'f'));
      assertRejected(Codec.LZ4, memory, lz4, 64, "LZ4 match length past the output " + memory);

      // LZO: a first literal run longer than the input
      assertRejected(Codec.LZO, memory, bytes(17 + 40, 'a', 'b', 'c', 0x11, 0x00, 0x00), 4096,
        "LZO literal length past the input " + memory);

      // Snappy: a recorded length larger than the output
      byte[] snappy = compress(Codec.SNAPPY, data);
      assertRejected(Codec.SNAPPY, memory, snappy, data.length - 1,
        "Snappy recorded length larger than the output " + memory);
      // Snappy: a recorded length smaller than the data
      byte[] shorter = concat(bytes(0x04), Arrays.copyOfRange(snappy, 2, snappy.length));
      assertRejected(Codec.SNAPPY, memory, shorter, data.length,
        "Snappy recorded length smaller than the data " + memory);
      // Snappy: a literal longer than the input
      assertRejected(Codec.SNAPPY, memory, bytes(0x40, 0xF0, 0x3F, 'a', 'b'), 64,
        "Snappy literal length past the input " + memory);
      // Snappy: a recorded length with too many bytes
      assertRejected(Codec.SNAPPY, memory, bytes(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x01), 64,
        "Snappy recorded length too long " + memory);

      // Zstandard: a block size larger than the input
      byte[] zstd = compress(Codec.ZSTD, data);
      byte[] badBlock = zstd.clone();
      // The block header follows the 4 byte magic number and the frame header. Its third byte
      // holds the high bits of the block size.
      badBlock[4 + zstdFrameHeaderSize(zstd[4]) + 2] = (byte) 0x7F;
      assertRejected(Codec.ZSTD, memory, badBlock, data.length,
        "Zstandard block size past the input " + memory);
      // Zstandard: a sequence whose match runs past the end of the output
      byte[] longMatch = zstdFrame(4, concat(bytes(0x08, 'a'), // raw literals, size 1
        bytes(0x01, 0x54, 0x01, 0x02, 0x1F), // one sequence, RLE: 1 literal, offset 1, match 34
        bytes(0x04))); // bit stream: two extra offset bits (0), under the end mark
      assertRejected(Codec.ZSTD, memory, longMatch, 8, "Zstandard match past the output " + memory);
      // Zstandard: a single segment frame with an eight byte content size too large for a long
      byte[] hugeContent = concat(bytes(0x28, 0xB5, 0x2F, 0xFD, 0xE0),
        bytes(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF), bytes(0x01, 0x00, 0x00));
      assertRejected(Codec.ZSTD, memory, hugeContent, 64, "Zstandard content size " + memory);
    }
  }

  /** The size of a Zstandard frame header without a dictionary id, from its descriptor byte. */
  private static int zstdFrameHeaderSize(byte descriptor) {
    int flag = (descriptor & 0xFF) >>> 6;
    boolean singleSegment = (descriptor & 0x20) != 0;
    int[] contentSizeBytes = { singleSegment ? 1 : 0, 2, 4, 8 };
    // The descriptor, the window descriptor if not single segment, and the content size
    return 1 + (singleSegment ? 0 : 1) + contentSizeBytes[flag];
  }

  @Test
  public void testOffsetBeforeStartOfOutput() {
    for (Memory memory : Memory.values()) {
      // LZ4: one literal, then a match five bytes back, then the required final literals
      assertRejected(Codec.LZ4, memory,
        concat(bytes(0x10, 'a', 0x05, 0x00), bytes(0x50, 'b', 'c', 'd', 'e', 'f')), 64,
        "LZ4 " + memory);
      // LZ4: a match offset of zero
      assertRejected(Codec.LZ4, memory,
        concat(bytes(0x10, 'a', 0x00, 0x00), bytes(0x50, 'b', 'c', 'd', 'e', 'f')), 64,
        "LZ4 zero offset " + memory);

      // LZO: one literal, then a three byte match nine bytes back, then the end marker
      assertRejected(Codec.LZO, memory, bytes(18, 'a', 0x40, 0x01, 0x11, 0x00, 0x00), 64,
        "LZO " + memory);

      // Snappy: one literal, then a four byte copy five bytes back
      assertRejected(Codec.SNAPPY, memory, bytes(0x05, 0x00, 'a', 0x01, 0x05), 64,
        "Snappy " + memory);
      // Snappy: a copy with offset zero
      assertRejected(Codec.SNAPPY, memory, bytes(0x05, 0x00, 'a', 0x01, 0x00), 64,
        "Snappy zero offset " + memory);

      // Zstandard: a first sequence that copies from 60 bytes before the start
      assertRejected(Codec.ZSTD, memory, zstdFrame(3, zstdBlockOneSequence(5, 0x1F)), 64,
        "Zstandard " + memory);
    }
  }

  @Test
  public void testHandBuiltValidInputsDecode() {
    // Inputs built field by field as in the tests above, with every field valid, decode
    for (Memory memory : Memory.values()) {
      assertArrayEquals("aaaaabcdef".getBytes(StandardCharsets.US_ASCII),
        decode(Codec.LZ4, memory,
          concat(bytes(0x10, 'a', 0x01, 0x00), bytes(0x50, 'b', 'c', 'd', 'e', 'f')), 64),
        "LZ4 " + memory);
      assertArrayEquals("aaaa".getBytes(StandardCharsets.US_ASCII),
        decode(Codec.LZO, memory, bytes(18, 'a', 0x20 | 1, 0x00, 0x00, 0x11, 0x00, 0x00), 64),
        "LZO " + memory);
      assertArrayEquals("aaaaa".getBytes(StandardCharsets.US_ASCII),
        decode(Codec.SNAPPY, memory, bytes(0x05, 0x00, 'a', 0x01, 0x01), 64), "Snappy " + memory);
      assertArrayEquals("aaaa".getBytes(StandardCharsets.US_ASCII),
        decode(Codec.ZSTD, memory, zstdFrame(4, concat(bytes(0x08, 'a'), // raw literals, size 1
          bytes(0x01, 0x54, 0x01, 0x02, 0x00), // one sequence, RLE: 1 literal, offset 1, match 3
          bytes(0x04))), 64), // bit stream: two extra offset bits (0), under the end mark
        "Zstandard " + memory);
    }
  }

  /**
   * A Zstandard frame with the frame header of {@link #zstdFrame} and the given compressed blocks,
   * the last marked as such.
   */
  private static byte[] zstdFrameOfBlocks(int contentSize, byte[]... blocks) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] header = zstdFrameHeader(contentSize);
    out.write(header, 0, header.length);
    for (int i = 0; i < blocks.length; i++) {
      int blockHeader = (i == blocks.length - 1 ? 1 : 0) | (2 << 1) | (blocks[i].length << 3);
      out.write(blockHeader & 0xFF);
      out.write((blockHeader >>> 8) & 0xFF);
      out.write((blockHeader >>> 16) & 0xFF);
      out.write(blocks[i], 0, blocks[i].length);
    }
    return out.toByteArray();
  }

  /**
   * A compressed block of Huffman coded literals in one stream and no sequences. The Huffman table
   * is described by the given weights, four bits each, for symbols 0 and up; the weight of the next
   * symbol is implied.
   */
  private static byte[] zstdHuffmanBlock(int literals, int[] weights, byte[] stream) {
    byte[] table = new byte[1 + (weights.length + 1) / 2];
    table[0] = (byte) (127 + weights.length);
    for (int i = 0; i < weights.length; i++) {
      table[1 + i / 2] |= (byte) (weights[i] << (i % 2 == 0 ? 4 : 0));
    }
    // compressed literals, one stream, 10 bit sizes
    int header = 2 | (literals << 4) | ((table.length + stream.length) << 14);
    return concat(bytes(header & 0xFF, (header >>> 8) & 0xFF, (header >>> 16) & 0xFF), table,
      stream, bytes(0x00)); // no sequences
  }

  /** As {@link #zstdHuffmanBlock}, with literals coded with the previous block's Huffman table. */
  private static byte[] zstdRepeatedTableBlock(int literals, byte[] stream) {
    int header = 3 | (literals << 4) | (stream.length << 14);
    return concat(bytes(header & 0xFF, (header >>> 8) & 0xFF, (header >>> 16) & 0xFF), stream,
      bytes(0x00));
  }

  /**
   * Eight literals, 0 1 1 0 1 0 0 1, coded with one bit each, as by a table of two symbols of
   * weight one, read from the end of the stream down from the bit above them.
   */
  private static final byte[] HUFFMAN_STREAM = bytes(0x69, 0x01);

  private static final byte[] HUFFMAN_LITERALS = bytes(0, 1, 1, 0, 1, 0, 0, 1);

  private static void assertZstdRejected(byte[] frame, int capacity, String what) {
    for (Memory memory : Memory.values()) {
      assertRejected(Codec.ZSTD, memory, frame, capacity, what + " " + memory);
    }
  }

  @Test
  public void testZstdHuffmanTables() {
    byte[] twice = concat(HUFFMAN_LITERALS, HUFFMAN_LITERALS);
    for (Memory memory : Memory.values()) {
      // Valid: a table, and a second block that uses it again
      assertArrayEquals(HUFFMAN_LITERALS,
        decode(Codec.ZSTD, memory,
          zstdFrameOfBlocks(8, zstdHuffmanBlock(8, new int[] { 1 }, HUFFMAN_STREAM)), 64),
        "one table " + memory);
      assertArrayEquals(twice,
        decode(Codec.ZSTD, memory,
          zstdFrameOfBlocks(16, zstdHuffmanBlock(8, new int[] { 1 }, HUFFMAN_STREAM),
            zstdRepeatedTableBlock(8, HUFFMAN_STREAM)),
          64),
        "table used again " + memory);
      byte[] frame = zstdFrameOfBlocks(8, zstdHuffmanBlock(8, new int[] { 1 }, HUFFMAN_STREAM));
      assertArrayEquals(twice, decode(Codec.ZSTD, memory, concat(frame, frame), 64),
        "two frames " + memory);
    }
    // A table is only used again within its frame
    assertZstdRejected(zstdFrameOfBlocks(8, zstdRepeatedTableBlock(8, HUFFMAN_STREAM)), 64,
      "no table to use again");
    assertZstdRejected(
      concat(zstdFrameOfBlocks(8, zstdHuffmanBlock(8, new int[] { 1 }, HUFFMAN_STREAM)),
        zstdFrameOfBlocks(8, zstdRepeatedTableBlock(8, HUFFMAN_STREAM))),
      64, "table of the previous frame");
    // Weights and the table log they give are at most 12
    assertZstdRejected(zstdFrameOfBlocks(8, zstdHuffmanBlock(8, new int[] { 13 }, HUFFMAN_STREAM)),
      64, "weight above the maximum");
    assertZstdRejected(
      zstdFrameOfBlocks(8, zstdHuffmanBlock(8, new int[] { 12, 12 }, HUFFMAN_STREAM)), 64,
      "table log above the maximum");
    // The weights must leave room for the implied weight, a power of two
    assertZstdRejected(
      zstdFrameOfBlocks(8, zstdHuffmanBlock(8, new int[] { 2, 2, 1 }, HUFFMAN_STREAM)), 64,
      "implied weight not a power of two");
    assertZstdRejected(zstdFrameOfBlocks(8, zstdHuffmanBlock(8, new int[] { 0 }, HUFFMAN_STREAM)),
      64, "no weights");
    // At least two symbols have weight one, the longest code
    assertZstdRejected(zstdFrameOfBlocks(8, zstdHuffmanBlock(8, new int[] { 2 }, HUFFMAN_STREAM)),
      64, "fewer than two symbols of weight one");
  }

  private static byte[] zstdStream(byte[] data) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (OutputStream zstd = new ZstdOutputStream(out)) {
      zstd.write(data);
    }
    return out.toByteArray();
  }

  /** Reads a Zstandard stream; returns the bytes read, or null on a documented failure. */
  private static byte[] readZstdStream(byte[] input, String what) {
    try (InputStream in = new ZstdInputStream(new ByteArrayInputStream(input))) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[777];
      int n;
      while ((n = in.read(buf)) > 0) {
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    } catch (MalformedInputException | IOException e) {
      return null;
    } catch (RuntimeException e) {
      throw new AssertionError(what + ": unexpected " + e, e);
    }
  }

  @Test
  public void testZstdStream() throws IOException {
    Random rand = new Random(SEED + 30);
    for (byte[] data : inputs()) {
      byte[] compressed = zstdStream(data);
      assertArrayEquals(data, readZstdStream(compressed, "valid stream"));
      for (int length = 0; length < compressed.length; length++) {
        byte[] result = readZstdStream(Arrays.copyOf(compressed, length), "truncated " + length);
        assertTrue(result == null || result.length < data.length, "truncated " + length);
      }
      for (int trial = 0; trial < CORRUPTION_TRIALS; trial++) {
        byte[] corrupt = compressed.clone();
        corrupt[rand.nextInt(corrupt.length)] = (byte) rand.nextInt(256);
        readZstdStream(corrupt, "corruption trial " + trial);
      }
    }
    // A stream whose first sequence copies from before the start of the output
    assertNull(readZstdStream(zstdFrame(3, zstdBlockOneSequence(5, 0x1F)), "offset"));
  }

  @Test
  public void testRejectionIsRepeatable() {
    // A decoder instance that rejected input decodes valid input afterwards
    for (Codec codec : Codec.values()) {
      Decompressor decompressor = codec.decompressor.get();
      byte[] data = text(3000, SEED + 40);
      byte[] compressed = compress(codec, data);
      byte[] out = new byte[data.length];
      assertThrows(RuntimeException.class, () -> decompressor.decompress(compressed, 0,
        compressed.length / 2, out, 0, out.length / 4));
      assertEquals(data.length,
        decompressor.decompress(compressed, 0, compressed.length, out, 0, out.length));
      assertArrayEquals(data, out, codec.toString());
    }
  }
}
