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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.pure.ZstdCodec;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * {@link ZstdNativeCodec} applies the same limits on one chunk as {@link ZstdCodec}, 256 times its
 * buffer size and at least 64 MiB, through its input stream and through its Hadoop decompressor,
 * with the native and with the Java decompression kernel.
 */
@Tag(MediumTests.TAG)
public class TestZstdNativeChunkLimits {

  private static final int DEFAULT_BUFFER_SIZE = 256 * 1024;
  /** The limit on what a chunk decompresses to for the default buffer size. */
  private static final int LIMIT = 64 * 1024 * 1024;
  /** The limit on the length of a compressed chunk for the default buffer size. */
  private static final int COMPRESSED_LIMIT = LIMIT + LIMIT / 4 + 1024;

  private static ZstdNativeCodec codec(boolean nativeKernels, int bufferSize) {
    Configuration conf = new Configuration(false);
    conf.setBoolean(NativeKernels.COMPRESS_KEY, nativeKernels);
    conf.setBoolean(NativeKernels.DECOMPRESS_KEY, nativeKernels);
    if (nativeKernels) {
      NativeTestSupport.requireNative(conf);
    }
    if (bufferSize > 0) {
      conf.setInt(ZstdCodec.ZSTD_BUFFER_SIZE_KEY, bufferSize);
    }
    ZstdNativeCodec codec = new ZstdNativeCodec();
    codec.setConf(conf);
    return codec;
  }

  private static byte value(long i) {
    return (byte) ((i >>> 10) * 31 + (i & 7));
  }

  /**
   * Writes the given number of bytes as one chunk of the block format, with the Java compressor.
   */
  private static byte[] writeOneChunk(int length) throws IOException {
    byte[] data = new byte[length];
    for (int i = 0; i < length; i++) {
      data[i] = value(i);
    }
    Configuration conf = new Configuration(false);
    conf.setInt(ZstdCodec.ZSTD_BUFFER_SIZE_KEY, 128 * 1024 * 1024);
    conf.setInt(ZstdCodec.ZSTD_LEVEL_KEY, 1);
    ZstdCodec writer = new ZstdCodec();
    writer.setConf(conf);
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (CompressionOutputStream out = writer.createOutputStream(compressed)) {
      out.write(data, 0, length);
    }
    byte[] stream = compressed.toByteArray();
    assertEquals(stream.length - 8, readInt(stream, 4), "the stream has one chunk");
    return stream;
  }

  private static int readInt(byte[] b, int off) {
    return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8)
      | (b[off + 3] & 0xFF);
  }

  private static void writeInt(ByteArrayOutputStream out, int value) {
    out.write(value >>> 24);
    out.write(value >>> 16);
    out.write(value >>> 8);
    out.write(value);
  }

  private static long read(ZstdNativeCodec codec, Decompressor decompressor, byte[] stream,
    boolean generated) throws IOException {
    long total = 0;
    byte[] buffer = new byte[1 << 16];
    InputStream raw = new ByteArrayInputStream(stream);
    try (CompressionInputStream in = decompressor == null
      ? codec.createInputStream(raw)
      : codec.createInputStream(raw, decompressor)) {
      int n;
      while ((n = in.read(buffer, 0, buffer.length)) > 0) {
        for (int i = 0; i < n; i++) {
          if (generated && buffer[i] != value(total + i)) {
            throw new AssertionError("wrong data at " + (total + i));
          }
        }
        total += n;
      }
    }
    return total;
  }

  private static void assertNamesLimit(IOException e, int limit) {
    String message = String.valueOf(e.getMessage());
    assertTrue(message.contains(ZstdCodec.ZSTD_BUFFER_SIZE_KEY)
      && message.contains("limit of " + limit + " bytes"), message);
  }

  private static void checkWrittenChunks(boolean nativeKernels) throws IOException {
    ZstdNativeCodec reader = codec(nativeKernels, 0);
    String name = "native kernels " + nativeKernels;
    byte[] atLimit = writeOneChunk(LIMIT);
    assertEquals(LIMIT, read(reader, null, atLimit, true), name);
    assertEquals(LIMIT, read(codec(nativeKernels, 4096), null, atLimit, true), name);

    byte[] overLimit = writeOneChunk(LIMIT + 1);
    Decompressor decompressor = reader.createDecompressor();
    IOException e =
      assertThrows(IOException.class, () -> read(reader, decompressor, overLimit, true), name);
    assertNamesLimit(e, LIMIT);
    assertEquals(LIMIT + 1,
      read(codec(nativeKernels, 2 * DEFAULT_BUFFER_SIZE), null, overLimit, true), name);
  }

  @Test
  public void testNativeKernel() throws IOException {
    NativeTestSupport.assumeNative();
    checkWrittenChunks(true);
  }

  @Test
  public void testJavaKernel() throws IOException {
    checkWrittenChunks(false);
  }

  /** A compressed chunk length above the limit is refused before the chunk is read. */
  private static void checkCompressedChunkLengthAboveTheLimit(boolean nativeKernels)
    throws IOException {
    for (int length : new int[] { COMPRESSED_LIMIT + 1, Integer.MAX_VALUE }) {
      ByteArrayOutputStream stream = new ByteArrayOutputStream();
      writeInt(stream, 1000);
      writeInt(stream, length);
      stream.write(new byte[100], 0, 100);
      ZstdNativeCodec reader = codec(nativeKernels, 0);
      IOException e = assertThrows(IOException.class,
        () -> read(reader, null, stream.toByteArray(), false), "length " + length);
      String message = String.valueOf(e.getMessage());
      assertTrue(message.contains("compressed chunk length " + length)
        && message.contains(ZstdCodec.ZSTD_BUFFER_SIZE_KEY), message);
    }
  }

  @Test
  public void testCompressedChunkLengthAboveTheLimitNativeKernel() throws IOException {
    NativeTestSupport.assumeNative();
    checkCompressedChunkLengthAboveTheLimit(true);
  }

  @Test
  public void testCompressedChunkLengthAboveTheLimitJavaKernel() throws IOException {
    checkCompressedChunkLengthAboveTheLimit(false);
  }
}
