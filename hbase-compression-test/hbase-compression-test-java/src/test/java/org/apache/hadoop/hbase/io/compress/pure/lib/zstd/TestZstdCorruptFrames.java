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
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.github.luben.zstd.Zstd;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.SplittableRandom;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Zstandard frames that break a rule of the format the decoder checks: each must be rejected as
 * malformed input, with the message of the check, by every way into the decoder: the byte array
 * API, the ByteBuffer API with heap and with direct buffers (the latter decoded by the decoder for
 * any kind of memory), and the input stream. zstd-jni must reject each frame too.
 */
@Tag(SmallTests.TAG)
public class TestZstdCorruptFrames {

  private static final int CAPACITY = 1 << 20;

  private static byte[] hex(String hex) {
    byte[] b = new byte[hex.length() / 2];
    for (int i = 0; i < b.length; i++) {
      b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
    }
    return b;
  }

  private static void assertMessage(Throwable e, String message, String what) {
    assertTrue(String.valueOf(e.getMessage()).contains(message),
      what + ": expected \"" + message + "\", was " + e);
  }

  /** Every entry point rejects {@code frame} with {@code message}, and so does zstd-jni. */
  private static void assertRejected(byte[] frame, String message) throws IOException {
    assertThrows(RuntimeException.class,
      () -> Zstd.decompressByteArray(new byte[CAPACITY], 0, CAPACITY, frame, 0, frame.length),
      "zstd-jni accepts the frame");

    MalformedInputException e =
      assertThrows(MalformedInputException.class, () -> new ZstdDecompressor().decompress(frame, 0,
        frame.length, new byte[CAPACITY], 0, CAPACITY), "byte arrays");
    assertMessage(e, message, "byte arrays");

    e = assertThrows(MalformedInputException.class, () -> new ZstdDecompressor()
      .decompress(ByteBuffer.wrap(frame), ByteBuffer.allocate(CAPACITY)), "heap buffers");
    assertMessage(e, message, "heap buffers");

    ByteBuffer input = ByteBuffer.allocateDirect(frame.length);
    input.put(frame);
    input.flip();
    e = assertThrows(MalformedInputException.class,
      () -> new ZstdDecompressor().decompress(input, ByteBuffer.allocateDirect(CAPACITY)),
      "direct buffers");
    assertMessage(e, message, "direct buffers");

    try (InputStream in = new ZstdInputStream(new ByteArrayInputStream(frame))) {
      byte[] buffer = new byte[4096];
      long total = 0;
      for (int n = 0; n >= 0; n = in.read(buffer, 0, buffer.length)) {
        total += n;
      }
      fail("the input stream accepts the frame, " + total + " bytes");
    } catch (MalformedInputException expected) {
      assertMessage(expected, message, "input stream");
    }
  }

  /**
   * A frame of one compressed block whose literals section holds {@code size} literals in four
   * Huffman streams, taken from {@code streams}, and no sequences.
   */
  private static byte[] fourStreamFrame(int size, byte[] description, byte[] streams) {
    return literalsFrame(true, size, description, streams);
  }

  /**
   * A frame of one compressed block whose literals section holds {@code size} literals in one
   * Huffman stream or four, taken from {@code streams}, and no sequences.
   */
  private static byte[] literalsFrame(boolean four, int size, byte[] description, byte[] streams) {
    int compressedSize = description.length + streams.length;
    int blockSize = 3 + compressedSize + 1;
    byte[] frame = new byte[4 + 2 + 3 + blockSize];
    int p = 0;
    for (byte b : new byte[] { 0x28, (byte) 0xb5, 0x2f, (byte) 0xfd }) {
      frame[p++] = b;
    }
    // no content size, a window of 1 KiB
    frame[p++] = 0;
    frame[p++] = 0;
    // the last block, compressed
    int blockHeader = 1 | 2 << 1 | blockSize << 3;
    frame[p++] = (byte) blockHeader;
    frame[p++] = (byte) (blockHeader >>> 8);
    frame[p++] = (byte) (blockHeader >>> 16);
    // compressed literals in one stream or four, with a header of three bytes
    int literalsHeader = 2 | (four ? 1 : 0) << 2 | size << 4 | compressedSize << 14;
    frame[p++] = (byte) literalsHeader;
    frame[p++] = (byte) (literalsHeader >>> 8);
    frame[p++] = (byte) (literalsHeader >>> 16);
    System.arraycopy(description, 0, frame, p, description.length);
    p += description.length;
    System.arraycopy(streams, 0, frame, p, streams.length);
    p += streams.length;
    // no sequences
    frame[p++] = 0;
    return frame;
  }

