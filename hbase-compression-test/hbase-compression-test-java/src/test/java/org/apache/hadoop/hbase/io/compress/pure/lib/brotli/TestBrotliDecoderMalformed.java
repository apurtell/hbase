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
package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliTestData.Vector;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Truncates and corrupts Brotli streams at every offset and checks that the Java decoder either
 * fails with an IOException or, for a corrupted stream that is still valid, decodes it, the same
 * way as a fresh decoder does; and that it never writes outside its output range.
 * <p>
 * The streams are test vectors of the Brotli project that cover compressed, uncompressed and
 * metadata meta-blocks, the static dictionary, and long backward references. Where Brotli4j's
 * native library loads, streams it wrote at a low and a high quality are added.
 */
@Tag(SmallTests.TAG)
public class TestBrotliDecoderMalformed {

  private static final byte SENTINEL = (byte) 0x5A;
  private static final int MARGIN = 16;
  /** The output bound: room for every corrupted stream that still decodes to a small output. */
  private static final int MAX_OUT = 1 << 19;

  private static List<byte[]> streams() throws IOException {
    List<byte[]> streams = new ArrayList<>();
    for (String name : new String[] { "monkey.compressed", "ukkonooa.compressed",
      "zerosukkanooa.compressed", "quickfox_repeated.compressed", "backward65536.compressed",
      "x.compressed.03", "cp852-utf8.compressed", "10x10y.compressed", "xyzzy.compressed",
      "empty.compressed.16", "64x.compressed" }) {
      streams.add(BrotliTestData.upstream(name).compressed);
    }
    if (BrotliTestData.brotli4jUnavailable() == null) {
      byte[] kv = BrotliTestData.generate(BrotliTestData.Kind.KV, 3000, 11);
      streams.add(BrotliTestData.brotli4jCompress(kv, 1, 16));
      streams.add(BrotliTestData.brotli4jCompress(kv, 11, 22));
    }
    return streams;
  }

