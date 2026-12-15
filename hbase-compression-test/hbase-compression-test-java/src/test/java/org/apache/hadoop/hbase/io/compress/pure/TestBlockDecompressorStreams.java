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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.function.Supplier;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.DecompressorStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The decompressor streams of the Snappy, LZ4 and LZO codecs hold a compressed chunk in a buffer
 * that grows with the bytes of the chunk the input supplies, not with the length the chunk
 * declares, and reject a chunk length that is not a length.
 */
@Tag(SmallTests.TAG)
public class TestBlockDecompressorStreams {

  /** The buffer of a decompressor stream, which holds a compressed chunk. */
  private static final Field BUFFER;

  static {
    try {
      BUFFER = DecompressorStream.class.getDeclaredField("buffer");
      BUFFER.setAccessible(true);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private static CompressionCodec configured(Supplier<CompressionCodec> supplier) {
    CompressionCodec codec = supplier.get();
    ((Configurable) codec).setConf(new Configuration(false));
    return codec;
  }

  private static byte[] stream(int blockLength, int chunkLength, int chunkBytes) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int value : new int[] { blockLength, chunkLength }) {
      out.write(value >>> 24);
      out.write(value >>> 16);
      out.write(value >>> 8);
      out.write(value);
    }
    for (int i = 0; i < chunkBytes; i++) {
      out.write(i);
    }
    return out.toByteArray();
  }

  private static void check(Supplier<CompressionCodec> supplier)
    throws IOException, ReflectiveOperationException {
    CompressionCodec codec = configured(supplier);
    String name = codec.getClass().getSimpleName();

    // a chunk that declares far more bytes than the input holds, the most a chunk may declare
    int most = ChunkLimits.maxCompressedLength(256 * 1024);
    for (int chunkBytes : new int[] { 0, 10, 100000 }) {
      try (CompressionInputStream in =
        codec.createInputStream(new ByteArrayInputStream(stream(1000, most, chunkBytes)))) {
        assertEquals(-1, in.read(new byte[1000], 0, 1000), name + ": the input ends in the chunk");
        int capacity = ((byte[]) BUFFER.get(in)).length;
        assertTrue(
          capacity <= Math.max(BlockDecompressorStreams.INITIAL_BUFFER_SIZE, 2 * chunkBytes),
          name + ": a buffer of " + capacity + " bytes for " + chunkBytes + " bytes of input");
      }
    }

    // a chunk length that is negative
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(stream(1000, -1, 100)))) {
      IOException e = assertThrows(IOException.class, () -> in.read(new byte[1000], 0, 1000), name);
      assertTrue(e.getMessage().contains("Invalid compressed chunk length"), name + ": " + e);
    }

    // data in chunks larger than the buffer starts at, read back whole
    byte[] data = new byte[300000];
    for (int i = 0; i < data.length; i++) {
      data[i] = (byte) (i * i >>> 7);
    }
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (CompressionOutputStream out = codec.createOutputStream(compressed)) {
      out.write(data, 0, data.length);
    }
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(compressed.toByteArray()))) {
      byte[] read = new byte[data.length];
      IOUtils.readFully(in, read, 0, read.length);
      assertEquals(-1, in.read(), name);
      assertArrayEquals(data, read, name);
    }
  }

  @Test
  public void testSnappy() throws Exception {
    check(SnappyCodec::new);
  }

  @Test
  public void testLz4() throws Exception {
    check(Lz4Codec::new);
  }

  @Test
  public void testLzo() throws Exception {
    check(LzoCodec::new);
  }
}
