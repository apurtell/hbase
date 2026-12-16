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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary;
import org.apache.hadoop.hbase.io.compress.pure.SnappyCodec;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Configuration of {@link SnappyNativeCodec}: the kernel per direction, the fallback to the Java
 * kernels and the native required switch, and the codec's own pooled types. Runs with or without
 * the native library.
 */
@Tag(SmallTests.TAG)
public class TestSnappyNativeCodecConfig {

  private static SnappyNativeCodec codec(boolean compress, boolean decompress) {
    Configuration conf = new Configuration(false);
    conf.setBoolean(NativeKernels.COMPRESS_KEY, compress);
    conf.setBoolean(NativeKernels.DECOMPRESS_KEY, decompress);
    SnappyNativeCodec codec = new SnappyNativeCodec();
    codec.setConf(conf);
    return codec;
  }

  private static byte[] roundTrip(CompressionCodec writer, CompressionCodec reader, byte[] data)
    throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (OutputStream out = writer.createOutputStream(bytes)) {
      out.write(data);
    }
    try (InputStream in = reader.createInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      byte[] result = new byte[data.length];
      IOUtils.readFully(in, result, 0, result.length);
      assertEquals(-1, in.read());
      return result;
    }
  }

  @Test
  public void testKernelPerDirection() throws IOException {
    boolean available = NativeCompressionLibrary.isAvailable();
    byte[] data = new byte[200_000];
    for (int i = 0; i < data.length; i++) {
      data[i] = (byte) ("snp native per direction " + (i / 100)).charAt(i % 26);
    }
    SnappyCodec java = new SnappyCodec();
    for (boolean c : new boolean[] { false, true }) {
      for (boolean d : new boolean[] { false, true }) {
        SnappyNativeCodec codec = codec(c, d);
        assertEquals(c && available, codec.isNativeCompress());
        assertEquals(d && available, codec.isNativeDecompress());
        // The same format whatever the kernels: each reads the other's streams
        assertArrayEquals(data, roundTrip(codec, java, data));
        assertArrayEquals(data, roundTrip(java, codec, data));
        assertArrayEquals(data, roundTrip(codec, codec, data));
      }
    }
  }

  @Test
  public void testOwnPooledTypes() {
    SnappyNativeCodec codec = codec(true, true);
    SnappyCodec java = new SnappyCodec();
    assertNotEquals(java.getCompressorType(), codec.getCompressorType());
    assertNotEquals(java.getDecompressorType(), codec.getDecompressorType());
    assertNotEquals(java.getByteBuffDecompressorType(), codec.getByteBuffDecompressorType());
    assertEquals(codec.getCompressorType(), codec.createCompressor().getClass());
    assertEquals(codec.getDecompressorType(), codec.createDecompressor().getClass());
    assertEquals(codec.getByteBuffDecompressorType(),
      codec.createByteBuffDecompressor().getClass());
    // The Java kernels behind the native classes, too
    SnappyNativeCodec javaKernels = codec(false, false);
    assertFalse(javaKernels.isNativeCompress() || javaKernels.isNativeDecompress());
    assertEquals(codec.getCompressorType(), javaKernels.createCompressor().getClass());
    assertEquals(codec.getDecompressorType(), javaKernels.createDecompressor().getClass());
  }

  /**
   * The codec reads with the stream of {@link SnappyCodec}, whatever the kernels, and so reports
   * the end of the data as that stream does: -1 from every read after it, and the same available.
   */
  @Test
  public void testStreamOfTheJavaCodec() throws IOException {
    byte[] data = new byte[3000];
    for (int i = 0; i < data.length; i++) {
      data[i] = (byte) ("snp native stream end " + (i / 50)).charAt(i % 22);
    }
    SnappyCodec java = new SnappyCodec();
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (OutputStream out = java.createOutputStream(bytes)) {
      out.write(data);
    }
    for (boolean d : new boolean[] { false, true }) {
      SnappyNativeCodec codec = codec(false, d);
      try (
        CompressionInputStream in =
          codec.createInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        CompressionInputStream javaIn =
          java.createInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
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

  @Test
  public void testRequiredSwitch() {
    Configuration conf = new Configuration(false);
    conf.setBoolean(NativeKernels.REQUIRED_KEY, true);
    SnappyNativeCodec codec = new SnappyNativeCodec();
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
