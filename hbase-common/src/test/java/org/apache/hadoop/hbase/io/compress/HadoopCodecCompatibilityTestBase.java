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
package org.apache.hadoop.hbase.io.compress;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.util.Bytes;
import org.apache.hadoop.hbase.util.RandomDistribution;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.hadoop.util.ReflectionUtils;

/**
 * Helpers for verifying that an HBase codec and a Hadoop codec for the same algorithm read each
 * other's output, so that either can be configured for existing data.
 */
public class HadoopCodecCompatibilityTestBase {

  /** Size of each write in the many small writes case. */
  protected static final int WRITE_SIZE = 4096;

  /**
   * Many times the default codec buffer size of 256 KB, so data written in one call is split into
   * many chunks.
   */
  protected static final int LARGE_SIZE = 16 * 1024 * 1024;

  protected static Configuration conf() {
    return new Configuration();
  }

  protected static CompressionCodec newCodec(String className, Configuration conf)
    throws ClassNotFoundException {
    return (CompressionCodec) ReflectionUtils.newInstance(Class.forName(className), conf);
  }

  /** A few KB of repetitive text. */
  protected static byte[] smallInput() {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; sb.length() < 4000; i++) {
      sb.append("row-").append(i % 97).append("/family:qualifier-").append(i % 13).append(' ');
    }
    return sb.toString().getBytes(StandardCharsets.UTF_8);
  }

  protected static byte[] randomInput(int size, long seed) {
    byte[] input = new byte[size];
    new Random(seed).nextBytes(input);
    return input;
  }

  /** Compressible input with a skewed byte distribution. */
  protected static byte[] zipf(int size, double sigma, long seed) {
    RandomDistribution.DiscreteRNG rng =
      new RandomDistribution.Zipf(new Random(seed), 0, Byte.MAX_VALUE, sigma);
    byte[] input = new byte[size];
    for (int i = 0; i < input.length; i++) {
      input[i] = (byte) rng.nextInt();
    }
    return input;
  }

  /** Inputs written in a single call, as the HFile writer writes a block. */
  protected static List<byte[]> singleWriteInputs() {
    List<byte[]> inputs = new ArrayList<>();
    inputs.add(smallInput());
    inputs.add(zipf(1024 * 1024, 2, 1L));
    inputs.add(zipf(LARGE_SIZE, 3, 2L));
    inputs.add(randomInput(1024 * 1024, 3L));
    return inputs;
  }

  protected static byte[] compress(CompressionCodec codec, byte[] data, int writeSize)
    throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    Compressor compressor = codec.createCompressor();
    try (CompressionOutputStream out = codec.createOutputStream(baos, compressor)) {
      for (int off = 0; off < data.length; off += writeSize) {
        out.write(data, off, Math.min(writeSize, data.length - off));
      }
    }
    return baos.toByteArray();
  }

  protected static byte[] decompress(CompressionCodec codec, byte[] compressed, int length)
    throws IOException {
    byte[] plain = new byte[length];
    Decompressor decompressor = codec.createDecompressor();
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(compressed), decompressor)) {
      IOUtils.readFully(in, plain, 0, plain.length);
      // The stream ends where the data ends
      assertEquals(-1, in.read());
    }
    return plain;
  }

  /**
   * Each codec reads what either codec wrote, for single writes and for many small writes.
   */
  protected void codecsInterchangeableTest(CompressionCodec hadoop, CompressionCodec hbase)
    throws Exception {
    CompressionCodec[] codecs = { hadoop, hbase };
    List<byte[]> inputs = singleWriteInputs();
    byte[] manyWrites = zipf(LARGE_SIZE, 2, 4L);
    for (CompressionCodec writer : codecs) {
      for (CompressionCodec reader : codecs) {
        for (byte[] input : inputs) {
          byte[] compressed = compress(writer, input, input.length);
          assertArrayEquals(input, decompress(reader, compressed, input.length),
            describe(writer, reader, "single write of " + input.length));
        }
        byte[] compressed = compress(writer, manyWrites, WRITE_SIZE);
        assertArrayEquals(manyWrites, decompress(reader, compressed, manyWrites.length),
          describe(writer, reader, "writes of " + WRITE_SIZE));
      }
    }
  }

  /**
   * For an input smaller than the codec buffer both codecs write the same framing: one block header
   * giving the uncompressed length, then one chunk header giving the length of the compressed chunk
   * that fills the rest of the output. The compressed chunks themselves may differ where the codecs
   * use different compressor implementations.
   */
  protected void sameFramingTest(CompressionCodec hadoop, CompressionCodec hbase) throws Exception {
    for (byte[] input : new byte[][] { smallInput(), zipf(64 * 1024, 2, 5L) }) {
      for (CompressionCodec codec : new CompressionCodec[] { hadoop, hbase }) {
        byte[] compressed = compress(codec, input, input.length);
        String what = codec.getClass().getName() + ", input of " + input.length + " bytes";
        assertEquals(input.length, Bytes.toInt(compressed, 0), what + ", block header");
        assertEquals(compressed.length - 2 * Bytes.SIZEOF_INT, Bytes.toInt(compressed, 4),
          what + ", chunk header");
      }
    }
  }

  /**
   * Through the compression algorithm streams, data written with one codec configured is read with
   * the other configured, in both directions. Covers the HFile block pattern (one block per stream)
   * and the WAL value pattern (one long-lived stream, a block per value).
   */
  protected void algorithmStreamsInterchangeableTest(Compression.Algorithm algo, String key,
    String hadoopCodec, String hbaseCodec) throws Exception {
    String[][] pairs = { { hadoopCodec, hbaseCodec }, { hbaseCodec, hadoopCodec } };
    try {
      for (String[] pair : pairs) {
        for (byte[] input : singleWriteInputs()) {
          reload(algo, key, pair[0]);
          byte[] compressed = writeBlock(algo, input);
          reload(algo, key, pair[1]);
          assertArrayEquals(input, readBlock(algo, compressed, input.length),
            pair[0] + " -> " + pair[1] + ", block of " + input.length);
        }
        List<byte[]> values = new ArrayList<>();
        // Values smaller than the codec buffer, so each is written as one block
        for (int i = 0; i < 64; i++) {
          values.add(zipf(1 + (i * 7919) % (128 * 1024), 2, 100L + i));
        }
        reload(algo, key, pair[0]);
        byte[] wal = writeValues(algo, values);
        reload(algo, key, pair[1]);
        readValues(algo, wal, values, pair[0] + " -> " + pair[1]);
      }
    } finally {
      algo.reload(conf());
    }
  }

  private static void reload(Compression.Algorithm algo, String key, String codec) {
    Configuration conf = conf();
    conf.set(key, codec);
    assertEquals(codec, algo.reload(conf).getClass().getName());
  }

  private static byte[] writeBlock(Compression.Algorithm algo, byte[] input) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    Compressor compressor = algo.getCompressor();
    try {
      CompressionOutputStream out = algo.createPlainCompressionStream(baos, compressor);
      out.write(input, 0, input.length);
      out.flush();
      out.finish();
    } finally {
      algo.returnCompressor(compressor);
    }
    return baos.toByteArray();
  }

  private static byte[] readBlock(Compression.Algorithm algo, byte[] compressed, int length)
    throws IOException {
    byte[] plain = new byte[length];
    Decompressor decompressor = algo.getDecompressor();
    try (InputStream in =
      algo.createDecompressionStream(new ByteArrayInputStream(compressed), decompressor, 0)) {
      IOUtils.readFully(in, plain, 0, length);
    } finally {
      algo.returnDecompressor(decompressor);
    }
    return plain;
  }

  private static byte[] writeValues(Compression.Algorithm algo, List<byte[]> values)
    throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    Compressor compressor = algo.getCompressor();
    try {
      OutputStream out = algo.createCompressionStream(baos, compressor, 64 * 1024);
      for (byte[] value : values) {
        out.write(value);
        out.flush();
      }
    } finally {
      algo.returnCompressor(compressor);
    }
    return baos.toByteArray();
  }

  private static void readValues(Compression.Algorithm algo, byte[] compressed, List<byte[]> values,
    String what) throws IOException {
    Decompressor decompressor = algo.getDecompressor();
    try (InputStream in = algo.createDecompressionStream(new ByteArrayInputStream(compressed),
      decompressor, 64 * 1024)) {
      for (int i = 0; i < values.size(); i++) {
        byte[] value = values.get(i);
        byte[] plain = new byte[value.length];
        IOUtils.readFully(in, plain, 0, plain.length);
        assertArrayEquals(value, plain, what + ", value " + i);
      }
    } finally {
      algo.returnDecompressor(decompressor);
    }
  }

  private static String describe(CompressionCodec writer, CompressionCodec reader, String what) {
    return writer.getClass().getName() + " -> " + reader.getClass().getName() + ", " + what;
  }
}
