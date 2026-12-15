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

import com.github.luben.zstd.Zstd;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.jpountz.lz4.LZ4Factory;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdInputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdStreamDecoder;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Inputs at the edges of the formats, each built by hand, on which the decoders must agree with the
 * reference decoders: valid Zstandard frames that few encoders produce, which must decode to their
 * data, and an LZ4 block with a run of length bytes too long for any length, which must be
 * rejected.
 */
@Tag(SmallTests.TAG)
public class TestDecoderEdgeInputs {

  private static final byte[] ZSTD_MAGIC = { 0x28, (byte) 0xb5, 0x2f, (byte) 0xfd };

  private static void write24(ByteArrayOutputStream out, int value) {
    out.write(value);
    out.write(value >>> 8);
    out.write(value >>> 16);
  }

  /** Decodes a valid frame by every way into the Zstandard decoder; all must give its data. */
  private static void assertDecodes(byte[] frame, byte[] expected) throws IOException {
    byte[] reference = new byte[expected.length];
    assertEquals(expected.length,
      Zstd.decompressByteArray(reference, 0, reference.length, frame, 0, frame.length), "zstd-jni");
    assertArrayEquals(expected, reference, "zstd-jni");
    reference = null;

    byte[] output = new byte[expected.length];
    assertEquals(expected.length,
      new ZstdDecompressor().decompress(frame, 0, frame.length, output, 0, output.length),
      "byte arrays");
    assertArrayEquals(expected, output, "byte arrays");

    ByteBuffer input = ByteBuffer.allocateDirect(frame.length);
    input.put(frame);
    input.flip();
    ByteBuffer direct = ByteBuffer.allocateDirect(expected.length);
    new ZstdDecompressor().decompress(input, direct);
    direct.flip();
    assertEquals(expected.length, direct.remaining(), "direct buffers");
    direct.get(output);
    assertArrayEquals(expected, output, "direct buffers");
    direct = null;

    Arrays.fill(output, (byte) 0);
    try (InputStream in = new ZstdInputStream(new ByteArrayInputStream(frame))) {
      int total = 0;
      for (int n = 0; n >= 0 && total < output.length;) {
        total += n;
        n = in.read(output, total, output.length - total);
      }
      assertEquals(expected.length, total, "input stream");
      assertEquals(-1, in.read(), "input stream");
    }
    assertArrayEquals(expected, output, "input stream");
  }

  /**
   * A sequences section may be as short as its sequence count, its compression modes, and a bit
   * stream of one byte: here the second block repeats the tables of the first, each of one code and
   * so with states of no bits, and its one sequence has no extra bits.
   */
  @Test
  public void testShortestSequencesSection() throws IOException {
    ByteArrayOutputStream frame = new ByteArrayOutputStream();
    frame.write(ZSTD_MAGIC, 0, 4);
    // a single segment frame of 8 bytes
    frame.write(0x20);
    frame.write(8);
    // a compressed block: one raw literal, then one sequence, with a table of one code for each of
    // literal length 1, the repeated offset, and match length 3, and an empty bit stream
    byte[] first = { 0x08, 'a', 0x01, 0x54, 0x01, 0x00, 0x00, 0x01 };
    write24(frame, first.length << 3 | 2 << 1);
    frame.write(first, 0, first.length);
    // the last block: one raw literal, then one sequence with the tables repeated
    byte[] second = { 0x08, 'b', 0x01, (byte) 0xfc, 0x01 };
    write24(frame, second.length << 3 | 2 << 1 | 1);
    frame.write(second, 0, second.length);
    assertDecodes(frame.toByteArray(), new byte[] { 'a', 'a', 'a', 'a', 'b', 'b', 'b', 'b' });
  }

