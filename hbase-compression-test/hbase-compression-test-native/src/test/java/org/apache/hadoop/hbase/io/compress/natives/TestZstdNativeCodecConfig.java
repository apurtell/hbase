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
package org.apache.hadoop.hbase.io.compress.natives;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.CanReinit;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary;
import org.apache.hadoop.hbase.io.compress.natives.zstd.ZstdNativeCompressor;
import org.apache.hadoop.hbase.io.compress.pure.ZstdCodec;
import org.apache.hadoop.hbase.io.compress.pure.ZstdCodecSupport;
import org.apache.hadoop.hbase.io.compress.pure.ZstdFormat;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Configuration of {@link ZstdNativeCodec}: the kernel per direction, the fallback to the Java
 * kernels and the native required switch, the codec's own pooled types, the formats, and the
 * settings of {@link ZstdCodec} it reads. Runs with or without the native library.
 */
@Tag(SmallTests.TAG)
public class TestZstdNativeCodecConfig {

  private static Configuration conf(boolean compress, boolean decompress) {
    Configuration conf = new Configuration(false);
    conf.setBoolean(NativeKernels.COMPRESS_KEY, compress);
    conf.setBoolean(NativeKernels.DECOMPRESS_KEY, decompress);
    return conf;
  }

  private static ZstdNativeCodec codec(Configuration conf) {
    ZstdNativeCodec codec = new ZstdNativeCodec();
    codec.setConf(conf);
    return codec;
  }

  private static ZstdNativeCodec codec(boolean compress, boolean decompress) {
    return codec(conf(compress, decompress));
  }

  private static ZstdCodec javaCodec(String format) {
    Configuration conf = new Configuration(false);
    conf.set(ZstdFormat.ZSTD_FORMAT_KEY, format);
    ZstdCodec codec = new ZstdCodec();
    codec.setConf(conf);
    return codec;
  }