  /**
   * Compressed literals in four streams that declare 0 to 5 literals, fewer than four streams may
   * hold, with valid streams and with the jump table alone, and, for comparison, the frames with
   * valid streams declaring 6 literals, which decode.
   */
  @Test
  public void testFourStreamsOfTooFewLiterals() throws IOException {
    SplittableRandom random = new SplittableRandom(0x466f7572L);
    int cases = 0;
    while (cases < 20) {
      TestHuffmanDecoderMargins.Code code =
        TestHuffmanDecoderMargins.randomCode(random, random.nextInt(1, 12));
      int symbols = code.weights.length;
      byte[] literals = new byte[Constants.MIN_LITERALS_FOR_4_STREAMS];
      for (int i = 0; i < literals.length; i++) {
        do {
          literals[i] = (byte) random.nextInt(symbols);
        } while (code.weights[literals[i] & 0xFF] == 0);
      }
      byte[] streams = TestHuffmanDecoderMargins.fourStreams(code, literals);
      if (streams == null || streams.length < 10) {
        continue;
      }
      byte[] description = code.description();
      byte[] valid = fourStreamFrame(literals.length, description, streams);
      byte[] output = new byte[64];
      assertEquals(literals.length,
        Zstd.decompressByteArray(output, 0, output.length, valid, 0, valid.length), "zstd-jni");
      assertArrayEquals(literals, Arrays.copyOf(output, literals.length), "zstd-jni");
      assertArrayEquals(literals, decompress(valid), "decoder");
      for (int size = 0; size < Constants.MIN_LITERALS_FOR_4_STREAMS; size++) {
        assertRejected(fourStreamFrame(size, description, streams),
          "Not enough literals for four streams");
        // with only the jump table, the literals header is rejected before the streams are read
        assertRejected(fourStreamFrame(size, description, Arrays.copyOf(streams, 6)),
          "Not enough literals for four streams");
      }
      cases++;
    }
  }

  /**
   * Compressed literals in one stream of 1 to 5 literals, fewer than four streams may hold, which
   * decode by every way into the decoder as they do in zstd-jni.
   */
  @Test
  public void testSingleStreamOfFewLiterals() throws IOException {
    SplittableRandom random = new SplittableRandom(0x4f6e65L);
    for (int c = 0; c < 20; c++) {
      TestHuffmanDecoderMargins.Code code =
        TestHuffmanDecoderMargins.randomCode(random, random.nextInt(1, 12));
      for (int size = 1; size < Constants.MIN_LITERALS_FOR_4_STREAMS; size++) {
        byte[] literals = new byte[size];
        for (int i = 0; i < size; i++) {
          do {
            literals[i] = (byte) random.nextInt(code.weights.length);
          } while (code.weights[literals[i] & 0xFF] == 0);
        }
        byte[] stream = TestHuffmanDecoderMargins.stream(code, code.codes(), literals, 0, size);
        byte[] frame = literalsFrame(false, size, code.description(), stream);
        byte[] output = new byte[64];
        assertEquals(size,
          Zstd.decompressByteArray(output, 0, output.length, frame, 0, frame.length), "zstd-jni");
        assertArrayEquals(literals, Arrays.copyOf(output, size), "zstd-jni");
        assertArrayEquals(literals, decompress(frame), "decoder");
      }
    }
  }