  /**
   * A sequence may have 58 extra bits: 27 for an offset at the distance of the largest window, 15
   * for its match length and 16 for its literal length. Here such a sequence starts with seven bits
   * of the loaded eight bytes of the bit stream already consumed, and another sequence follows it.
   */
  @Test
  public void testSequenceWithMostExtraBitsAtWindowDistance() throws IOException {
    final int window = 1 << 27;
    final int blockSize = 128 * 1024;
    final int literalsLength = 65537;
    final int matchLengthBits = 1234;
    final int matchLength = 32771 + matchLengthBits;
    final int lastLiterals = 5;
    ByteArrayOutputStream frame = new ByteArrayOutputStream();
    frame.write(ZSTD_MAGIC, 0, 4);
    // no content size, a window of 128 MiB
    frame.write(0);
    frame.write(17 << 3);
    byte[] expected = new byte[window + literalsLength + matchLength + 3 + lastLiterals];
    // a window of data, in blocks of one repeated byte each
    for (int i = 0; i < window / blockSize; i++) {
      write24(frame, blockSize << 3 | 1 << 1);
      frame.write(i * 31 + 7);
      Arrays.fill(expected, i * blockSize, (i + 1) * blockSize, (byte) (i * 31 + 7));
    }
    // The fields of the bit stream of the last block, in the order they are read. With the
    // predefined literal length and match length tables, whose states are six bits, the states of
    // the first sequence are those of literal length code 35 and match length code 51, which are
    // followed by any state, and the states of the second those of codes 0. The offset codes are
    // all 27. The offsets are the size of the window.
    int[][] fields = { { 60, 6 }, { 58, 6 }, { 3, 27 }, { matchLengthBits, 15 },
      { literalsLength - 65536, 16 }, { 0, 6 }, { 0, 6 }, { 3, 27 } };
    int bits = 0;
    for (int[] field : fields) {
      bits += field[1];
    }
    byte[] stream = new byte[(bits + 8) / 8];
    int position = bits;
    // the end mark
    stream[position / 8] |= (byte) (1 << (position % 8));
    for (int[] field : fields) {
      for (int bit = field[1] - 1; bit >= 0; bit--) {
        position--;
        if ((field[0] >>> bit & 1) != 0) {
          stream[position / 8] |= (byte) (1 << (position % 8));
        }
      }
    }
    ByteArrayOutputStream block = new ByteArrayOutputStream();
    // the literals, one repeated byte, with a header of three bytes
    write24(block, 1 | 3 << 2 | (literalsLength + lastLiterals) << 4);
    block.write('L');
    // two sequences; predefined literal length and match length tables, one offset code
    block.write(2);
    block.write(1 << 4);
    block.write(27);
    block.write(stream, 0, stream.length);
    write24(frame, block.size() << 3 | 2 << 1 | 1);
    frame.write(block.toByteArray(), 0, block.size());

    int p = window;
    Arrays.fill(expected, p, p + literalsLength, (byte) 'L');
    p += literalsLength;
    for (int i = 0; i < matchLength + 3; i++, p++) {
      expected[p] = expected[p - window];
    }
    Arrays.fill(expected, p, p + lastLiterals, (byte) 'L');
    assertDecodes(frame.toByteArray(), expected);
  }

