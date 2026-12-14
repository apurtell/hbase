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

import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.compress;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.data;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.decompress;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.intBE;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.intLE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.Compressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The frames the Java Zstandard codec writes, in both formats: every frame with data records its
 * content size in a four byte field, and carries a content checksum only when
 * {@value ZstdCodec#ZSTD_CHECKSUM_KEY} is true, which it is not by default. The codec's decoders,
 * on every path, read frames with and without checksums, and verify a checksum that is present.
 */
@Tag(SmallTests.TAG)
public class TestZstdFrameHeaders {

  private static final int[] SIZES = { 1, 100, 255, 256, 1000, 65791, 65792, 200_000, 600_000 };
  private static final int[] LEVELS = { -5, 1, 3, 9, 19, 22 };

  /** A frame header: its offset in the data, descriptor, and the frame's total size. */
  private static final class Header {
    final int offset;
    final int descriptor;
    final int size;

    Header(int offset, int descriptor, int size) {
      this.offset = offset;
      this.descriptor = descriptor;
      this.size = size;
    }

    int contentSizeField() {
      int flag = descriptor >>> 6;
      return flag == 0 ? ((descriptor & 0x20) != 0 ? 1 : 0) : 1 << flag;
    }

    boolean checksum() {
      return (descriptor & 0x04) != 0;
    }
  }

  /** The headers of the frames of a plain Zstandard stream starting at the offset. */
  private static List<Header> frames(byte[] b, int start, int end) {
    List<Header> headers = new ArrayList<>();
    int pos = start;
    while (pos < end) {
      if (intLE(b, pos) == 0x184D2A50) {
        // The skippable frame ahead of a frame written in chunks
        byte[] prefix = ZstdFrameCompressorStream.chunkedFramePrefix();
        assertArrayEquals(prefix, Arrays.copyOfRange(b, pos, pos + prefix.length), "at " + pos);
        pos += prefix.length;
        continue;
      }
      int frameStart = pos;
      assertEquals(ZstdFormatTestUtil.MAGIC, intLE(b, pos), "magic at " + pos);
      pos += 4;
      int fhd = b[pos++] & 0xFF;
      boolean single = (fhd & 0x20) != 0;
      pos += single ? 0 : 1;
      int flag = fhd >>> 6;
      pos += flag == 0 ? (single ? 1 : 0) : 1 << flag;
      boolean last;
      do {
        int h = (b[pos] & 0xFF) | (b[pos + 1] & 0xFF) << 8 | (b[pos + 2] & 0xFF) << 16;
        pos += 3;
        last = (h & 1) != 0;
        pos += ((h >>> 1) & 3) == 1 ? 1 : h >>> 3;
      } while (!last);
      if ((fhd & 0x04) != 0) {
        pos += 4;
      }
      headers.add(new Header(frameStart, fhd, pos - frameStart));
    }
    assertEquals(end, pos, "frames end at the end of the data");
    return headers;
  }

  /** The headers of the frames in the chunks of block format data. */
  private static List<Header> blockFrames(byte[] b) {
    List<Header> headers = new ArrayList<>();
    int pos = 0;
    while (pos < b.length) {
      int remaining = intBE(b, pos);
      pos += 4;
      if (remaining == 0) {
        break;
      }
      while (remaining > 0) {
        int chunk = intBE(b, pos);
        pos += 4;
        List<Header> h = frames(b, pos, pos + chunk);
        assertEquals(1, h.size(), "one frame per chunk");
        headers.addAll(h);
        remaining -= (int) frameContentSize(b, h.get(0));
        pos += chunk;
      }
    }
    return headers;
  }

  private static long frameContentSize(byte[] b, Header h) {
    int pos = h.offset + 5 + ((h.descriptor & 0x20) != 0 ? 0 : 1);
    int n = h.contentSizeField();
    long v = 0;
    for (int i = n - 1; i >= 0; i--) {
      v = (v << 8) | (b[pos + i] & 0xFF);
    }
    return n == 2 ? v + 256 : v;
  }

  private static ZstdCodec codec(String format, int level, Boolean checksum) {
    ZstdCodec c = ZstdFormatTestUtil.codec(format, 0, level);
    if (checksum != null) {
      Configuration conf = new Configuration(c.getConf());
      conf.setBoolean(ZstdCodec.ZSTD_CHECKSUM_KEY, checksum);
      c.setConf(conf);
    }
    return c;
  }

  private static List<Header> headers(ZstdCodec codec, byte[] compressed) {
    return codec.isWritingFrames()
      ? frames(compressed, 0, compressed.length)
      : blockFrames(compressed);
  }

  @Test
  public void testDefaults() {
    assertEquals("hbase.io.compress.zstd.checksum", ZstdCodec.ZSTD_CHECKSUM_KEY);
    assertFalse(ZstdCodec.ZSTD_CHECKSUM_DEFAULT);
  }

  @Test
  public void testContentSizeAndChecksum() throws Exception {
    for (String format : new String[] { ZstdFormat.BLOCK, ZstdFormat.FRAME }) {
      for (int level : LEVELS) {
        for (Boolean checksum : new Boolean[] { null, false, true }) {
          ZstdCodec codec = codec(format, level, checksum);
          boolean expectChecksum = checksum != null && checksum;
          for (int n : SIZES) {
            if (level >= 19 && n > 200_000) {
              continue;
            }
            String what = format + " level " + level + " checksum " + checksum + " size " + n;
            byte[] in = data(n, n + level);
            byte[] c = compress(codec, in);
            List<Header> headers = headers(codec, c);
            // A stream larger than the buffer is one frame written in chunks, without content size
            boolean chunked = codec.isWritingFrames() && n > ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT;
            if (codec.isWritingFrames()) {
              assertEquals(chunked ? 0x184D2A50 : ZstdFormatTestUtil.MAGIC, intLE(c, 0), what);
            }
            long total = 0;
            for (Header h : headers) {
              assertEquals(chunked ? 0 : 4, h.contentSizeField(), what + ": content size field");
              assertEquals(expectChecksum, h.checksum(), what + ": checksum");
              total += chunked ? n : frameContentSize(c, h);
            }
            assertEquals(n, total, what + ": content sizes");
            // Read by the codec, and by the reference decoder
            assertArrayEquals(in, decompress(codec, c), what);
            if (codec.isWritingFrames()) {
              try (ZstdInputStream zin = new ZstdInputStream(new ByteArrayInputStream(c))) {
                assertArrayEquals(in, ZstdFormatTestUtil.readAll(zin), what + ": zstd-jni");
              }
            } else {
              for (Header h : headers) {
                byte[] frame = Arrays.copyOfRange(c, h.offset, h.offset + h.size);
                long size = Zstd.getFrameContentSize(frame);
                assertEquals(frameContentSize(c, h), size, what);
                assertTrue(size > 0, what);
                assertEquals(size, Zstd.decompress(frame, (int) size).length, what + ": zstd-jni");
              }
            }
          }
        }
      }
    }
  }

  @Test
  public void testChecksumSettingFollowsReinit() throws Exception {
    // A pooled compressor takes the setting when it is reinitialized
    ZstdCodec codec = codec(ZstdFormat.FRAME, 3, false);
    Compressor compressor = codec.createCompressor();
    byte[] in = data(5000, 1);
    for (int level : new int[] { 3, 9 }) {
      for (boolean checksum : new boolean[] { true, false, true }) {
        Configuration conf = new Configuration(false);
        conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, level);
        conf.setBoolean(ZstdCodec.ZSTD_CHECKSUM_KEY, checksum);
        compressor.reinit(conf);
        byte[] c = compressWith(codec, compressor, in);
        assertEquals(checksum, frames(c, 0, c.length).get(0).checksum(),
          "level " + level + " checksum " + checksum);
        assertArrayEquals(in, decompress(codec, c));
      }
    }
  }

  private static byte[] compressWith(ZstdCodec codec, Compressor compressor, byte[] in)
    throws IOException {
    compressor.reset();
    java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
    try (org.apache.hadoop.io.compress.CompressionOutputStream out =
      codec.createOutputStream(baos, compressor)) {
      out.write(in);
    }
    return baos.toByteArray();
  }

  private static byte[] byteBuff(byte[] compressed, int outputSize) throws IOException {
    try (ByteBuffDecompressor d = ZstdFormatTestUtil.frameCodec().createByteBuffDecompressor()) {
      ByteBuffer out = ByteBuffer.allocate(outputSize);
      d.decompress(new SingleByteBuff(out), new SingleByteBuff(ByteBuffer.wrap(compressed)),
        compressed.length);
      return out.array();
    }
  }

  @Test
  public void testChecksumVerifiedInBothFormats() throws Exception {
    byte[] in = data(100_000, 2);
    for (String format : new String[] { ZstdFormat.BLOCK, ZstdFormat.FRAME }) {
      for (boolean checksum : new boolean[] { false, true }) {
        ZstdCodec codec = codec(format, 3, checksum);
        byte[] c = compress(codec, in);
        String what = format + " checksum " + checksum;
        // Read on every path
        assertArrayEquals(in, decompress(codec, c), what + ": stream");
        assertArrayEquals(in, byteBuff(c, in.length), what + ": ByteBuff");
        if (!checksum) {
          continue;
        }
        // A checksum that does not match the data fails on every path
        Header first = headers(codec, c).get(0);
        byte[] bad = c.clone();
        bad[first.offset + first.size - 1] ^= 1;
        IOException e = assertThrows(IOException.class, () -> decompress(codec, bad), what);
        assertTrue(String.valueOf(e.getCause()).contains("checksum"), what + ": " + e.getCause());
        e = assertThrows(IOException.class, () -> byteBuff(bad, in.length), what);
        assertTrue(String.valueOf(e.getCause()).contains("checksum"), what + ": " + e.getCause());
      }
    }
  }

  @Test
  public void testEmptyFrame() throws Exception {
    // An empty stream in the frame format is the reference compressor's empty frame, whose content
    // size takes one byte
    for (Boolean checksum : new Boolean[] { null, false }) {
      byte[] c = compress(codec(ZstdFormat.FRAME, 3, checksum), new byte[0]);
      assertArrayEquals(Zstd.compress(new byte[0], 3), c);
    }
  }
}
