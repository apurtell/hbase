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
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.HadoopCodecCompatibilityTestBase;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.hadoop.io.compress.bzip2.Bzip2Factory;
import org.apache.hadoop.io.compress.bzip2.CBZip2OutputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verify that data written by Hadoop's BZip2Codec can be read by HBase's Java bzip2 codec, and the
 * reverse, at the codec level, for streams written one after another, and through the compression
 * algorithm streams used for HFile blocks and WAL values.
 * <p>
 * Hadoop's codec is used through its pure Java implementation, which writes and reads the same
 * standard bzip2 format as its native implementation. The pure Java implementation does not provide
 * a compressor or decompressor that can be taken from a codec pool, so where the compression
 * algorithm would take one from the pool, none is given to Hadoop's codec.
 */
@Tag(MediumTests.TAG)
public class TestBZip2HadoopCompatibility extends HadoopCodecCompatibilityTestBase {

  private static final String HADOOP_CODEC = "org.apache.hadoop.io.compress.BZip2Codec";
  private static final String HBASE_CODEC = BZip2Codec.class.getName();

  @BeforeAll
  public static void setUp() {
    // These tests are for the pure Java path. TestBZip2NativeCompatibility covers the native one.
    assumeFalse(Bzip2Factory.isNativeBzip2Loaded(conf()),
      "These tests compare with Hadoop's pure Java bzip2 implementation");
  }

  private static List<byte[]> inputs() {
    List<byte[]> inputs = new ArrayList<>();
    inputs.add(smallInput());
    inputs.add(zipf(1024 * 1024, 2, 1L));
    // More than two 900 KB bzip2 blocks
    inputs.add(zipf(2 * 1024 * 1024 + 500 * 1024, 3, 2L));
    inputs.add(randomInput(256 * 1024, 3L));
    // Long runs, which bzip2 encodes before block sorting
    byte[] runs = new byte[1024 * 1024];
    for (int i = 0; i < runs.length; i++) {
      runs[i] = (byte) ((i / 1000) % 3);
    }
    inputs.add(runs);
    return inputs;
  }

  @Test
  public void testCodecsInterchangeable() throws Exception {
    CompressionCodec[] codecs = { newCodec(HADOOP_CODEC, conf()), newCodec(HBASE_CODEC, conf()) };
    byte[] manyWrites = zipf(2 * 1024 * 1024, 2, 4L);
    for (CompressionCodec writer : codecs) {
      List<byte[]> compressed = new ArrayList<>();
      List<byte[]> inputs = inputs();
      for (byte[] input : inputs) {
        compressed.add(compress(writer, input, input.length));
      }
      byte[] manyWritesCompressed = compress(writer, manyWrites, WRITE_SIZE);
      for (CompressionCodec reader : codecs) {
        String what = writer.getClass().getName() + " -> " + reader.getClass().getName();
        for (int i = 0; i < inputs.size(); i++) {
          byte[] input = inputs.get(i);
          assertArrayEquals(input, decompress(reader, compressed.get(i), input.length),
            what + ", single write of " + input.length);
        }
        assertArrayEquals(manyWrites, decompress(reader, manyWritesCompressed, manyWrites.length),
          what + ", writes of " + WRITE_SIZE);
      }
    }
  }

  /**
   * Both codecs write a standard bzip2 stream: the "BZh" signature, the block size, then the first
   * block, which starts with the block magic number.
   */
  @Test
  public void testStandardStreamFormat() throws Exception {
    byte[] blockMagic = { 0x31, 0x41, 0x59, 0x26, 0x53, 0x59 };
    for (String codec : new String[] { HADOOP_CODEC, HBASE_CODEC }) {
      byte[] compressed = compress(newCodec(codec, conf()), smallInput(), smallInput().length);
      assertEquals("BZh9", new String(compressed, 0, 4, StandardCharsets.US_ASCII), codec);
      assertArrayEquals(blockMagic, Arrays.copyOfRange(compressed, 4, 10), codec);
    }
  }

