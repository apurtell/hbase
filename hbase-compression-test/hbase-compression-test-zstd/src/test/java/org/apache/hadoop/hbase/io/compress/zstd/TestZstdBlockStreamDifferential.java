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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.DictionaryCache;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.BlockDecompressorStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The codec's input stream reads the block format to the same bytes as Hadoop's block decompressor
 * stream given the codec's decompressor: for data of many sizes, written in one write, in small
 * writes and with a small buffer, so in one or many blocks of one or many chunks, at two levels,
 * with and without a dictionary, and read with reads of several sizes.
 */
@Tag(SmallTests.TAG)
public class TestZstdBlockStreamDifferential {

  private static final String DICTIONARY_PATH = DictionaryCache.RESOURCE_SCHEME + "zstd.test.dict";
  private static final int[] SIZES =
    { 0, 1, 100, 4095, 4096, 4097, 65536, 262143, 262144, 262145, 1000000 };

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

  private static ZstdCodec codec(int level, int bufferSize, boolean dictionary) {
    Configuration conf = new Configuration(false);
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, level);
    conf.setInt(ZstdCodec.ZSTD_BUFFER_SIZE_KEY, bufferSize);
    if (dictionary) {
      conf.set(ZstdCodec.ZSTD_DICTIONARY_KEY, DICTIONARY_PATH);
    }
    ZstdCodec codec = new ZstdCodec();
    codec.setConf(conf);
    return codec;
  }

  /** The data in the block format, written in writes of at most the given size. */
  private static byte[] write(ZstdCodec codec, byte[] in, int writeSize) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (CompressionOutputStream out = codec.createOutputStream(baos, codec.createCompressor())) {
      for (int off = 0; off < in.length; off += writeSize) {
        out.write(in, off, Math.min(writeSize, in.length - off));
      }
    }
    return baos.toByteArray();
  }

  private static byte[] readAll(InputStream in, int readSize) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[readSize];
    int n;
    while ((n = in.read(buf, 0, buf.length)) >= 0) {
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  private static void assertSameReads(ZstdCodec codec, int bufferSize, byte[] in, byte[] c,
    String what) throws IOException {
    for (int readSize : new int[] { 1, 4096, 1 << 20 }) {
      byte[] hadoop;
      try (InputStream s = new BlockDecompressorStream(new ByteArrayInputStream(c),
        codec.createDecompressor(), bufferSize)) {
        hadoop = readAll(s, readSize);
      }
      byte[] ours;
      try (InputStream s =
        codec.createInputStream(new ByteArrayInputStream(c), codec.createDecompressor())) {
        ours = readAll(s, readSize);
      }
      assertArrayEquals(hadoop, ours, what + ", reads of " + readSize);
      assertArrayEquals(in, ours, what + ", reads of " + readSize);
    }
  }

  @Test
  public void testSameBytesAsBlockDecompressorStream() throws IOException {
    for (boolean dictionary : new boolean[] { false, true }) {
      for (int level : new int[] { 1, 19 }) {
        for (int bufferSize : new int[] { 4096, ZstdCodec.ZSTD_BUFFER_SIZE_DEFAULT }) {
          ZstdCodec codec = codec(level, bufferSize, dictionary);
          for (int n : SIZES) {
            if (level == 19 && n > 262145) {
              continue;
            }
            byte[] in = data(n, n);
            for (int writeSize : new int[] { 1000, Math.max(1, n) }) {
              String what = "dictionary " + dictionary + ", level " + level + ", buffer "
                + bufferSize + ", size " + n + ", writes of " + writeSize;
              assertSameReads(codec, bufferSize, in, write(codec, in, writeSize), what);
            }
          }
        }
      }
    }
  }
}