  /** Decodes a frame by every way into the decoder, which must all give the same bytes. */
  private static byte[] decompress(byte[] frame) throws IOException {
    byte[] output = new byte[CAPACITY];
    int n = new ZstdDecompressor().decompress(frame, 0, frame.length, output, 0, CAPACITY);
    byte[] bytes = Arrays.copyOf(output, n);
    ByteBuffer heap = ByteBuffer.allocate(CAPACITY);
    new ZstdDecompressor().decompress(ByteBuffer.wrap(frame), heap);
    heap.flip();
    assertEquals(ByteBuffer.wrap(bytes), heap, "heap buffers");
    ByteBuffer input = ByteBuffer.allocateDirect(frame.length);
    input.put(frame);
    input.flip();
    ByteBuffer direct = ByteBuffer.allocateDirect(CAPACITY);
    new ZstdDecompressor().decompress(input, direct);
    direct.flip();
    assertEquals(ByteBuffer.wrap(bytes), direct, "direct buffers");
    try (InputStream in = new ZstdInputStream(new ByteArrayInputStream(frame))) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      for (int r = in.read(buffer); r >= 0; r = in.read(buffer)) {
        out.write(buffer, 0, r);
      }
      assertArrayEquals(bytes, out.toByteArray(), "input stream");
    }
    return bytes;
  }

  /**
   * A block whose compressed literals section declares 3 literals in four streams, fewer than four
   * streams may hold.
   */
  @Test
  public void testFourStreamsOfThreeLiterals() throws IOException {
    assertRejected(
      hex("28b52ffd805003000000dd010036c00dd1371171422311415151315513255554a172451"
        + "4352535417511142526561116317155654849353651780200020002000808100109020100"),
      "Not enough literals for four streams");
  }

  /**
   * A block whose sequence count was edited to zero, so that the rest of its sequences section is
   * left over after the count.
   */
  @Test
  public void testDataAfterSequenceCountOfZero() throws IOException {
    assertRejected(hex("28b52ffd0030f50200a2c51421a029c3014361f0f401e0e49fb52e567cf9f855b3e638"
      + "184ee70aec5d43873249198b6e0154b13807730c14b63d75c2b6ccaa63c61a4abdaf4169a207a722e05341fc11"
      + "54648289eede2ec4b0b95572e9ff0800001a470cd24314"), "Data after a sequence count of zero");
  }

  /**
   * A block whose sequence compression modes have a reserved bit set, which must be zero.
   */
  @Test
  public void testReservedCompressionModeBits() throws IOException {
    assertRejected(hex("28b52ffd64af546d000028c30bddd1a20102a715f6a205cca84832"),
      "Reserved bits of the sequence compression modes are set");
  }

  /**
   * A block whose first sequence has literal length zero and offset code 1 with an extra bit of 1,
   * which selects repeat offset 1 minus one, with repeat offset 1 equal to 1: the offset works out
   * to zero, which is not valid.
   */
  @Test
  public void testRepeatOffsetOfZero() throws IOException {
    assertRejected(hex("28b52ffd602f03000200a755420a817811226601e7c1194727cd1f0e36040f993f90ddb6"
      + "133d81ead79ef65c1fcb0dfab28ef03327cbd43de2db1817e1b78a8b7b54c1b91f87736ed8eca50100d8cf15"
      + "57cedb30409a7f20f963faad77567b7b2d1fb090332a501f14808c54000104bff5f6febe375fd78fdfefdfbd"
      + "b75fbeff1f"), "Repeat offset is zero");
  }

  /**
   * A block whose FSE table description was edited, so that its sequences end before the end of the
   * sequence bit stream: the bits left over are not valid.
   */
  @Test
  public void testSequenceBitStreamNotConsumedExactly() throws IOException {
    assertRejected(hex("28b52ffd605d05050b00b41153a10dbe1f482345890d9b99d87871b16b6ded22087ee4"
      + "b651e815cc6d3480bb6099d7a73bcfcb14fa77f5ed74bda0a3f296f2ccaa9fe479ae34f865ac3bf7f9ccd13f"
      + "c9399b3abcfd5c787cebdb1207f70f2fe13e8179a902b76eeb7b02e4005c544c6a1d2a235f4f1e7f65ae2d23"
      + "920cce63b54bf636ccc1d93c0c7f6ccad408d1f8e2e15807be20bcec4d064b4eeca4d0b021d8713c6cac575c"
      + "df489125eed08ca84462ea9f658944dde05d8d38a87adea5d84f437652adb4d663d29e8a7b2222f38546384c"
      + "c1b0b628469ae33f7089a0c07007c9e69199038bb04028ffc52d330f62b7a524d3bbc0b5830ac1f1d0ee4d78"
      + "1715d4543a686f475c366ec0392ab3fed397681890985ddff16ba7ada7e508f0469740e24b1498371c008508"
      + "9ea33c1df002dc00127020856d20d00334035e4071c0630da402c413980c80028a03008a21402502a8031e4b"
      + "3009f80e740c7c22003de031f0840204644d01"), "Sequence bit stream is not fully consumed");
  }

  /**
   * A block whose sequence count was edited to one more than its sequence bit stream holds: the
   * last declared sequence has no bits left.
   */
  @Test
  public void testMoreSequencesThanTheStreamHolds() throws IOException {
    assertRejected(hex("28b52ffd60b804bd0a0074130fd336e1a3c0072a4d11c101daa35536439c0e13b007bb"
      + "fdf7406b86ca8a6643b8346c72bd93856dd2b0172277006bc4a4cbc9e6c2f8a22d85fe8fca547ed372faf145"
      + "e60700becae4246180b172f689c8a4c6f5bac88a40ec472eddd6690c48ecf9bcd4b1f598621af388b63a6504"
      + "516669dd2088e881ef74944a0283b4abbb5d2ef534bbc82364d8991e967926785c13fdaf95000b834d9cbefc"
      + "e48d5d21d8fbc227cc256cb516163bfc70404ae799c0d339c5d105a2763b8c437541f09732833ca9965e5622"
      + "c8ada2ba30409cb75f2f332dc2b0f66cece3ba6da635ee80b9bf91f84557c574ed1a3ff55d42501ee278c7e9"
      + "74e46f8b730d8a40ec472eddc88a40ec472eddce9cbefce48d5dbbc88a40ec472e4d9cbefce48d5dbac88a40"
      + "ec472eb2d4b1f598621a100fd336e1a3c0bcd4b1f598621a0b0014a426c16416801a909915a04c8064568032"
      + "0092710365f0b29f8c14"), "Not all sequences were consumed");
  }
}
