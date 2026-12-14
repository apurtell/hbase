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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.ExtendedCell;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Kind;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Plan;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Vector;
import org.apache.hadoop.hbase.io.compress.conformance.Report.Outcome;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.apache.hadoop.hbase.wal.WAL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Reads the golden vectors of Hadoop's native ZStandardCodec, see {@link HadoopZstdGolden}, with
 * the Java Zstandard codec in both of its write settings, which read the same: codec stream vectors
 * through the codec streams and through the HFile block contexts, with stream and with ByteBuff
 * decompression; HFile vectors through the HFile reader, with ByteBuff decompression off and on;
 * the WAL vector through the WAL reader. Where Hadoop's native Zstandard is loaded, also produces
 * the vectors again: as for the other golden vectors of producers backed by native code, see
 * {@link TestGoldenVectorsReproducible}, today's output must decode with the Java codec to the
 * vector's plain content, and a difference in its bytes is reported, not failed.
 */
@Tag(MediumTests.TAG)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestHadoopZstdGolden {

  /** The surfaces codec stream vectors are read on. */
  static final List<Surface> STREAM_SURFACES =
    Arrays.asList(Surface.STREAM, Surface.STREAM_PIECEWISE, Surface.HFILE_BLOCK,
      Surface.HFILE_BLOCK_BYTEBUFF, Surface.HFILE_BLOCK_BYTEBUFF_MULTI);

  private Report report;
  private List<Vector> vectors;
  private List<CodecSpec> readers;

  @BeforeAll
  public void setUp() {
    String tierProblem = Environment.tierProblem();
    assertNull(tierProblem, tierProblem);
    report = new Report("6-GOLDEN-HADOOP-ZSTD", "Golden vectors of Hadoop's ZStandardCodec");
    vectors = HadoopZstdGolden.committed();
    readers = new ArrayList<>(
      Arrays.asList(Codecs.get(Algo.ZSTD, "java"), Codecs.get(Algo.ZSTD, "java-frame")));
    CodecSpec zstdJni = Codecs.get(Algo.ZSTD, "zstd-jni");
    if (zstdJni.unavailableReason() == null) {
      readers.add(zstdJni);
    }
    report.preamble("Committed vectors written by Hadoop's native ZStandardCodec, which writes"
      + " plain Zstandard frames, read with the Java Zstandard codec writing the block framing, its"
      + " default (java), and configured to write frames (java-frame), and with the zstd-jni codec"
      + " (zstd-jni) where its native library loads; all read either format. See"
      + " conformance/golden/hadoop-zstd/manifest.tsv in the test resources for each vector.");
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

  @Test
  public void testVectorsPresent() {
    assertFalse(vectors.isEmpty(), "No committed Hadoop Zstandard golden vectors");
    List<String> missing = new ArrayList<>();
    for (Plan p : HadoopZstdGolden.plans()) {
      boolean found = false;
      for (Vector v : vectors) {
        found |= v.path.equals(HadoopZstdGolden.path(p));
      }
      if (!found) {
        missing.add(HadoopZstdGolden.path(p));
      }
    }
    long total = 0;
    for (Vector v : vectors) {
      total += v.length;
    }
    report.note("Committed Hadoop Zstandard golden vectors: " + vectors.size() + " files, " + total
      + " bytes.");
    assertTrue(missing.isEmpty(), "Planned vectors not committed: " + missing);
  }

  /**
   * Checks one vector's bytes against the manifest, then reads it with a reader. Returns null if
   * the vector matches its manifest row and reads back to its content, else why not.
   */
  private static String verify(Vector v, byte[] bytes, CodecSpec reader) {
    if (bytes == null) {
      return "missing file";
    }
    if (bytes.length != v.length || !Corpus.sha256(bytes).equals(v.sha256)) {
      return "file differs from its manifest row";
    }
    return read(v, bytes, reader);
  }

  /** Reads a vector with a reader; returns null if it reads back to its content, else why not. */
  private static String read(Vector v, byte[] bytes, CodecSpec reader) {
    Plan p = HadoopZstdGolden.plan(v);
    byte[] plain = GoldenVectors.plain(p);
    if (plain.length != v.plainLength || !Corpus.sha256(plain).equals(v.plainSha256)) {
      return "regenerated plain content differs from the manifest";
    }
    try {
      switch (p.kind) {
        case STREAM: {
          List<String> failures = new ArrayList<>();
          List<Surface> surfaces = new ArrayList<>(STREAM_SURFACES);
          if (!surfaces.contains(p.surface)) {
            surfaces.add(p.surface);
          }
          for (Surface s : surfaces) {
            String f = Matrix.readOne(s, new Surface.Pass(reader, s, false), Corpus.get(p.item),
              new byte[][] { bytes });
            if (f != null) {
              failures.add(s + ": " + f);
            }
          }
          return failures.isEmpty() ? null : String.join("; ", failures);
        }
        case HFILE: {
          for (boolean byteBuff : new boolean[] { false, true }) {
            List<ExtendedCell> cells =
              GoldenVectors.readHFile(bytes, reader, byteBuff, TestGoldenVectors.scratch());
            if (!Arrays.equals(plain, GoldenVectors.serialize(cells))) {
              return "cells read differ (ByteBuff decompression " + byteBuff + ")";
            }
          }
          return null;
        }
        default: {
          List<WAL.Entry> entries =
            GoldenVectors.readWal(bytes, reader, TestGoldenVectors.scratch());
          return GoldenVectors.compareWal(GoldenVectors.walEntries(p), entries);
        }
      }
    } catch (Throwable t) {
      return Matrix.describe(t);
    }
  }

  private void readAll(Kind kind) {
    List<String> all = new ArrayList<>();
    for (CodecSpec reader : readers) {
      Map<String, List<String>> failures = new LinkedHashMap<>();
      Map<String, Integer> counts = new LinkedHashMap<>();
      Map<String, Long> bytes = new LinkedHashMap<>();
      for (Vector v : vectors) {
        Plan p = HadoopZstdGolden.plan(v);
        if (p.kind != kind) {
          continue;
        }
        String w = p.producer.getId();
        counts.merge(w, 1, Integer::sum);
        bytes.merge(w, (long) v.plainLength, Long::sum);
        failures.computeIfAbsent(w, k -> new ArrayList<>());
        String f = verify(v, HadoopZstdGolden.bytes(v), reader);
        if (f != null) {
          failures.get(w).add(v.path + ": " + f);
        }
      }
      for (Map.Entry<String, List<String>> e : failures.entrySet()) {
        List<String> f = e.getValue();
        report.add("ZSTD/" + e.getKey(), "ZSTD/" + reader.getId(), "GOLDEN_" + kind,
          counts.get(e.getKey()), bytes.get(e.getKey()), f.isEmpty() ? Outcome.PASS : Outcome.FAIL,
          String.join("; ", f));
        for (String s : f) {
          all.add(reader.getId() + ": " + s);
        }
      }
    }
    assertTrue(all.isEmpty(), String.join("\n", all));
  }

  @Test
  public void testStreamVectors() {
    readAll(Kind.STREAM);
  }

  @Test
  public void testHFileVectors() {
    readAll(Kind.HFILE);
  }

  @Test
  public void testWalVectors() {
    readAll(Kind.WAL);
  }

  /**
   * Where Hadoop's native Zstandard is loaded, produces the vectors again. Hadoop's codec is backed
   * by native code, whose output may legitimately differ from one platform or libzstd version to
   * another, so the golden vector rule for such producers applies: today's output must decode with
   * the Java codec to the vector's plain content, and a difference in bytes is reported, not
   * failed. The other tests of this class read the committed bytes with the Java codec.
   */
  @Test
  public void testReproducible() throws IOException {
    if (!Environment.hadoopZstdLoaded()) {
      report.note("Hadoop Zstandard golden vectors not reproduced: Hadoop native Zstandard is not"
        + " loaded.");
      return;
    }
    List<String> failed = new ArrayList<>();
    List<String> differ = new ArrayList<>();
    int identical = 0;
    for (Vector v : vectors) {
      Plan p = HadoopZstdGolden.plan(v);
      byte[] again = GoldenVectors.produce(p, TestGoldenVectors.scratch());
      if (Corpus.sha256(again).equals(v.sha256)) {
        identical++;
        continue;
      }
      String what = v.path + " (" + again.length + " bytes, committed " + v.length + ")";
      if (p.producer.isPureJava()) {
        failed.add(what + ": a pure Java producer must reproduce its vector byte for byte");
        continue;
      }
      String decode = read(v, again, Codecs.get(Algo.ZSTD, "java"));
      if (decode != null) {
        failed.add(what + ": today's output does not decode with the Java codec: " + decode);
      } else {
        differ.add(what);
      }
    }
    String summary = "Hadoop Zstandard golden vectors reproduced by Hadoop's native codec byte for"
      + " byte: " + identical + " of " + vectors.size() + ". " + differ.size() + " differ from the"
      + " committed bytes on this platform and decode correctly with the Java codec"
      + (differ.isEmpty() ? "" : ": " + differ) + ".";
    report.note(summary);
    for (String f : failed) {
      report.note("FAIL: " + f);
    }
    assertTrue(failed.isEmpty(), "Not reproduced: " + String.join("; ", failed));
  }
}
