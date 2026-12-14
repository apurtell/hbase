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

import java.nio.file.Path;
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
 * Reads every committed golden vector with the Java codec of its algorithm: stream vectors through
 * the codec's stream, HFiles through the HFile reader, with and without ByteBuff decompression, and
 * WAL files through the WAL reader. The vectors were written by today's codecs, so this checks the
 * Java codecs against existing output even where the existing codec cannot run here. BROTLI has no
 * Java codec yet; its vectors are read with Brotli4j, and are skipped where it does not load.
 */
@Tag(MediumTests.TAG)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestGoldenVectors {

  /**
   * The most the committed vectors of every set may take together, in bytes: the main set, the
   * vectors written by hadoop-lzo, and those written by Hadoop's native Zstandard codec.
   */
  static final long MAX_TOTAL = 1_900_000;

  private Report report;
  private List<Vector> vectors;

  @BeforeAll
  public void setUp() {
    String tierProblem = Environment.tierProblem();
    assertNull(tierProblem, tierProblem);
    report = new Report("6-GOLDEN", "Golden vectors");
    vectors = GoldenVectors.committed();
    report.preamble("Committed vectors written by today's codecs, read with the Java codec of"
      + " their algorithm. Each row covers the vectors of one producer and one kind; see"
      + " conformance/golden/manifest.tsv in the test resources for each vector's parameters.");
  }

  @AfterAll
  public void tearDown() {
    if (report == null) {
      // the run was refused
      return;
    }
    for (Algo a : Algo.values()) {
      a.getAlgorithm().reload(new Configuration());
    }
    report.write();
  }

  /** The bytes the committed vectors of every set take together. See {@link #MAX_TOTAL}. */
  static long committedTotal() {
    long total = 0;
    for (List<Vector> set : Arrays.asList(GoldenVectors.committed(),
      GoldenVectors.committed(GoldenVectors.HADOOP_LZO_MANIFEST), HadoopZstdGolden.committed())) {
      for (Vector v : set) {
        total += v.length;
      }
    }
    return total;
  }

  static Path scratch() {
    return Fixtures.reportDir().resolve("scratch");
  }

  /**
   * The reader of the algorithm's golden vectors: its first codec, which is its Java codec where it
   * has one. BROTLI has no Java codec yet, so its vectors are read with its existing codec, where
   * Brotli4j's native library loads.
   */
  static CodecSpec java(Algo algo) {
    return Codecs.of(algo).get(0);
  }

  /**
   * Checks one vector's bytes against the manifest, then reads it with the given reader. Returns
   * null if the vector matches its manifest row and reads back to its plain content, else why not.
   */
  static String verify(Vector v, byte[] bytes, CodecSpec reader) {
    return verify(GoldenVectors.plan(v), v, bytes, reader);
  }

  /** As {@link #verify(Vector, byte[], CodecSpec)}, for a vector produced from the given plan. */
  static String verify(Plan p, Vector v, byte[] bytes, CodecSpec reader) {
    if (bytes == null) {
      return "missing file";
    }
    if (bytes.length != v.length || !Corpus.sha256(bytes).equals(v.sha256)) {
      return "file differs from its manifest row";
    }
    return read(p, v, bytes, reader);
  }

  /** Reads a vector with the given reader, returning null if it reads back to its content. */
  static String read(Vector v, byte[] bytes, CodecSpec reader) {
    return read(GoldenVectors.plan(v), v, bytes, reader);
  }

  /** As {@link #read(Vector, byte[], CodecSpec)}, for a vector produced from the given plan. */
  static String read(Plan p, Vector v, byte[] bytes, CodecSpec reader) {
    byte[] plain = GoldenVectors.plain(p);
    if (plain.length != v.plainLength || !Corpus.sha256(plain).equals(v.plainSha256)) {
      return "regenerated plain content differs from the manifest";
    }
    try {
      switch (p.kind) {
        case STREAM: {
          List<String> failures = new ArrayList<>();
          List<Surface> surfaces = new ArrayList<>();
          surfaces.add(Surface.STREAM);
          if (p.surface != Surface.STREAM) {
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
            List<ExtendedCell> cells = GoldenVectors.readHFile(bytes, reader, byteBuff, scratch());
            if (!Arrays.equals(plain, GoldenVectors.serialize(cells))) {
              return "cells read differ (ByteBuff decompression " + byteBuff + ")";
            }
          }
          return null;
        }
        default: {
          List<WAL.Entry> entries = GoldenVectors.readWal(bytes, reader, scratch());
          return GoldenVectors.compareWal(GoldenVectors.walEntries(p), entries);
        }
      }
    } catch (Throwable t) {
      return Matrix.describe(t);
    }
  }

  @Test
  public void testVectorsPresentAndSmall() {
    assertFalse(vectors.isEmpty(), "No committed golden vectors");
    long total = 0;
    for (Vector v : vectors) {
      total += v.length;
    }
    long all = committedTotal();
    report.note("Committed golden vectors: " + vectors.size() + " files, " + total
      + " bytes; with the other sets, " + all + " bytes.");
    assertTrue(all <= MAX_TOTAL, "Golden vectors take " + all + " bytes");
    List<String> missing = new ArrayList<>();
    for (Plan p : GoldenVectors.plans()) {
      boolean found = false;
      for (Vector v : vectors) {
        found |= v.path.equals(p.path());
      }
      if (!found) {
        missing.add(p.path());
      }
    }
    if (!missing.isEmpty()) {
      report.note("Planned vectors not committed (their producer was not available when the"
        + " vectors were generated): " + String.join(", ", missing) + ".");
    }
  }

  private void readAll(Kind kind) {
    Map<String, List<String>> failures = new LinkedHashMap<>();
    Map<String, Integer> counts = new LinkedHashMap<>();
    Map<String, Long> bytes = new LinkedHashMap<>();
    Map<String, String> skipped = new LinkedHashMap<>();
    for (Vector v : vectors) {
      Plan p = GoldenVectors.plan(v);
      if (p.kind != kind) {
        continue;
      }
      String key = p.algo + "\t" + p.producer.getId();
      counts.merge(key, 1, Integer::sum);
      bytes.merge(key, (long) v.plainLength, Long::sum);
      CodecSpec reader = java(p.algo);
      String unavailable = reader.unavailableReason();
      if (unavailable != null) {
        skipped.put(key, "reader: " + unavailable);
        continue;
      }
      String f = verify(v, GoldenVectors.bytes(v), reader);
      failures.computeIfAbsent(key, k -> new ArrayList<>());
      if (f != null) {
        failures.get(key).add(v.path + ": " + f);
      }
    }
    List<String> all = new ArrayList<>();
    for (Map.Entry<String, List<String>> e : failures.entrySet()) {
      String[] k = e.getKey().split("\t");
      List<String> f = e.getValue();
      report.add(k[0] + "/" + k[1], k[0] + "/" + java(Algo.valueOf(k[0])).getId(), "GOLDEN_" + kind,
        counts.get(e.getKey()), bytes.get(e.getKey()), f.isEmpty() ? Outcome.PASS : Outcome.FAIL,
        String.join("; ", f));
      all.addAll(f);
    }
    for (Map.Entry<String, String> e : skipped.entrySet()) {
      String[] k = e.getKey().split("\t");
      report.add(k[0] + "/" + k[1], k[0] + "/" + java(Algo.valueOf(k[0])).getId(), "GOLDEN_" + kind,
        counts.get(e.getKey()), bytes.get(e.getKey()), Outcome.SKIPPED, e.getValue());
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
}
