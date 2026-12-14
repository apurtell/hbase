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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdDecompressCtx;
import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdDictDecompress;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.CodecPool;
import org.apache.hadoop.hbase.io.compress.DictionaryCache;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The zstd-jni codec's decompressor and compressor free every native resource they hold when they
 * are ended, may be ended more than once, and are not used again once ended.
 */
@Tag(SmallTests.TAG)
public class TestZstdEnd {

  private static final String DICTIONARY_PATH = DictionaryCache.RESOURCE_SCHEME + "zstd.test.dict";

  private static byte[] data(int n, long seed) {
    Random r = new Random(seed);
    byte[] b = new byte[n];
    for (int i = 0; i < n; i++) {
      b[i] = (byte) (r.nextInt(8) == 0 ? r.nextInt() : 'a' + r.nextInt(6));
    }
    return b;
  }

  private static ZstdCodec codec(boolean dictionary) {
    Configuration conf = new Configuration();
    if (dictionary) {
      conf.set(ZstdCodec.ZSTD_DICTIONARY_KEY, DICTIONARY_PATH);
    }
    ZstdCodec codec = new ZstdCodec();
    codec.setConf(conf);
    return codec;
  }

  private static byte[] blockFormat(ZstdCodec codec, byte[] data) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    Compressor c = codec.createCompressor();
    try (CompressionOutputStream out = codec.createOutputStream(baos, c)) {
      out.write(data);
    }
    return baos.toByteArray();
  }

  private static byte[] read(ZstdCodec codec, ZstdDecompressor d, byte[] compressed)
    throws IOException {
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(compressed), d)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      int n;
      while ((n = in.read(buf, 0, buf.length)) >= 0) {
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    }
  }

  private static void assertClosed(ZstdDecompressCtx ctx) {
    assertThrows(IllegalStateException.class, ctx::reset);
  }

  private static void assertClosed(ZstdDictDecompress dict) {
    // Loading a closed dictionary is refused. The probe context is not closed: zstd-jni keeps its
    // lock taken after the refused load, and closing it would fail.
    ZstdDecompressCtx probe = new ZstdDecompressCtx();
    assertThrows(IllegalStateException.class, () -> probe.loadDict(dict));
  }

  private static void assertClosed(ZstdCompressCtx ctx) {
    assertThrows(IllegalStateException.class, ctx::reset);
  }

  private static void assertClosed(ZstdDictCompress dict) {
    // As for the decompression dictionary, the probe context is not closed
    ZstdCompressCtx probe = new ZstdCompressCtx();
    assertThrows(IllegalStateException.class, () -> probe.loadDict(dict));
  }

  @Test
  public void testCompressorEnd() throws IOException {
    byte[] v = data(300_000, 4);
    for (boolean dictionary : new boolean[] { false, true }) {
      ZstdCodec codec = codec(dictionary);
      ZstdCompressor c = (ZstdCompressor) codec.createCompressor();
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      try (CompressionOutputStream out = codec.createOutputStream(baos, c)) {
        out.write(v);
      }
      assertArrayEquals(v,
        read(codec, (ZstdDecompressor) codec.createDecompressor(), baos.toByteArray()));
      ZstdCompressCtx ctx = c.ctx;
      ZstdDictCompress dict = c.dict;
      assertEquals(dictionary, dict != null);
      c.end();
      assertClosed(ctx);
      if (dictionary) {
        assertClosed(dict);
      }
      // Ending twice, and the reset and reinit that follow an end, do nothing
      c.end();
      c.reset();
      c.reinit(codec.getConf());
      assertNull(c.dict);
      // An ended compressor does not compress
      assertThrows(IOException.class, () -> {
        try (
          CompressionOutputStream out = codec.createOutputStream(new ByteArrayOutputStream(), c)) {
          out.write(v);
        }
      });
    }
  }

  @Test
  public void testReinitClosesReplacedCompressionDictionary() throws IOException {
    // A dictionary the compressor replaces on reinit is closed once the context no longer uses it
    ZstdCodec withDictionary = codec(true);
    ZstdCodec plain = codec(false);
    ZstdCompressor c = (ZstdCompressor) withDictionary.createCompressor();
    ZstdDictCompress dict = c.dict;
    assertNotNull(dict);
    c.reinit(plain.getConf());
    assertNull(c.dict);
    assertClosed(dict);
    c.end();
  }

  @Test
  public void testDecompressorEnd() throws IOException {
    byte[] v = data(300_000, 1);
    byte[] frames = Zstd.compress(v, 3);
    for (boolean dictionary : new boolean[] { false, true }) {
      ZstdCodec codec = codec(dictionary);
      byte[] blocks = blockFormat(codec, v);
      ZstdDecompressor d = (ZstdDecompressor) codec.createDecompressor();
      // Both contexts in use
      assertArrayEquals(v, read(codec, d, blocks));
      assertArrayEquals(v, read(codec, d, frames));
      ZstdDecompressCtx ctx = d.ctx;
      ZstdDecompressCtx frameCtx = d.frameContext();
      ZstdDictDecompress dict = d.dict;
      assertNotNull(frameCtx);
      assertEquals(dictionary, dict != null);
      int live = ZstdDecompressor.LIVE_FRAME_CONTEXTS.get();
      d.end();
      assertClosed(ctx);
      assertClosed(frameCtx);
      if (dictionary) {
        assertClosed(dict);
      }
      assertEquals(live - 1, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get());
      // Ending twice, and the reset and pool return that follow an end, do nothing
      d.end();
      d.reset();
      d.reinit(codec.getConf());
      assertNull(d.frameContext());
      // An ended decompressor reads neither format, and creates no context
      assertThrows(IOException.class, () -> read(codec, d, blocks));
      assertThrows(IOException.class, () -> read(codec, d, frames));
      assertNull(d.frameContext());
      assertEquals(live - 1, ZstdDecompressor.LIVE_FRAME_CONTEXTS.get());
    }
  }

  @Test
  public void testEndedDecompressorInPool() throws IOException {
    // A codec pool that is given an ended decompressor back, and lends it again, lends one that
    // fails to read rather than one that holds native resources again
    ZstdCodec codec = codec(true);
    byte[] v = data(10_000, 2);
    byte[] blocks = blockFormat(codec, v);
    ZstdDecompressor d = (ZstdDecompressor) codec.createDecompressor();
    d.end();
    CodecPool.returnDecompressor(d);
    ZstdDecompressor again = (ZstdDecompressor) CodecPool.getDecompressor(codec);
    if (again == d) {
      // Not returned, so that no other test borrows it
      assertThrows(IOException.class, () -> read(codec, again, blocks));
    } else {
      assertArrayEquals(v, read(codec, again, blocks));
      CodecPool.returnDecompressor(again);
    }
  }

  @Test
  public void testReinitClosesReplacedDictionary() throws IOException {
    // A dictionary the decompressor replaces on reinit is closed once the context no longer uses it
    ZstdCodec withDictionary = codec(true);
    ZstdCodec plain = codec(false);
    byte[] v = data(10_000, 3);
    ZstdDecompressor d = (ZstdDecompressor) withDictionary.createDecompressor();
    ZstdDictDecompress dict = d.dict;
    assertNotNull(dict);
    d.reinit(plain.getConf());
    assertNull(d.dict);
    assertClosed(dict);
    assertArrayEquals(v, read(plain, d, blockFormat(plain, v)));
    d.reinit(withDictionary.getConf());
    assertArrayEquals(v, read(withDictionary, d, blockFormat(withDictionary, v)));
    d.end();
  }
}
