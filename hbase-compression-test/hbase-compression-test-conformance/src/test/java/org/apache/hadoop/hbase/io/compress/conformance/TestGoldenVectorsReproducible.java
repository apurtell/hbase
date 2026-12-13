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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Plan;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Vector;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks that the golden vectors are reproducible: every committed vector whose producer is
 * available here is produced again and must be byte for byte the committed file. Vectors whose
 * producer is not available, such as those of Hadoop's native bzip2 without libhadoop, are counted
 * and logged as not checked.
 */
@Tag(MediumTests.TAG)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestGoldenVectorsReproducible {

  private static final Logger LOG = LoggerFactory.getLogger(TestGoldenVectorsReproducible.class);

  @AfterAll
  public void tearDown() {
    for (Algo a : Algo.values()) {
      a.getAlgorithm().reload(new Configuration());
    }
  }

  @Test
  public void testReproducible() throws IOException {
    List<String> differ = new ArrayList<>();
    List<String> unchecked = new ArrayList<>();
    int checked = 0;
    for (Vector v : GoldenVectors.committed()) {
      Plan p = GoldenVectors.plan(v);
      String unavailable = p.producer.unavailableReason();
      if (unavailable != null) {
        unchecked.add(v.path);
        continue;
      }
      byte[] again = GoldenVectors.produce(p, TestGoldenVectors.scratch());
      checked++;
      if (!Corpus.sha256(again).equals(v.sha256)) {
        differ.add(v.path + " (" + again.length + " bytes, committed " + v.length + ")");
      }
    }
    LOG.info("Reproduced {} golden vectors; {} not checked, producer unavailable: {}", checked,
      unchecked.size(), unchecked);
    assertTrue(differ.isEmpty(), "Not reproduced: " + String.join(", ", differ));
  }
}