  @Test
  public void testTruncatedAtEveryOffset() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    int cases = 0;
    for (byte[] s : streams()) {
      for (int len = 0; len < s.length; len++) {
        byte[] out = new byte[MAX_OUT + 2 * MARGIN];
        Arrays.fill(out, SENTINEL);
        try {
          decoder.decompress(s, 0, len, out, MARGIN, MAX_OUT);
          fail("A truncated stream decoded: " + len + " of " + s.length + " bytes");
        } catch (IOException expected) {
          // A stream cut short is never complete
        }
        assertSentinels(out);
        cases++;
      }
    }
    assertTrue(cases > 1000, "cases: " + cases);
  }

  @Test
  public void testCorruptedAtEveryOffset() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    int failed = 0;
    int decoded = 0;
    for (byte[] s : streams()) {
      for (int pos = 0; pos < s.length; pos++) {
        for (int mask : new int[] { 0x01, 0x10, 0x80, 0xFF }) {
          byte[] c = s.clone();
          c[pos] ^= (byte) mask;
          byte[] out = new byte[MAX_OUT + 2 * MARGIN];
          Arrays.fill(out, SENTINEL);
          byte[] expected = BrotliTestData.decodeFresh(c, MAX_OUT);
          try {
            int n = decoder.decompress(c, 0, c.length, out, MARGIN, MAX_OUT);
            assertTrue(expected != null, "Decoded only with a reused decoder");
            assertArrayEquals(expected, Arrays.copyOfRange(out, MARGIN, MARGIN + n));
            decoded++;
          } catch (IOException e) {
            assertTrue(expected == null, "Failed only with a reused decoder: " + e);
            failed++;
          }
          assertSentinels(out);
        }
      }
    }
    assertTrue(failed > 1000, "failed: " + failed);
    assertTrue(decoded + failed > 4000, "cases: " + (decoded + failed));
  }

  @Test
  public void testTrailingBytes() throws IOException {
    BrotliDecoder decoder = new BrotliDecoder();
    for (Vector v : BrotliTestData.upstreamVectors()) {
      for (int extra : new int[] { 1, 3, 4, 5, 4096, 5000 }) {
        byte[] c = Arrays.copyOf(v.compressed, v.compressed.length + extra);
        byte[] out = new byte[v.plainLength + 1];
        try {
          decoder.decompress(c, 0, c.length, out, 0, out.length);
          fail(v.name + " decoded with " + extra + " bytes after the stream");
        } catch (IOException expected) {
          assertTrue(expected.getMessage().contains("unused bytes"), expected.getMessage());
        }
      }
    }
  }

  @Test
  public void testLargeWindowStreamsRefused() throws IOException {
    // A stream header that declares the large window extension: WBITS bits 0x11 then 6 bits of size
    byte[] c = { 0x11, (byte) 0x83, 0x01, 0x03 };
    try {
      new BrotliDecoder().decompress(c, 0, c.length, new byte[16], 0, 16);
      fail("A large window stream was decoded");
    } catch (IOException expected) {
      // refused
    }
  }

  @Test
  public void testDeclaredLengthBeyondTheBound() throws IOException {
    // 256 KiB of zeros from 13 bytes: refused when the output bound is smaller, before the
    // window is allocated
    Vector v = BrotliTestData.upstream("zeros.compressed");
    byte[] out = new byte[v.plainLength - 1];
    try {
      new BrotliDecoder().decompress(v.compressed, 0, v.compressed.length, out, 0, out.length);
      fail("Decoded past the output bound");
    } catch (IOException expected) {
      assertTrue(expected.getMessage().contains("output"), expected.getMessage());
    }
  }

  @Test
  public void testMetadataBlockAtByteBoundary() throws IOException {
    // A valid stream: a compressed meta-block of the bytes below that ends 2 bits into a byte,
    // then a metadata block of one byte, 0xa5, whose 14 bits of header end at a byte boundary,
    // then the last, empty, meta-block. Checked with the Brotli reference decoder.
    String hex =
      "f0110080911aa9696e3720378f2f4a33d35c1e75501e98e7c4502b72137cb0046232b63ba0880cbe4c6b"
        + "71671694071b126dbdc2c4fcdaeec9f5d3a768f859bbdcbe080d41939802b9ceeac92aaca80a25dbfb86"
        + "2617d6f74e6f9ebf2433c8bbf5fe43192886cc122af4b694eca2caea706347fff0d4e2c6fed9edcbb76c"
        + "8545bf3dfe180bc352d822a5c19e9a53ecad8934750e8c4c2f6d1e9cdfbdfe2876540efb13c001701c95"
        + "2356191d69b925beda6873d7e0e8ccf2d6e1c5fddbafeac4d578bc400288c0d3b812b5c9999e57eaaf8b"
        + "b5747363b32bdb47970fef7f9a9bd4d3f98648109240e749356657467e59a03ededac38fcfadee1c5f3d"
        + "7efceb5edaccd707a6c028a2ef5030e90d78935e523298485a00a503";
    byte[] c = unhex(hex);
    byte[] plain = new byte[288];
    for (int i = 0; i < 275; i++) {
      plain[i] = (byte) ((i * 7 + 275) % 251);
    }
    byte[] tail = "metadata test".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    System.arraycopy(tail, 0, plain, 275, tail.length);
    byte[] out = new byte[plain.length];
    assertEquals(plain.length, new BrotliDecoder().decompress(c, 0, c.length, out, 0, out.length));
    assertArrayEquals(plain, out);
  }

  @Test
  public void testMetadataHeaderPaddingNotZero() {
    // A metadata block of one byte whose padding bit after the header is set: rejected
    assertRejected(unhex("2c805c0000085803"));
  }

  @Test
  public void testZeroDistanceRejected() {
    // A stream with a distance of zero computed from a short distance code: rejected
    assertRejected(unhex("13100a00a0850002060ec0c15810894962803b6d4c83181d3f42ee0c3e38e75161e0"
      + "98af01a3c900e3ebeb8d980747df0306817ec1604910d5c8bcded11b30"));
  }

  private static void assertRejected(byte[] c) {
    byte[] out = new byte[1 << 16];
    try {
      int n = new BrotliDecoder().decompress(c, 0, c.length, out, 0, out.length);
      fail("Decoded " + n + " bytes");
    } catch (IOException expected) {
      // rejected
    }
  }

  private static byte[] unhex(String hex) {
    byte[] b = new byte[hex.length() / 2];
    for (int i = 0; i < b.length; i++) {
      b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
    }
    return b;
  }

  private static void assertSentinels(byte[] out) {
    for (int i = 0; i < MARGIN; i++) {
      assertEquals(SENTINEL, out[i], "wrote before the output range at " + i);
      assertEquals(SENTINEL, out[out.length - 1 - i], "wrote after the output range");
    }
  }
}
