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
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.function.Supplier;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.hadoop.util.ReflectionUtils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A reader configured with the default buffer size reads Hadoop block streams whose chunks are
 * larger than that buffer.
 * <p>
 * Writers of the same formats may use larger chunks. hadoop-lzo, for example, uses a 256 KB buffer
 * by default and writes chunks of up to 245,693 uncompressed bytes, while HBase's Java LZO codec
 * defaults to a 64 KB buffer. Streams are framed here by hand, as Hadoop's BlockCompressorStream
 * frames them, with chunks compressed by the Java compressors, and are also written by the Java
 * codecs configured with larger buffers.
 */
@Tag(SmallTests.TAG)
public class TestDecompressorChunkSizes {

  /** The largest chunk hadoop-lzo writes with its default 256 KB buffer. */
  private static final int HADOOP_LZO_DEFAULT_CHUNK = 256 * 1024 - ((256 * 1024 >> 4) + 64 + 3);

  private static final int[] CHUNK_SIZES =
    { 64 * 1024, HADOOP_LZO_DEFAULT_CHUNK, 256 * 1024, 1024 * 1024, 4 * 1024 * 1024 };

  @Test
  public void testLzo() throws Exception {
    chunkSizesTest(LzoCodec.class, LzoCodec.LZO_BUFFER_SIZE_KEY, LzoCompressor::new,
      Compression.Algorithm.LZO, Compression.LZO_CODEC_CLASS_KEY);
  }

  @Test
  public void testLz4() throws Exception {
    chunkSizesTest(Lz4Codec.class, Lz4Codec.LZ4_BUFFER_SIZE_KEY, Lz4Compressor::new,
      Compression.Algorithm.LZ4, Compression.LZ4_CODEC_CLASS_KEY);
  }

  @Test
  public void testSnappy() throws Exception {
    chunkSizesTest(SnappyCodec.class, SnappyCodec.SNAPPY_BUFFER_SIZE_KEY, SnappyCompressor::new,
      Compression.Algorithm.SNAPPY, Compression.SNAPPY_CODEC_CLASS_KEY);
  }

  @Test
  public void testZstd() throws Exception {
    chunkSizesTest(ZstdCodec.class, ZstdCodec.ZSTD_BUFFER_SIZE_KEY, ZstdCompressor::new,
      Compression.Algorithm.ZSTD, Compression.ZSTD_CODEC_CLASS_KEY);
  }

  @Test
  public void testTruncatedChunkFailsWithIOException() throws Exception {
    byte[] data = text(64 * 1024);
    for (Supplier<Compressor> compressor : Arrays.<Supplier<Compressor>> asList(LzoCompressor::new,
      Lz4Compressor::new, SnappyCompressor::new, ZstdCompressor::new)) {
      Compressor c = compressor.get();
      byte[] chunk = new byte[c.maxCompressedLength(data.length)];
      int n = c.compress(data, 0, data.length, chunk, 0, chunk.length);
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      DataOutputStream out = new DataOutputStream(baos);
      out.writeInt(data.length);
      out.writeInt(n / 2);
      out.write(chunk, 0, n / 2);
      out.flush();
      CompressionCodec codec = codecFor(c, new Configuration());
      assertThrows(IOException.class, () -> read(codec, null, baos.toByteArray(), data.length),
        c.getClass().getSimpleName());
    }
  }

