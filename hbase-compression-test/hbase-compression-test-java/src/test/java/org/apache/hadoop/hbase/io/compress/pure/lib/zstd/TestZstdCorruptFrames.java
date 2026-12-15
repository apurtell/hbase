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
}
