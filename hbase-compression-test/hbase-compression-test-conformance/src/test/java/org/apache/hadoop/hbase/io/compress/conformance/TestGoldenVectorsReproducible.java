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

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Plan;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Vector;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks that the golden vectors are reproducible: every committed vector whose producer is
 * available here is produced again.
 * <ul>
 * <li>A vector of a pure Java producer, such as the earlier aircompressor codecs or Hadoop's pure
 * Java bzip2, must be byte for byte the committed file, on any platform.</li>
 * <li>The output of a producer backed by native code, such as snappy-java, lz4-java, zstd-jni or
 * Hadoop's native bzip2, may legitimately differ from one platform or native library version to
 * another. It must decode, with the Java codec of its algorithm, to the vector's plain content. A
 * difference in its bytes is reported, not failed: {@link TestGoldenVectors} already checks that
 * the Java codec reads the committed bytes. {@link TestHadoopZstdGolden} applies the same rule to
 * the vectors of Hadoop's native ZStandardCodec.</li>
 * </ul>
 * Vectors whose producer is not available, such as those of Hadoop's native bzip2 without
 * libhadoop, are counted and reported as not checked.
 */
@Tag(MediumTests.TAG)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestGoldenVectorsReproducible {

  private static final Logger LOG = LoggerFactory.getLogger(TestGoldenVectorsReproducible.class);

  private Report report;

  @BeforeAll
  public void setUp() {
    String tierProblem = Environment.tierProblem();
    assertNull(tierProblem, tierProblem);
    report = new Report("7-GOLDEN-REPRODUCIBLE", "Golden vector reproducibility");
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

  @Test
  public void testReproducible() throws IOException {
    List<String> failed = new ArrayList<>();
    List<String> differ = new ArrayList<>();
    List<String> unchecked = new ArrayList<>();
    int identical = 0;
    for (Vector v : GoldenVectors.committed()) {
      Plan p = GoldenVectors.plan(v);
      String unavailable = p.producer.unavailableReason();
      if (unavailable != null) {
        unchecked.add(v.path);
        continue;
      }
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
      String decode = TestGoldenVectors.read(v, again, TestGoldenVectors.java(p.algo));
      if (decode != null) {
        failed.add(what + ": today's output does not decode with the Java codec: " + decode);
      } else {
        differ.add(what);
      }
    }
    String summary = "Reproduced " + identical + " golden vectors byte for byte. " + differ.size()
      + " vectors of producers backed by native code differ from the committed bytes on this"
      + " platform and decode correctly with the Java codec"
      + (differ.isEmpty() ? "" : ": " + differ) + ". " + unchecked.size()
      + " not checked, producer unavailable" + (unchecked.isEmpty() ? "" : ": " + unchecked) + ".";
    report.note(summary);
    for (String f : failed) {
      report.note("FAIL: " + f);
    }
    LOG.info(summary);
    assertTrue(failed.isEmpty(), "Not reproduced: " + String.join("; ", failed));
  }
}
