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

import com.github.luben.zstd.ZstdDictTrainer;
import com.github.luben.zstd.ZstdOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;

/** Helpers for the tests of the two Zstandard formats of {@link ZstdCodec}. */
final class ZstdFormatTestUtil {

  static final int MAGIC = 0xFD2FB528;

  private ZstdFormatTestUtil() {
  }

  /** A codec writing the given format, with the given buffer size, or the default if 0. */
  static ZstdCodec codec(String format, int bufferSize, int level) {
    Configuration conf = new Configuration(false);
    conf.set(ZstdFormat.ZSTD_FORMAT_KEY, format);
    if (bufferSize > 0) {
      conf.setInt(ZstdCodec.ZSTD_BUFFER_SIZE_KEY, bufferSize);
    }
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, level);
    ZstdCodec codec = new ZstdCodec();
    codec.setConf(conf);
    return codec;
  }

  static ZstdCodec frameCodec() {
    return codec(ZstdFormat.FRAME, 0, 3);
  }

  static ZstdCodec blockCodec() {
    return codec(ZstdFormat.BLOCK, 0, 3);
  }

  /** Data that compresses moderately: text-like words with some random bytes. */
  static byte[] data(int n, long seed) {
    Random r = new Random(seed);
    String[] words = { "hbase", "region", "server", "block", "cell", "family", "qualifier",
      "timestamp", "value", "zstandard", "frame", "stream", "the", "of", "and" };
    byte[] b = new byte[n];
    int i = 0;
    while (i < n) {
      if (r.nextInt(8) == 0) {
        int k = Math.min(n - i, 1 + r.nextInt(24));
        for (int j = 0; j < k; j++) {
          b[i++] = (byte) r.nextInt();
        }
      } else {
        String w = words[r.nextInt(words.length)];
        for (int j = 0; j < w.length() && i < n; j++) {
          b[i++] = (byte) w.charAt(j);
        }
        if (i < n) {
          b[i++] = ' ';
        }
      }
    }
    return b;
  }

  /** Compresses the pieces with one stream of the codec, one write per piece. */
  static byte[] compress(CompressionCodec codec, byte[]... pieces) throws IOException {
    Compressor c = codec.createCompressor();
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (CompressionOutputStream out = codec.createOutputStream(baos, c)) {
      for (byte[] p : pieces) {
        out.write(p, 0, p.length);
      }
    }
    return baos.toByteArray();
  }

  /** Decompresses all of the data with one stream of the codec. */
  static byte[] decompress(CompressionCodec codec, byte[] compressed) throws IOException {
    return decompress(codec, codec.createDecompressor(), compressed);
  }

  static byte[] decompress(CompressionCodec codec, Decompressor d, byte[] compressed)
    throws IOException {
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(compressed), d)) {
      return readAll(in);
    }
  }

  static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    int n;
    while ((n = in.read(buf, 0, buf.length)) >= 0) {
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  /** Compresses with zstd-jni's streaming compressor, as Hadoop's native codec streams. */
  static byte[] zstdJniStream(byte[] data, int level, boolean checksum) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZstdOutputStream out = new ZstdOutputStream(baos, level)) {
      out.setChecksum(checksum);
      out.write(data);
    }
    return baos.toByteArray();
  }

  /** A Zstandard dictionary with a dictionary id, trained on generated data. */
  static byte[] trainedDictionary() {
    ZstdDictTrainer trainer = new ZstdDictTrainer(1 << 20, 4096);
    byte[] samples = data(400_000, 5);
    for (int off = 0; off + 1000 <= samples.length; off += 1000) {
      trainer.addSample(Arrays.copyOfRange(samples, off, off + 1000));
    }
    return trainer.trainSamples();
  }

  /** A skippable frame with the given magic number index, 0 to 15, and content. */
  static byte[] skippable(int index, byte[] content) {
    byte[] b = new byte[8 + content.length];
    putIntLE(b, 0, 0x184D2A50 + index);
    putIntLE(b, 4, content.length);
    System.arraycopy(content, 0, b, 8, content.length);
    return b;
  }

  static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  static int intLE(byte[] b, int pos) {
    return (b[pos] & 0xFF) | (b[pos + 1] & 0xFF) << 8 | (b[pos + 2] & 0xFF) << 16
      | (b[pos + 3] & 0xFF) << 24;
  }

  static int intBE(byte[] b, int pos) {
    return (b[pos] & 0xFF) << 24 | (b[pos + 1] & 0xFF) << 16 | (b[pos + 2] & 0xFF) << 8
      | (b[pos + 3] & 0xFF);
  }

  static void putIntLE(byte[] b, int pos, int v) {
    b[pos] = (byte) v;
    b[pos + 1] = (byte) (v >>> 8);
    b[pos + 2] = (byte) (v >>> 16);
    b[pos + 3] = (byte) (v >>> 24);
  }

  /**
   * The content sizes of the Zstandard frames of a plain Zstandard stream, -1 for a frame that does
   * not record one. Fails if the data is not a sequence of whole frames.
   */
  static List<Long> frameContentSizes(byte[] b) {
    List<Long> sizes = new ArrayList<>();
    int pos = 0;
    while (pos < b.length) {
      int magic = intLE(b, pos);
      pos += 4;
      if ((magic & 0xFFFFFFF0) == 0x184D2A50) {
        pos += 4 + intLE(b, pos);
        continue;
      }
      if (magic != MAGIC) {
        throw new IllegalArgumentException("Not a frame at " + (pos - 4));
      }
      int fhd = b[pos++] & 0xFF;
      boolean single = (fhd & 0x20) != 0;
      int fcsFlag = fhd >>> 6;
      int dictFlag = fhd & 3;
      pos += single ? 0 : 1;
      pos += dictFlag == 0 ? 0 : 1 << (dictFlag - 1);
      int fcsBytes = fcsFlag == 0 ? (single ? 1 : 0) : 1 << fcsFlag;
      long fcs = -1;
      if (fcsBytes > 0) {
        fcs = 0;
        for (int i = fcsBytes - 1; i >= 0; i--) {
          fcs = (fcs << 8) | (b[pos + i] & 0xFF);
        }
        if (fcsBytes == 2) {
          fcs += 256;
        }
        pos += fcsBytes;
      }
      boolean last;
      do {
        int h = (b[pos] & 0xFF) | (b[pos + 1] & 0xFF) << 8 | (b[pos + 2] & 0xFF) << 16;
        pos += 3;
        last = (h & 1) != 0;
        int type = (h >>> 1) & 3;
        pos += type == 1 ? 1 : h >>> 3;
      } while (!last);
      if ((fhd & 4) != 0) {
        pos += 4;
      }
      if (pos > b.length) {
        throw new IllegalArgumentException("Truncated frame");
      }
      sizes.add(fcs);
    }
    return sizes;
  }
}
