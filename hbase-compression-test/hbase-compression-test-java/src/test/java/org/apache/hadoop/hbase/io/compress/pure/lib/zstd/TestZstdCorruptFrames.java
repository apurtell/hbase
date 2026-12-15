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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.github.luben.zstd.Zstd;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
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
