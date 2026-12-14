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
package org.apache.hadoop.hbase.io.compress.conformance;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdDictTrainer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.conformance.Report.Outcome;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * How the Java Zstandard codec reads and writes, next to Hadoop's native ZStandardCodec, on inputs
 * chosen to test the detection of the two formats and the edges of the frame format: concatenated,
 * skippable and empty frames, empty and truncated input, trailing bytes, checksums, dictionaries,
 * and block format data, including a block whose length field resembles the frame magic number.
 * <p>
 * Each probe states what the Java codec must do and what Hadoop's codec was observed to do; the
 * Java expectations are checked everywhere, Hadoop's where its native library is loaded, so a
 * change in either is noticed. Where they differ, the probe says why. The writer tests record and
 * check how Hadoop's codec frames its output, the facts the Java codec's frame writer and reader
 * are built on, and compare the Java codec's frame writer with it.
 */
@Tag(MediumTests.TAG)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestZstdHadoopCompatibility {

  /** The largest window the Java decoder accepts, as the reference decoder by default. */
  static final long MAX_WINDOW = 1L << 27;

  /** The empty frame both codecs write for a stream with no data. */
  private static final byte[] EMPTY_FRAME =
    { 0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x20, 0x00, 0x01, 0, 0 };

  /** What a reader did with a probe. */
  enum Result {
    /** Decompressed to the expected bytes. */
    OK,
    /** Failed with an exception. */
    ERROR
  }

  /** One input, the bytes it holds, and what each reader must do with it. */
  static final class Probe {
    final String name;
    final byte[] input;
    final byte[] expected;
    final Result java;
    final Result hadoop;
    final String note;

    Probe(String name, byte[] input, byte[] expected, Result java, Result hadoop, String note) {
      this.name = name;
      this.input = input;
      this.expected = expected;
      this.java = java;
      this.hadoop = hadoop;
      this.note = note;
    }
  }

  private Report report;

  @BeforeAll
  public void setUp() {
    String tierProblem = Environment.tierProblem();
    assertNull(tierProblem, tierProblem);
    report = new Report("6-ZSTD-HADOOP", "Zstandard: Java codec and Hadoop's ZStandardCodec");
    report.preamble("Probes of format detection and of the edges of the Zstandard frame format,"
      + " read with the Java codec (java, writing the block framing, its default, and"
      + " java-frame, configured to write frames; both read either format) and with Hadoop's native ZStandardCodec (hadoop)."
      + " Each row passes when the reader does what the probe expects: ok, decompressing to the"
      + " expected bytes, or error. Rows for hadoop need the Hadoop native library.");
  }

  @AfterAll
  public void tearDown() {
    if (report == null) {
      // the run was refused
      return;
    }
    Algo.ZSTD.getAlgorithm().reload(new Configuration());
    report.write();
    String tierProblem = Environment.loadedTierProblem();
    assertNull(tierProblem, tierProblem);
  }

  private static byte[] data(int n) {
    return Arrays.copyOf(Corpus.get("mixed-1000000").getData(), n);
  }

  private static CompressionCodec codec(String id) {
    CodecSpec spec = Codecs.get(Algo.ZSTD, id);
    return spec.newCodec(spec.conf(Surface.STREAM, false));
  }

  private static CompressionCodec hadoop(int level) {
    CodecSpec spec = Codecs.get(Algo.ZSTD, "hadoop");
    Configuration conf = spec.conf(Surface.STREAM, true);
    conf.setInt("io.compression.codec.zstd.level", level);
    return spec.newCodec(conf);
  }

  /** A block of the given length holding one chunk. */
  private static byte[] blockLength(int length, byte[] chunk) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(baos);
    out.writeInt(length);
    out.writeInt(chunk.length);
    out.write(chunk);
    out.flush();
    return baos.toByteArray();
  }

  private static byte[] compress(CompressionCodec codec, byte[] data) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (CompressionOutputStream out = codec.createOutputStream(baos, codec.createCompressor())) {
      out.write(data);
    }
    return baos.toByteArray();
  }

  private static List<Probe> probes;

  /** The probes, built once. */
  static synchronized List<Probe> probes() throws IOException {
    if (probes == null) {
      probes = buildProbes();
    }
    return probes;
  }

  private static List<Probe> buildProbes() throws IOException {
    Result ok = Result.OK;
    Result err = Result.ERROR;
    byte[] a = data(5000);
    byte[] b = Arrays.copyOf(Corpus.get("text-hbase-default").getData(), 7000);
    byte[] ab = ZstdFrames.concat(a, b);
    byte[] fa = Zstd.compress(a, 3);
    byte[] fb = Zstd.compress(b, 3);
    byte[] empty = Zstd.compress(new byte[0], 3);
    byte[] skip = ZstdFrames.skippable("skippable content".getBytes(StandardCharsets.US_ASCII));
    byte[] skipF = ZstdFrames.skippable(new byte[3]);
    ZstdFrames.putIntLE(skipF, 0, 0x184D2A5F);
    List<Probe> list = new ArrayList<>();
    list.add(new Probe("one-frame", fa, a, ok, ok, null));
    list.add(new Probe("concatenated", ZstdFrames.concat(fa, fb), ab, ok, ok, null));
    list.add(new Probe("concatenated-many",
      ZstdFrames.concat(fa, fb, fa, fb, fa, fb, fa, fb, fa, fb, fa, fb, fa, fb),
      ZstdFrames.concat(ab, ab, ab, ab, ab, ab, ab), ok, ok, null));
    list.add(new Probe("skippable-first", ZstdFrames.concat(skip, fa), a, ok, ok, null));
    list.add(new Probe("skippable-between", ZstdFrames.concat(fa, skip, fb), ab, ok, ok, null));
    list.add(new Probe("skippable-last", ZstdFrames.concat(fa, skip), a, ok, ok, null));
    list.add(new Probe("skippable-only", skip, new byte[0], ok, ok, null));
    list.add(new Probe("skippable-empty-content",
      ZstdFrames.concat(ZstdFrames.skippable(new byte[0]), fa), a, ok, ok, null));
    list.add(new Probe("skippable-magic-5F", ZstdFrames.concat(skipF, fa), a, ok, ok, null));
    list.add(new Probe("empty-input", new byte[0], new byte[0], ok, err,
      "Hadoop's decompressor stream fails on input that ends before any frame; the Java codec"
        + " returns no data, as the block format readers do for empty input"));
    list.add(new Probe("empty-frame", empty, new byte[0], ok, ok, null));
    list.add(new Probe("empty-frame-then-frame", ZstdFrames.concat(empty, fa), a, ok, ok, null));
    list.add(new Probe("truncated-frame", Arrays.copyOf(fa, fa.length - 5), a, err, err, null));
    list.add(new Probe("truncated-magic", new byte[] { 0x28, (byte) 0xB5, 0x2F }, new byte[0], err,
      err, null));
    list.add(new Probe("magic-only", Arrays.copyOf(fa, 4), new byte[0], err, err, null));
    list.add(new Probe("trailing-garbage", ZstdFrames.concat(fa, new byte[] { 1, 2, 3 }), a, err,
      err, null));
    list.add(new Probe("trailing-zero-int", ZstdFrames.concat(fa, new byte[4]), a, err, err, null));
    try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
      ctx.setLevel(3);
      ctx.setChecksum(true);
      byte[] fc = ctx.compress(a);
      list.add(new Probe("checksum", fc, a, ok, ok, null));
      byte[] bad = fc.clone();
      bad[bad.length - 1] ^= 1;
      list.add(new Probe("bad-checksum", bad, a, err, err, null));
    }
    try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
      ctx.setLevel(3);
      ctx.setContentSize(false);
      list.add(new Probe("no-content-size", ctx.compress(a), a, ok, ok, null));
    }
    ZstdDictTrainer trainer = new ZstdDictTrainer(1 << 20, 8 * 1024);
    byte[] text = Corpus.get("text-hbase-default").getData();
    for (int off = 0; off + 1000 <= text.length; off += 500) {
      trainer.addSample(Arrays.copyOfRange(text, off, off + 1000));
    }
    list.add(new Probe("dictionary-frame", Zstd.compressUsingDict(b, trainer.trainSamples(), 3), b,
      err, err, "Neither codec uses dictionaries; zstd-jni writes such frames when"
        + " hbase.io.compress.zstd.dictionary is set"));
    // Block format data
    String blockNote = "Block format data, as the zstd-jni codec and the Java codec writing the"
      + " block framing write it; only the Java codec reads both formats";
    list.add(new Probe("block-stream", compress(codec("java"), a), a, ok, err, blockNote));
    byte[] magicLike = data(0x0028B52F);
    list.add(new Probe("block-length-resembling-magic", compress(codec("java"), magicLike),
      magicLike, ok, err, blockNote + "; the length 0x0028B52F starts with 00 28 B5 2F"));
    list.add(new Probe("block-empty", new byte[4], new byte[0], ok, err,
      blockNote + "; a block of length zero ends the data"));
    list.add(new Probe("block-zero-length-chunk", zeroLengthChunk(a.length, fa), a, ok, err,
      blockNote + "; a chunk of length zero is skipped"));
    list.add(new Probe("block-length-at-limit", blockLength(1 << 29, fa), a, err, err,
      "A block length of 2^29 or more is refused, which is what makes detection exact"));
    list.add(new Probe("block-length-near-magic", blockLength(0x28B52FFC, fa), a, err, err,
      "Neither format: a block length larger than the limit, one less than the frame magic"));
    return list;
  }

  private static byte[] zeroLengthChunk(int length, byte[] chunk) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(baos);
    out.writeInt(length);
    out.writeInt(0);
    out.writeInt(chunk.length);
    out.write(chunk);
    out.flush();
    return baos.toByteArray();
  }

  /** Reads a probe; returns the result, and what happened. */
  private static Object[] read(CompressionCodec codec, Probe p) {
    Decompressor d = codec.createDecompressor();
    try (
      CompressionInputStream in = codec.createInputStream(new ByteArrayInputStream(p.input), d)) {
      byte[] out = Surface.readAll(in);
      if (Arrays.equals(p.expected, out)) {
        return new Object[] { Result.OK, "ok, " + out.length + " bytes" };
      }
      return new Object[] { null, "decompressed to different bytes, " + out.length };
    } catch (Throwable t) {
      return new Object[] { Result.ERROR, "error, " + Matrix.describe(t) };
    } finally {
      d.end();
    }
  }

  private List<String> check(String readerId, CompressionCodec codec, boolean java)
    throws IOException {
    List<String> failures = new ArrayList<>();
    for (Probe p : probes()) {
      Object[] r = read(codec, p);
      Result want = java ? p.java : p.hadoop;
      boolean pass = r[0] == want;
      String detail = r[1] + (pass ? "" : "; expected " + want.name().toLowerCase(Locale.ROOT))
        + (p.note == null ? "" : ". " + p.note);
      report.add("probe/" + p.name, "ZSTD/" + readerId, "STREAM_PROBE", 1, p.input.length,
        pass ? Outcome.PASS : Outcome.FAIL, detail);
      if (!pass) {
        failures.add(readerId + " " + p.name + ": " + detail);
      }
    }
    return failures;
  }

  @Test
  public void testJavaReaders() throws IOException {
    List<String> failures = new ArrayList<>();
    failures.addAll(check("java", codec("java"), true));
    failures.addAll(check("java-frame", codec("java-frame"), true));
    assertTrue(failures.isEmpty(), String.join("\n", failures));
  }

  @Test
  public void testHadoopReader() throws IOException {
    assumeTrue(Environment.hadoopZstdLoaded(), "Hadoop native Zstandard is not loaded");
    List<String> failures = check("hadoop", codec("hadoop"), false);
    assertTrue(failures.isEmpty(), String.join("\n", failures));
  }

  /** An empty stream: both codecs write the same single empty frame. */
  @Test
  public void testEmptyStream() throws IOException {
    assertArrayEquals(EMPTY_FRAME, compress(codec("java-frame"), new byte[0]));
    if (Environment.hadoopZstdLoaded()) {
      assertArrayEquals(EMPTY_FRAME, compress(codec("hadoop"), new byte[0]));
      report.note("An empty stream is the same 9 byte empty frame from Hadoop's codec and from"
        + " the Java codec writing frames.");
    }
  }

  /**
   * Finish, reset and flush: each finish ends a frame, a finish with no data since the reset writes
   * an empty frame, flush writes nothing, and writing after a finish fails until the stream is
   * reset. Checked for the Java codec writing frames, and for Hadoop's codec where it loads.
   */
  @Test
  public void testFinishResetFlush() throws IOException {
    List<String> ids = new ArrayList<>(Arrays.asList("java-frame"));
    if (Environment.hadoopZstdLoaded()) {
      ids.add("hadoop");
    }
    for (String id : ids) {
      CompressionCodec c = codec(id);
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      CompressionOutputStream out = c.createOutputStream(baos, c.createCompressor());
      out.write(data(1000));
      out.flush();
      assertEquals(0, baos.size(), id + ": flush writes nothing");
      out.finish();
      assertThrows(IOException.class, () -> out.write(data(10)), id + ": write after finish");
      out.resetState();
      out.write(data(2000));
      out.finish();
      out.resetState();
      out.finish();
      out.close();
      byte[] written = baos.toByteArray();
      assertEquals(3, ZstdFrames.frameCount(written), id + ": " + ZstdFrames.describe(written));
      byte[] expected = ZstdFrames.concat(data(1000), data(2000));
      for (String reader : ids) {
        byte[] back =
          Surface.readAll(codec(reader).createInputStream(new ByteArrayInputStream(written),
            codec(reader).createDecompressor()));
        assertArrayEquals(expected, back, id + " written, " + reader + " read");
      }
      report.note(id + ": write, flush, finish, reset, write, finish, reset, finish wrote "
        + ZstdFrames.describe(written));
    }
  }

  /**
   * One frame per value through Compression.Algorithm, as WAL value compression and the HFile block
   * writer use the codec: the stream is flushed after each value, which finishes it.
   */
  @Test
  public void testFramePerValue() throws IOException {
    List<String> ids = new ArrayList<>(Arrays.asList("java-frame"));
    if (Environment.hadoopZstdLoaded()) {
      ids.add("hadoop");
    }
    int[] values = { 100, 0, 5000, 300_000 };
    for (String id : ids) {
      CodecSpec spec = Codecs.get(Algo.ZSTD, id);
      Compression.Algorithm algorithm =
        GoldenVectors.reload(spec, spec.conf(Surface.WAL_VALUE, true));
      Compressor c = algorithm.getCompressor();
      try {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        OutputStream out = algorithm.createCompressionStream(baos, c, 64 * 1024);
        StringBuilder sb = new StringBuilder();
        for (int n : values) {
          out.write(data(n));
          out.flush();
          byte[] v = baos.toByteArray();
          baos.reset();
          sb.append(n).append(" bytes: ").append(ZstdFrames.describe(v)).append("; ");
          if (n == 0) {
            assertArrayEquals(EMPTY_FRAME, v, id + ": empty value");
          }
          assertEquals(1, ZstdFrames.frameCount(v), id + ": frames for a value of " + n + " bytes");
          if (id.equals("java-frame") && n > 0) {
            // With its content size when the value fits the buffer, written in chunks without
            // when it does not
            long contentSize = ZstdFrames.parse(v).get(0).contentSize;
            assertEquals(n <= Corpus.DEFAULT_BUFFER ? n : -1, contentSize,
              id + ": content size for a value of " + n + " bytes");
          }
        }
        out.close();
        report.note(id + ": one value per flush through Compression.Algorithm: " + sb);
      } finally {
        algorithm.returnCompressor(c);
        algorithm.reload(new Configuration());
      }
    }
  }

  /**
   * The windows Hadoop's codec declares at each level, writing a stream whose size it does not
   * know: all within what the Java decoder accepts, and read by it.
   */
  @Test
  public void testHadoopWindows() throws IOException {
    assumeTrue(Environment.hadoopZstdLoaded(), "Hadoop native Zstandard is not loaded");
    byte[] big = data(1_000_000);
    CompressionCodec java = codec("java");
    StringBuilder sb = new StringBuilder();
    for (int level : new int[] { -5, 1, 3, 9, 19, 20, 22 }) {
      byte[] c = compress(hadoop(level), big);
      List<ZstdFrames.Frame> frames = ZstdFrames.parse(c);
      assertEquals(1, frames.size(), "level " + level);
      ZstdFrames.Frame f = frames.get(0);
      assertEquals(-1, f.contentSize, "level " + level + ": no content size");
      assertTrue(!f.checksum, "level " + level + ": no checksum");
      assertTrue(f.windowSize <= MAX_WINDOW, "level " + level + ": window " + f.windowSize);
      byte[] back = Surface
        .readAll(java.createInputStream(new ByteArrayInputStream(c), java.createDecompressor()));
      assertArrayEquals(big, back, "level " + level);
      sb.append("level ").append(level).append(": window ").append(f.windowSize).append("; ");
    }
    report.note("Hadoop's codec writes one frame per stream, without content size or checksum;"
      + " windows for a 1 MB stream: " + sb);
  }
}