  private static byte[] compress(CompressionCodec writer, byte[] data) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (OutputStream out = writer.createOutputStream(bytes)) {
      out.write(data);
    }
    return bytes.toByteArray();
  }

  private static byte[] decompress(CompressionCodec reader, byte[] compressed, int length)
    throws IOException {
    try (InputStream in = reader.createInputStream(new ByteArrayInputStream(compressed))) {
      byte[] result = new byte[length];
      IOUtils.readFully(in, result, 0, result.length);
      assertEquals(-1, in.read());
      return result;
    }
  }

  private static byte[] roundTrip(CompressionCodec writer, CompressionCodec reader, byte[] data)
    throws IOException {
    return decompress(reader, compress(writer, data), data.length);
  }

  private static byte[] data(int size) {
    byte[] data = new byte[size];
    for (int i = 0; i < data.length; i++) {
      data[i] = (byte) ("zstd native per direction " + (i / 100)).charAt(i % 27);
    }
    return data;
  }

  /** Text of random words and numbers, which compresses better at higher levels. */
  private static byte[] text(int size) {
    StringBuilder sb = new StringBuilder();
    Random rnd = new Random(size);
    String[] words = { "row", "family", "qualifier", "value", "timestamp", "region", "store" };
    while (sb.length() < size) {
      sb.append(words[rnd.nextInt(words.length)]).append(rnd.nextInt(100000)).append(" ");
    }
    return Arrays.copyOf(sb.toString().getBytes(StandardCharsets.UTF_8), size);
  }

  @Test
  public void testKernelPerDirection() throws IOException {
    boolean available = NativeCompressionLibrary.isAvailable();
    // More than the buffer size, so the frame format writes more than one frame
    byte[] data = data(600_000);
    for (String format : new String[] { ZstdFormat.BLOCK, ZstdFormat.FRAME }) {
      ZstdCodec java = javaCodec(format);
      for (boolean c : new boolean[] { false, true }) {
        for (boolean d : new boolean[] { false, true }) {
          Configuration conf = conf(c, d);
          conf.set(ZstdFormat.ZSTD_FORMAT_KEY, format);
          ZstdNativeCodec codec = codec(conf);
          assertEquals(c && available, codec.isNativeCompress());
          assertEquals(d && available, codec.isNativeDecompress());
          // The same formats whatever the kernels: each reads the other's streams
          assertArrayEquals(data, roundTrip(codec, java, data), format);
          assertArrayEquals(data, roundTrip(java, codec, data), format);
          assertArrayEquals(data, roundTrip(codec, codec, data), format);
          // And the other format, which reading detects
          ZstdCodec other =
            javaCodec(ZstdFormat.BLOCK.equals(format) ? ZstdFormat.FRAME : ZstdFormat.BLOCK);
          assertArrayEquals(data, roundTrip(other, codec, data), format);
        }
      }
    }
  }

  @Test
  public void testFormatWritten() throws IOException {
    byte[] data = data(10_000);
    for (boolean c : new boolean[] { false, true }) {
      Configuration conf = conf(c, false);
      byte[] block = compress(codec(conf), data);
      // The block format starts with the uncompressed length, big endian
      assertEquals(data.length, ((block[0] & 0xff) << 24) | ((block[1] & 0xff) << 16)
        | ((block[2] & 0xff) << 8) | (block[3] & 0xff));
      conf.set(ZstdFormat.ZSTD_FORMAT_KEY, ZstdFormat.FRAME);
      byte[] frame = compress(codec(conf), data);
      assertEquals(0x28, frame[0]);
      assertEquals((byte) 0xB5, frame[1]);
      assertEquals(0x2F, frame[2]);
      assertEquals((byte) 0xFD, frame[3]);
    }
  }

  @Test
  public void testOwnPooledTypes() {
    ZstdNativeCodec codec = codec(true, true);
    ZstdCodec java = new ZstdCodec();
    assertNotEquals(java.getCompressorType(), codec.getCompressorType());
    assertNotEquals(java.getDecompressorType(), codec.getDecompressorType());
    assertNotEquals(java.getByteBuffDecompressorType(), codec.getByteBuffDecompressorType());
    assertEquals(codec.getCompressorType(), codec.createCompressor().getClass());
    assertEquals(codec.getDecompressorType(), codec.createDecompressor().getClass());
    assertEquals(codec.getByteBuffDecompressorType(),
      codec.createByteBuffDecompressor().getClass());
    // The Java kernels behind the native classes, too
    ZstdNativeCodec javaKernels = codec(false, false);
    assertFalse(javaKernels.isNativeCompress() || javaKernels.isNativeDecompress());
    assertEquals(codec.getCompressorType(), javaKernels.createCompressor().getClass());
    assertEquals(codec.getDecompressorType(), javaKernels.createDecompressor().getClass());
  }

  /** The native kernel takes the level and checksum, but not the tuning, from the settings. */
  @Test
  public void testSettings() throws IOException {
    NativeTestSupport.assumeNative();
    byte[] data = text(100_000);
    Configuration conf = conf(true, true);
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 1);
    byte[] level1 = compress(codec(conf), data);
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 19);
    byte[] level19 = compress(codec(conf), data);
    assertTrue(level19.length < level1.length, level19.length + " < " + level1.length);
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 0);
    byte[] level0 = compress(codec(conf), data);
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 3);
    byte[] level3 = compress(codec(conf), data);
    assertArrayEquals(level3, level0, "level 0 is level 3");
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 99);
    byte[] level99 = compress(codec(conf), data);
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 22);
    assertArrayEquals(compress(codec(conf), data), level99, "levels above 22 are 22");
    // Tuning does not apply to the native kernel
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 3);
    conf.set(ZstdCodec.ZSTD_TUNING_KEY, ZstdCodec.ZSTD_TUNING_REFERENCE);
    assertArrayEquals(level3, compress(codec(conf), data), "reference tuning");
    conf.set(ZstdCodec.ZSTD_TUNING_KEY, ZstdCodec.ZSTD_TUNING_THROUGHPUT);
    assertArrayEquals(level3, compress(codec(conf), data), "throughput tuning");
    // The checksum adds four bytes to the one frame
    conf.setBoolean(ZstdCodec.ZSTD_CHECKSUM_KEY, true);
    assertEquals(level3.length + 4, compress(codec(conf), data).length);
  }

  /** A pooled compressor follows the level and checksum settings on reinit. */
  @Test
  public void testReinit() throws IOException {
    NativeTestSupport.assumeNative();
    Configuration conf = conf(true, true);
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 1);
    ZstdNativeCodec codec = codec(conf);
    Compressor c = codec.createCompressor();
    ZstdCodecSupport.KernelCompressor kc = (ZstdCodecSupport.KernelCompressor) c;
    assertTrue(kc.getKernel() instanceof ZstdNativeCompressor);
    assertTrue(kc.getKernel().toString().contains("level 1,"), kc.getKernel().toString());
    Configuration changed = new Configuration(conf);
    changed.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 7);
    changed.setBoolean(ZstdCodec.ZSTD_CHECKSUM_KEY, true);
    ((CanReinit) c).reinit(changed);
    assertTrue(kc.getKernel().toString().contains("level 7, checksum"), kc.getKernel().toString());
  }

  /**
   * The codec reads with the stream of {@link ZstdCodec}, whatever the kernels, and so reports the
   * end of the data as that stream does: -1 from every read after it, and the same available.
   */
  @Test
  public void testStreamOfTheJavaCodec() throws IOException {
    byte[] data = data(3000);
    for (String format : new String[] { ZstdFormat.BLOCK, ZstdFormat.FRAME }) {
      ZstdCodec java = javaCodec(format);
      byte[] bytes = compress(java, data);
      for (boolean d : new boolean[] { false, true }) {
        ZstdNativeCodec codec = codec(false, d);
        try (CompressionInputStream in = codec.createInputStream(new ByteArrayInputStream(bytes));
          CompressionInputStream javaIn = java.createInputStream(new ByteArrayInputStream(bytes))) {
          assertEquals(javaIn.getClass(), in.getClass());
          byte[] result = new byte[data.length];
          IOUtils.readFully(in, result, 0, result.length);
          assertArrayEquals(data, result);
          IOUtils.readFully(javaIn, result, 0, result.length);
          for (int i = 0; i < 3; i++) {
            assertEquals(-1, in.read());
            assertEquals(-1, in.read(result, 0, result.length));
            assertEquals(javaIn.read(), in.read());
          }
          assertEquals(javaIn.available(), in.available());
        }
      }
    }
  }

  @Test
  public void testRequiredSwitch() {
    Configuration conf = new Configuration(false);
    conf.setBoolean(NativeKernels.REQUIRED_KEY, true);
    ZstdNativeCodec codec = new ZstdNativeCodec();
    if (NativeCompressionLibrary.isAvailable()) {
      codec.setConf(conf);
    } else {
      assertThrows(IllegalStateException.class, () -> codec.setConf(conf));
      // Not required when neither direction is native
      conf.setBoolean(NativeKernels.COMPRESS_KEY, false);
      conf.setBoolean(NativeKernels.DECOMPRESS_KEY, false);
      codec.setConf(conf);
    }
  }
}
