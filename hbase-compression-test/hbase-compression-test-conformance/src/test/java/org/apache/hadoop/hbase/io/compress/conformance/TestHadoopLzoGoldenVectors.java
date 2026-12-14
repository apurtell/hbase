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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Kind;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Plan;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Vector;
import org.apache.hadoop.hbase.io.compress.conformance.Report.Outcome;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Reads the golden vectors written by hadoop-lzo, HBase's default LZO codec as of commit
 * 84030cd235a, with the Java LZO codec: stream vectors through the codec's stream, HFiles through
 * the HFile reader, with and without ByteBuff decompression, and the WAL file through the WAL
 * reader. hadoop-lzo is licensed under the GPL and is never a dependency, so this test reads only
 * the committed bytes and does not need hadoop-lzo. Their provenance is recorded in their manifest,
 * {@code conformance/golden/lzo/hadoop-lzo/manifest.tsv} in the test resources.
 */
@Tag(MediumTests.TAG)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestHadoopLzoGoldenVectors {

  private Report report;
  private List<Vector> vectors;
  private List<Plan> plans;

  @BeforeAll
  public void setUp() {
    String tierProblem = Environment.tierProblem();
    assertNull(tierProblem, tierProblem);
    report = new Report("6-GOLDEN-HADOOP-LZO", "Golden vectors written by hadoop-lzo");
    vectors = GoldenVectors.committed(GoldenVectors.HADOOP_LZO_MANIFEST);
    plans = GoldenVectors.hadoopLzoPlans();
    report.preamble("Committed vectors written by hadoop-lzo, read with the Java LZO codec. Each"
      + " row covers the vectors of one kind; see conformance/golden/lzo/hadoop-lzo/manifest.tsv"
      + " in the test resources for each vector's parameters and for the hadoop-lzo build that"
      + " wrote them.");
  }

  @AfterAll
  public void tearDown() {
    if (report == null) {
      // the run was refused
      return;
    }
    Algo.LZO.getAlgorithm().reload(new Configuration());
    report.write();
  }

  @Test
  public void testVectorsComplete() {
    assertFalse(vectors.isEmpty(), "No committed hadoop-lzo golden vectors");
    List<String> missing = new ArrayList<>();
    for (Plan p : plans) {
      boolean found = false;
      for (Vector v : vectors) {
        found |= v.path.equals(p.path());
      }
      if (!found) {
        missing.add(p.path());
      }
    }
    long total = 0;
    for (Vector v : vectors) {
      total += v.length;
    }
    for (Vector v : GoldenVectors.committed()) {
      total += v.length;
    }
    report.note("Committed hadoop-lzo golden vectors: " + vectors.size() + " files.");
    assertTrue(missing.isEmpty(), "Planned hadoop-lzo vectors not committed: " + missing);
    assertTrue(total <= TestGoldenVectors.MAX_TOTAL, "Golden vectors take " + total + " bytes");
  }

  private void readAll(Kind kind) {
    List<String> failures = new ArrayList<>();
    Map<String, Long> bytes = new LinkedHashMap<>();
    int count = 0;
    for (Vector v : vectors) {
      Plan p = GoldenVectors.plan(v, plans);
      if (p.kind != kind) {
        continue;
      }
      count++;
      bytes.merge(p.producer.getId(), (long) v.plainLength, Long::sum);
      String f =
        TestGoldenVectors.verify(p, v, GoldenVectors.bytes(v), TestGoldenVectors.java(Algo.LZO));
      if (f != null) {
        failures.add(v.path + ": " + f);
      }
    }
    assertTrue(count > 0, "No hadoop-lzo vectors of kind " + kind);
    report.add("LZO/hadoop-lzo", "LZO/java", "GOLDEN_" + kind, count,
      bytes.getOrDefault("hadoop-lzo", 0L), failures.isEmpty() ? Outcome.PASS : Outcome.FAIL,
      String.join("; ", failures));
    assertTrue(failures.isEmpty(), String.join("\n", failures));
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