  /**
   * Streams written one after another by either codec, including empty streams, as the WAL value
   * compression writes them. HBase's codec reads them one stream per input segment, as the WAL
   * value compression reads them. Hadoop's codec reads them as one input.
   */
  @Test
  public void testConcatenatedStreams() throws Exception {
    List<byte[]> parts = new ArrayList<>();
    parts.add(smallInput());
    parts.add(new byte[0]);
    parts.add(zipf(100 * 1024, 2, 5L));
    parts.add(zipf(1024 * 1024 + 7, 2, 6L));
    parts.add(randomInput(1000, 7L));
    ByteArrayOutputStream all = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      all.write(part);
    }
    byte[] expected = all.toByteArray();
    CompressionCodec hadoop = newCodec(HADOOP_CODEC, conf());
    CompressionCodec hbase = newCodec(HBASE_CODEC, conf());
    for (CompressionCodec writer : new CompressionCodec[] { hadoop, hbase }) {
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      CompressionOutputStream out = writer.createOutputStream(baos, writer.createCompressor());
      int[] ends = new int[parts.size()];
      for (int i = 0; i < parts.size(); i++) {
        out.write(parts.get(i));
        out.finish();
        out.resetState();
        ends[i] = baos.size();
      }
      byte[] compressed = baos.toByteArray();
      String what = writer.getClass().getName();
      assertArrayEquals(expected, decompress(hadoop, compressed, expected.length),
        what + " -> " + HADOOP_CODEC);
      SegmentedInputStream segments = new SegmentedInputStream(compressed, ends);
      readSegments(hbase.createInputStream(segments, hbase.createDecompressor()), segments, parts,
        what + " -> " + HBASE_CODEC);
      // HBase's codec also reads them as one input, as Hadoop's codec does
      assertArrayEquals(expected, decompress(hbase, compressed, expected.length),
        what + " -> " + HBASE_CODEC + ", one input");
    }
  }

  /**
   * The block size comes from HBase's setting, or else Hadoop's, or else is 900 KB. A compressor
   * rereads it when reinitialized with a configuration, and keeps it when reinitialized without
   * one, as when a pooled compressor is reused.
   */
  @Test
  public void testBlockSize() throws Exception {
    byte[] input = zipf(250 * 1024, 2, 13L);
    Configuration conf = conf();
    assertBlockSize(9, newCodec(HBASE_CODEC, conf), input);
    conf.setInt(BZip2Codec.HADOOP_BZIP2_BLOCK_SIZE_KEY, 4);
    assertBlockSize(4, newCodec(HBASE_CODEC, conf), input);
    conf.setInt(BZip2Codec.BZIP2_BLOCK_SIZE_KEY, 1);
    BZip2Codec codec = (BZip2Codec) newCodec(HBASE_CODEC, conf);
    assertBlockSize(1, codec, input);

    Compressor compressor = codec.createCompressor();
    Configuration other = conf();
    other.setInt(BZip2Codec.BZIP2_BLOCK_SIZE_KEY, 6);
    compressor.reinit(other);
    assertEquals('6', compress(codec, compressor, input)[3]);
    compressor.reinit(null);
    assertEquals('6', compress(codec, compressor, input)[3]);

    conf.setInt(BZip2Codec.BZIP2_BLOCK_SIZE_KEY, 0);
    assertThrows(IllegalArgumentException.class, () -> codec.createCompressor());
    conf.setInt(BZip2Codec.BZIP2_BLOCK_SIZE_KEY, 10);
    assertThrows(IllegalArgumentException.class,
      () -> codec.createOutputStream(OutputStream.nullOutputStream()));
  }

  private static void assertBlockSize(int blockSize, CompressionCodec codec, byte[] input)
    throws Exception {
    byte[] compressed = compress(codec, input, input.length);
    assertEquals("BZh" + blockSize, new String(compressed, 0, 4, StandardCharsets.US_ASCII));
    assertArrayEquals(input, decompress(newCodec(HADOOP_CODEC, conf()), compressed, input.length));
  }

  private static byte[] compress(CompressionCodec codec, Compressor compressor, byte[] input)
    throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (CompressionOutputStream out = codec.createOutputStream(baos, compressor)) {
      out.write(input);
    }
    return baos.toByteArray();
  }

  /**
   * One compressor and one decompressor used for one stream after another, of different sizes, as
   * when taken from a codec pool, write the same bytes as new ones and read them back.
   */
  @Test
  public void testReusedCompressorAndDecompressor() throws Exception {
    CompressionCodec hbase = newCodec(HBASE_CODEC, conf());
    CompressionCodec hadoop = newCodec(HADOOP_CODEC, conf());
    Compressor compressor = hbase.createCompressor();
    Decompressor decompressor = hbase.createDecompressor();
    List<byte[]> inputs = new ArrayList<>();
    inputs.add(zipf(1024 * 1024 + 300 * 1024, 2, 14L));
    inputs.add(smallInput());
    inputs.add(new byte[0]);
    inputs.add(randomInput(64 * 1024, 15L));
    inputs.add(zipf(5000, 2, 16L));
    inputs.add(zipf(950 * 1024, 3, 17L));
    inputs.add(new byte[] { 1 });
    for (int round = 0; round < 2; round++) {
      for (byte[] input : inputs) {
        String what = "round " + round + ", input of " + input.length;
        byte[] reused = compress(hbase, compressor, input);
        compressor.reset();
        assertArrayEquals(compress(hbase, input, input.length), reused, what);
        assertArrayEquals(input, decompress(hadoop, reused, input.length), what);
        byte[] plain = new byte[input.length];
        try (CompressionInputStream in =
          hbase.createInputStream(new ByteArrayInputStream(reused), decompressor)) {
          IOUtils.readFully(in, plain, 0, plain.length);
          assertEquals(-1, in.read(), what);
        }
        decompressor.reset();
        assertArrayEquals(input, plain, what);
      }
    }
    compressor.end();
    decompressor.end();
  }

  /**
   * Standard bzip2 streams written one after another with different block sizes, with and without
   * the leading "BZ", each read from its own input segment.
   */
  @Test
  public void testConcatenatedStreamsWithDifferentBlockSizes() throws Exception {
    List<byte[]> parts = new ArrayList<>();
    parts.add(zipf(300 * 1024, 2, 8L));
    parts.add(zipf(250 * 1024, 2, 9L));
    parts.add(smallInput());
    parts.add(zipf(400 * 1024, 2, 12L));
    int[] blockSizes = { 2, 9, 1, 5 };
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    int[] ends = new int[parts.size()];
    for (int i = 0; i < parts.size(); i++) {
      writeStandardStream(compressed, parts.get(i), blockSizes[i], i % 2 == 0);
      ends[i] = compressed.size();
    }
    CompressionCodec codec = newCodec(HBASE_CODEC, conf());
    SegmentedInputStream segments = new SegmentedInputStream(compressed.toByteArray(), ends);
    readSegments(codec.createInputStream(segments, codec.createDecompressor()), segments, parts,
      "different block sizes");

    // A single stream without the leading "BZ", as Hadoop's CBZip2OutputStream writes it on its own
    byte[] a = parts.get(0);
    compressed.reset();
    writeStandardStream(compressed, a, 5, false);
    assertArrayEquals(a, decompress(codec, compressed.toByteArray(), a.length));
  }

  @Test
  public void testEmptyStream() throws Exception {
    CompressionCodec[] codecs = { newCodec(HADOOP_CODEC, conf()), newCodec(HBASE_CODEC, conf()) };
    for (CompressionCodec writer : codecs) {
      byte[] compressed = compress(writer, new byte[0], 1);
      for (CompressionCodec reader : codecs) {
        decompress(reader, compressed, 0);
      }
    }
  }

  @Test
  public void testAlgorithmStreamsInterchangeable() throws Exception {
    String[][] pairs = { { HADOOP_CODEC, HBASE_CODEC }, { HBASE_CODEC, HADOOP_CODEC } };
    Compression.Algorithm algo = Compression.Algorithm.BZIP2;
    try {
      for (String[] pair : pairs) {
        for (byte[] input : inputs()) {
          reload(pair[0]);
          byte[] compressed = writeBlock(algo, input);
          reload(pair[1]);
          assertArrayEquals(input, readBlock(algo, compressed, input.length),
            pair[0] + " -> " + pair[1] + ", block of " + input.length);
        }
        List<byte[]> values = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
          values.add(zipf(1 + (i * 7919) % (128 * 1024), 2, 100L + i));
        }
        reload(pair[0]);
        int[] ends = new int[values.size()];
        byte[] wal = writeValues(algo, values, ends);
        reload(pair[1]);
        readValues(algo, wal, ends, values, pair[0] + " -> " + pair[1]);
      }
    } finally {
      algo.reload(conf());
    }
  }

  /**
   * Malformed input fails with an IOException, from format validation in the decoder.
   */
  @Test
  public void testMalformedInputFailsWithIOException() throws Exception {
    CompressionCodec codec = newCodec(HBASE_CODEC, conf());
    byte[] input = zipf(200 * 1024, 2, 10L);
    byte[] valid = compress(codec, input, input.length);

    // Not bzip2
    assertMalformed(codec, "not bzip2 at all".getBytes(StandardCharsets.US_ASCII), input.length);
    // An invalid block size
    byte[] badBlockSize = valid.clone();
    badBlockSize[3] = '0';
    assertMalformed(codec, badBlockSize, input.length);
    // An invalid block magic number
    byte[] badMagic = valid.clone();
    badMagic[5] ^= 0x01;
    assertMalformed(codec, badMagic, input.length);
    // A block that does not match its checksum
    byte[] badData = valid.clone();
    badData[valid.length / 2] ^= 0x10;
    assertMalformed(codec, badData, input.length);
    // Truncated within a block
    assertMalformed(codec, Arrays.copyOf(valid, valid.length / 2), input.length);

    // Changed bytes, from fixed seeds. Each result is the original data or an IOException.
    Random rand = new Random(11L);
    for (int i = 0; i < 300; i++) {
      byte[] changed = valid.clone();
      int changes = 1 + rand.nextInt(4);
      for (int j = 0; j < changes; j++) {
        changed[rand.nextInt(changed.length)] = (byte) rand.nextInt(256);
      }
      try {
        byte[] plain = readAll(codec, changed, input.length);
        assertArrayEquals(input, plain, "changed input " + i + " decoded to different data");
      } catch (IOException e) {
        // Expected for most changes
      } catch (RuntimeException e) {
        fail("changed input " + i + " failed with " + e, e);
      }
    }
  }

  private static void assertMalformed(CompressionCodec codec, byte[] compressed, int length) {
    assertThrows(IOException.class, () -> readAll(codec, compressed, length));
  }

  /**
   * Reads the stream to its end. A block's checksum is checked when the end of the block is
   * reached, so the whole stream is read. Fails with an EOFException if the stream ends before the
   * expected length.
   */
  private static byte[] readAll(CompressionCodec codec, byte[] compressed, int length)
    throws IOException {
    ByteArrayOutputStream plain = new ByteArrayOutputStream(length);
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(compressed), codec.createDecompressor())) {
      byte[] buf = new byte[64 * 1024];
      int n;
      while ((n = in.read(buf, 0, buf.length)) >= 0) {
        plain.write(buf, 0, n);
      }
    }
    if (plain.size() < length) {
      throw new EOFException("stream ended after " + plain.size() + " bytes");
    }
    return plain.toByteArray();
  }

  /**
   * Writes a standard bzip2 stream with Hadoop's CBZip2OutputStream, with the given block size in
   * units of 100 KB, optionally preceded by "BZ".
   */
  private static void writeStandardStream(OutputStream out, byte[] data, int blockSize,
    boolean withBZ) throws IOException {
    if (withBZ) {
      out.write('B');
      out.write('Z');
    }
    CBZip2OutputStream bz = new CBZip2OutputStream(out, blockSize);
    bz.write(data);
    bz.finish();
  }

  /** The codec the BZIP2 algorithm was last reloaded with. */
  private static String currentCodec;

  private static void reload(String codec) {
    Configuration conf = conf();
    conf.set(Compression.BZIP2_CODEC_CLASS_KEY, codec);
    assertEquals(codec, Compression.Algorithm.BZIP2.reload(conf).getClass().getName());
    currentCodec = codec;
  }

  // Hadoop's pure Java implementation provides placeholder compressors and decompressors that fail
  // when taken from the codec pool, and its streams do not use them, so it is given none.

  private static Compressor getCompressor(Compression.Algorithm algo) {
    return HBASE_CODEC.equals(currentCodec) ? algo.getCompressor() : null;
  }

  private static Decompressor getDecompressor(Compression.Algorithm algo) {
    return HBASE_CODEC.equals(currentCodec) ? algo.getDecompressor() : null;
  }

  private static byte[] writeBlock(Compression.Algorithm algo, byte[] input) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    Compressor compressor = getCompressor(algo);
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
    Decompressor decompressor = getDecompressor(algo);
    try (InputStream in =
      algo.createDecompressionStream(new ByteArrayInputStream(compressed), decompressor, 0)) {
      IOUtils.readFully(in, plain, 0, length);
    } finally {
      algo.returnDecompressor(decompressor);
    }
    return plain;
  }

  /**
   * Writes each value as the WAL value compression does, flushing the compression stream after
   * each, which completes a compressed stream. Records where each value's compressed bytes end.
   */
  private static byte[] writeValues(Compression.Algorithm algo, List<byte[]> values, int[] ends)
    throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    Compressor compressor = getCompressor(algo);
    try {
      OutputStream out = algo.createCompressionStream(baos, compressor, 64 * 1024);
      for (int i = 0; i < values.size(); i++) {
        out.write(values.get(i));
        out.flush();
        ends[i] = baos.size();
      }
    } finally {
      algo.returnCompressor(compressor);
    }
    return baos.toByteArray();
  }

  /**
   * Reads the values. HBase's codec reads them as the WAL value compression does, from one
   * decompression stream given each value's compressed bytes in turn. Hadoop's pure Java codec
   * reads them as one input, since without native code it does not provide what the WAL value
   * compression needs from the codec pool.
   */
  private static void readValues(Compression.Algorithm algo, byte[] compressed, int[] ends,
    List<byte[]> values, String what) throws IOException {
    Decompressor decompressor = getDecompressor(algo);
    SegmentedInputStream segments =
      HBASE_CODEC.equals(currentCodec) ? new SegmentedInputStream(compressed, ends) : null;
    InputStream source = segments != null ? segments : new ByteArrayInputStream(compressed);
    try (InputStream in = algo.createDecompressionStream(source, decompressor, 64 * 1024)) {
      readSegments(in, segments, values, what);
    } finally {
      algo.returnDecompressor(decompressor);
    }
  }

  /**
   * Reads each part in turn. If the segmented input is given, moves it to the next segment after
   * each part, as the WAL value compression does. The segment of an empty part is skipped without
   * reading it, also as the WAL value compression does.
   */
  private static void readSegments(InputStream in, SegmentedInputStream segments,
    List<byte[]> parts, String what) throws IOException {
    try (InputStream closing = in) {
      for (int i = 0; i < parts.size(); i++) {
        byte[] part = parts.get(i);
        byte[] plain = new byte[part.length];
        IOUtils.readFully(in, plain, 0, plain.length);
        assertArrayEquals(part, plain, what + ", part " + i);
        if (segments != null) {
          segments.next();
        }
      }
    }
  }

  /**
   * Gives its data one segment at a time, reporting the end of input at the end of each segment
   * until moved to the next, as the WAL reader gives the compressed bytes of each value to the
   * value decompression stream.
   */
  private static final class SegmentedInputStream extends InputStream {

    private final byte[] data;
    private final int[] ends;
    private int segment;
    private int pos;

    SegmentedInputStream(byte[] data, int[] ends) {
      this.data = data;
      this.ends = ends;
    }

    /** Moves to the start of the next segment. */
    void next() {
      if (segment < ends.length) {
        pos = ends[segment];
        segment++;
      }
    }

    private int limit() {
      return segment < ends.length ? ends[segment] : data.length;
    }

    @Override
    public int read() {
      return pos < limit() ? data[pos++] & 0xFF : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (len == 0) {
        return 0;
      }
      int n = Math.min(len, limit() - pos);
      if (n <= 0) {
        return -1;
      }
      System.arraycopy(data, pos, b, off, n);
      pos += n;
      return n;
    }

    @Override
    public int available() {
      return Math.max(0, limit() - pos);
    }
  }
}