  private void chunkSizesTest(Class<? extends CompressionCodec> codecClass, String bufferSizeKey,
    Supplier<Compressor> compressor, Compression.Algorithm algo, String codecKey) throws Exception {
    // The reader has the default configuration
    CompressionCodec reader = ReflectionUtils.newInstance(codecClass, new Configuration());
    for (int chunkSize : CHUNK_SIZES) {
      for (byte[] data : new byte[][] { text(2 * chunkSize + 13), random(chunkSize, chunkSize) }) {
        String what =
          codecClass.getSimpleName() + ", chunks of " + chunkSize + ", input of " + data.length;
        // One block of many chunks, as for a large single write
        byte[] oneBlock = frame(compressor.get(), data, data.length, chunkSize);
        assertArrayEquals(data, read(reader, null, oneBlock, data.length), what + ", one block");
        // One chunk per block, as for many small writes
        byte[] blocks = frame(compressor.get(), data, chunkSize, chunkSize);
        assertArrayEquals(data, read(reader, null, blocks, data.length), what + ", many blocks");
        // Written by the Java codec configured with a buffer of the chunk size
        Configuration conf = new Configuration();
        conf.setInt(bufferSizeKey, chunkSize);
        CompressionCodec writer = ReflectionUtils.newInstance(codecClass, conf);
        assertArrayEquals(data, read(reader, null, write(writer, data), data.length),
          what + ", written with a larger buffer");
      }
    }

    // Through the compression algorithm with a pooled decompressor, as the HFile reader reads a
    // block. A decompressor that has grown for a large chunk still reads small chunks, and its
    // buffers return to the configured size when it is reset. The algorithm is left using the
    // Java codec, as the other tests in this module leave it.
    Configuration conf = new Configuration();
    conf.set(codecKey, codecClass.getName());
    algo.reload(conf);
    byte[] large = text(3 * 1024 * 1024);
    byte[] small = text(1000);
    Decompressor decompressor = algo.getDecompressor();
    try {
      HadoopDecompressor<?> hadoopDecompressor = (HadoopDecompressor<?>) decompressor;
      final int configured = hadoopDecompressor.outBuf.capacity();
      assertArrayEquals(large, readAlgorithm(algo, decompressor,
        frame(compressor.get(), large, large.length, 1024 * 1024), large.length));
      assertTrue(hadoopDecompressor.outBuf.capacity() >= 1024 * 1024,
        "output buffer grew for a large chunk");
      decompressor.reset();
      assertEquals(configured, hadoopDecompressor.outBuf.capacity(),
        "output buffer size after reset");
      assertEquals(configured, hadoopDecompressor.inBuf.capacity(),
        "input buffer size after reset");
      assertArrayEquals(small, readAlgorithm(algo, decompressor,
        frame(compressor.get(), small, small.length, small.length), small.length));
      decompressor.reset();
      assertArrayEquals(large, readAlgorithm(algo, decompressor,
        frame(compressor.get(), large, large.length, HADOOP_LZO_DEFAULT_CHUNK), large.length));
    } finally {
      algo.returnDecompressor(decompressor);
    }
  }

  /**
   * Frames data as Hadoop's BlockCompressorStream does: each block starts with its uncompressed
   * length, followed by its chunks, each a compressed length and the compressed bytes. All lengths
   * are 4-byte big-endian integers.
   */
  private static byte[] frame(Compressor compressor, byte[] data, int blockSize, int chunkSize)
    throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(baos);
    byte[] chunk = new byte[compressor.maxCompressedLength(chunkSize)];
    for (int block = 0; block < data.length; block += blockSize) {
      int blockEnd = Math.min(data.length, block + blockSize);
      out.writeInt(blockEnd - block);
      for (int off = block; off < blockEnd; off += chunkSize) {
        int len = Math.min(chunkSize, blockEnd - off);
        int n = compressor.compress(data, off, len, chunk, 0, chunk.length);
        out.writeInt(n);
        out.write(chunk, 0, n);
      }
    }
    out.flush();
    return baos.toByteArray();
  }

  private static byte[] write(CompressionCodec codec, byte[] data) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (CompressionOutputStream out = codec.createOutputStream(baos)) {
      out.write(data);
    }
    return baos.toByteArray();
  }

  private static byte[] read(CompressionCodec codec, Decompressor decompressor, byte[] compressed,
    int length) throws IOException {
    byte[] plain = new byte[length];
    try (CompressionInputStream in = decompressor == null
      ? codec.createInputStream(new ByteArrayInputStream(compressed))
      : codec.createInputStream(new ByteArrayInputStream(compressed), decompressor)) {
      IOUtils.readFully(in, plain, 0, length);
      assertEquals(-1, in.read());
    }
    return plain;
  }

  private static byte[] readAlgorithm(Compression.Algorithm algo, Decompressor decompressor,
    byte[] compressed, int length) throws IOException {
    byte[] plain = new byte[length];
    try (InputStream in =
      algo.createDecompressionStream(new ByteArrayInputStream(compressed), decompressor, 0)) {
      IOUtils.readFully(in, plain, 0, length);
    }
    return plain;
  }

  private static CompressionCodec codecFor(Compressor compressor, Configuration conf) {
    if (compressor instanceof LzoCompressor) {
      return ReflectionUtils.newInstance(LzoCodec.class, conf);
    } else if (compressor instanceof Lz4Compressor) {
      return ReflectionUtils.newInstance(Lz4Codec.class, conf);
    } else if (compressor instanceof SnappyCompressor) {
      return ReflectionUtils.newInstance(SnappyCodec.class, conf);
    }
    return ReflectionUtils.newInstance(ZstdCodec.class, conf);
  }

  /** Compressible text, from a fixed seed. */
  private static byte[] text(int size) {
    Random rand = new Random(size);
    StringBuilder sb = new StringBuilder(size + 64);
    while (sb.length() < size) {
      sb.append("row-").append(rand.nextInt(10000)).append("/cf:q").append(rand.nextInt(16))
        .append('/').append(1700000000000L + rand.nextInt(1000000)).append(" value-")
        .append(rand.nextInt(100)).append('\n');
    }
    return Arrays.copyOf(sb.toString().getBytes(StandardCharsets.US_ASCII), size);
  }

  private static byte[] random(int size, long seed) {
    byte[] data = new byte[size];
    new Random(seed).nextBytes(data);
    return data;
  }
}