  /**
   * A run of LZ4 length bytes that adds up to more than any length is not a length: the block is
   * rejected, as the reference decoder rejects it, whatever the sum is modulo 2^32.
   */
  @Test
  public void testLz4LengthRunLongerThanAnyLength() {
    // 15 + 255 * 16843009 + 1 = 2^32 + 15
    final int run = 16843009;
    byte[] block = new byte[1 + run + 1 + 15];
    block[0] = (byte) 0xf0;
    Arrays.fill(block, 1, 1 + run, (byte) 0xff);
    block[1 + run] = 1;
    Arrays.fill(block, 2 + run, block.length, (byte) 'x');
    byte[] output = new byte[64];

    assertThrows(RuntimeException.class, () -> LZ4Factory.fastestInstance().safeDecompressor()
      .decompress(block, 0, block.length, output, 0, output.length), "lz4-java");
    assertThrows(MalformedInputException.class,
      () -> new Lz4Decompressor().decompress(block, 0, block.length, output, 0, output.length),
      "literal length, byte arrays");
    ByteBuffer input = ByteBuffer.allocateDirect(block.length);
    input.put(block);
    input.flip();
    assertThrows(MalformedInputException.class,
      () -> new Lz4Decompressor().decompress(input, ByteBuffer.allocateDirect(output.length)),
      "literal length, direct buffers");

    // the same run as the length of a match: four literals, a match at distance 1, and the last
    // five literals
    byte[] match = new byte[1 + 4 + 2 + run + 1 + 1 + 5];
    match[0] = (byte) 0x4f;
    Arrays.fill(match, 1, 5, (byte) 'x');
    match[5] = 1;
    Arrays.fill(match, 7, 7 + run, (byte) 0xff);
    // 15 + 255 * 16843009 + 226 + 4 = 2^32 + 244
    match[7 + run] = (byte) 226;
    match[8 + run] = 0x50;
    Arrays.fill(match, 9 + run, match.length, (byte) 'y');
    byte[] large = new byte[1024];
    assertThrows(RuntimeException.class, () -> LZ4Factory.fastestInstance().safeDecompressor()
      .decompress(match, 0, match.length, large, 0, large.length), "lz4-java");
    assertThrows(MalformedInputException.class,
      () -> new Lz4Decompressor().decompress(match, 0, match.length, large, 0, large.length),
      "match length, byte arrays");
    ByteBuffer matchInput = ByteBuffer.allocateDirect(match.length);
    matchInput.put(match);
    matchInput.flip();
    assertThrows(MalformedInputException.class,
      () -> new Lz4Decompressor().decompress(matchInput, ByteBuffer.allocateDirect(large.length)),
      "match length, direct buffers");
  }

  /**
   * An LZ4 block that holds data is rejected when there is no room for output at all, and the
   * position of an output buffer does not move.
   */
  @Test
  public void testLz4BlockIntoNoOutput() {
    byte[] block = { 0x10, 'x' };
    assertThrows(MalformedInputException.class,
      () -> new Lz4Decompressor().decompress(block, 0, block.length, new byte[8], 4, 0),
      "byte arrays");
    for (boolean direct : new boolean[] { false, true }) {
      ByteBuffer input = direct ? ByteBuffer.allocateDirect(2) : ByteBuffer.allocate(2);
      input.put(block);
      input.flip();
      ByteBuffer output = direct ? ByteBuffer.allocateDirect(8) : ByteBuffer.allocate(8);
      output.position(4);
      output.limit(4);
      assertThrows(MalformedInputException.class,
        () -> new Lz4Decompressor().decompress(input, output), direct ? "direct" : "heap");
      assertEquals(4, output.position(), direct ? "direct" : "heap");
    }
    // the empty block decodes to nothing
    assertEquals(0, new Lz4Decompressor().decompress(new byte[] { 0 }, 0, 1, new byte[8], 4, 0));
  }

  /** The stream decoder checks the ranges it is given, whatever the stream holds. */
  @Test
  public void testStreamDecoderRanges() {
    byte[] frame =
      { 0x28, (byte) 0xb5, 0x2f, (byte) 0xfd, 0x20, 4, 0x21, 0, 0, 'd', 'a', 't', 'a' };
    for (int[] range : new int[][] { { 2, 4 }, { -1, 2 }, { 0, -1 }, { 5, 0 },
      { 1, Integer.MAX_VALUE } }) {
      ZstdStreamDecoder decoder = new ZstdStreamDecoder(1 << 20);
      assertThrows(IndexOutOfBoundsException.class,
        () -> decoder.read(new ByteArrayInputStream(frame), new byte[4], range[0], range[1]),
        "read " + range[0] + ", " + range[1]);
      assertThrows(IndexOutOfBoundsException.class,
        () -> decoder.prepend(new byte[4], range[0], range[1]),
        "prepend " + range[0] + ", " + range[1]);
    }
  }
}
