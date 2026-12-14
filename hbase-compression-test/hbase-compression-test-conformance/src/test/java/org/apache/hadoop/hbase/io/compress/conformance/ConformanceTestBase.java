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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.conformance.Report.Cell;
import org.apache.hadoop.hbase.io.compress.conformance.Report.Outcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The live matrix for one algorithm: one test per surface. Each test runs every writer against
 * every reader over the corpus on its surface, records the cells in the algorithm's section of the
 * report, and fails if any cell failed. One more test is skipped, with the reasons, when any codec
 * of the algorithm could not be loaded, so that a run without native libraries shows as skipped in
 * the test results as well as in the report.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class ConformanceTestBase {

  private static final Logger LOG = LoggerFactory.getLogger(ConformanceTestBase.class);

  private Report report;

  protected abstract Algo algo();

  /** The order of the algorithm's section in the report. */
  protected abstract int order();

  @BeforeAll
  public void setUpReport() {
    String tierProblem = Environment.tierProblem();
    assertNull(tierProblem, tierProblem);
    report = new Report(order() + "-" + algo().name(), algo().name());
    report.preamble("| codec | role | class | settings | format | library | note |");
    report.preamble("|---|---|---|---|---|---|---|");
    for (CodecSpec c : Codecs.of(algo())) {
      String settings = c.getSettings().entrySet().stream()
        .map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(", "));
      String unavailable = c.unavailableReason();
      String note = c.getNote() == null ? "" : c.getNote();
      if (unavailable != null) {
        note = (note.isEmpty() ? "" : note + ". ") + "Not loaded: " + unavailable;
      }
      if (!c.isReader()) {
        note = (note.isEmpty() ? "" : note + ". ")
          + "Writer only, on the codec stream surfaces that create compressors directly";
      }
      report.preamble("| " + c.getId() + " | " + c.getRole().name().toLowerCase() + " | "
        + c.getClassName() + " | " + settings + " | " + c.getFormat() + " | " + c.getLibrary()
        + " | " + note + " |");
    }
  }

  @AfterAll
  public void writeReport() {
    if (report == null) {
      // the run was refused
      return;
    }
    algo().getAlgorithm().reload(new Configuration());
    Path path = report.write();
    LOG.info("{}: {}; report {}", algo(), Report.counts(report.counts()), path);
    String tierProblem = Environment.loadedTierProblem();
    assertNull(tierProblem, tierProblem);
  }

  private void run(Surface surface) {
    int before = report.cells().size();
    long start = System.nanoTime();
    Matrix.run(algo(), surface, report);
    List<Cell> cells = report.cells();
    List<Cell> mine = new ArrayList<>(cells.subList(before, cells.size()));
    LOG.info("{} {}: {} cells in {} ms", algo(), surface, mine.size(),
      (System.nanoTime() - start) / 1_000_000);
    List<Cell> failed =
      mine.stream().filter(c -> c.getOutcome() == Outcome.FAIL).collect(Collectors.toList());
    assertTrue(failed.isEmpty(), failed.size() + " failed cells on " + surface + ":\n"
      + failed.stream().map(Cell::toString).collect(Collectors.joining("\n")));
    String nothingRan = nothingRan(surface);
    assumeTrue(nothingRan == null, nothingRan);
  }

  /**
   * Why no cell of the surface could run, because no writer or no reader of the algorithm can be
   * used here, or null if some could. Such a surface is skipped, not passed: for BROTLI, whose only
   * writers are backed by Brotli4j's native library, that is every surface where the library does
   * not load.
   */
  private String nothingRan(Surface surface) {
    if (!surface.appliesTo(algo())) {
      return null;
    }
    List<String> reasons = new ArrayList<>();
    boolean writer = false;
    boolean reader = false;
    for (CodecSpec c : Codecs.of(algo())) {
      String reason = c.unavailableReason();
      if (reason == null) {
        reason = c.limitation(surface);
      }
      if (reason != null) {
        reasons.add(c.getId() + ": " + reason);
        continue;
      }
      writer |= c.isWriter() && !(c.isStreamOnly() && surface.isAlgorithmPath());
      reader |= c.isReader();
    }
    if (writer && reader) {
      return null;
    }
    return "No " + (writer ? "reader" : "writer") + " of " + algo() + " can be used on " + surface
      + ", so its cells are skipped: " + reasons;
  }

  @Test
  public void testStream() {
    run(Surface.STREAM);
  }

  @Test
  public void testStreamPiecewise() {
    run(Surface.STREAM_PIECEWISE);
  }

  @Test
  public void testStreamBuffer64k() {
    run(Surface.STREAM_BUFFER_64K);
  }

  @Test
  public void testStreamWriter64kReader256k() {
    run(Surface.STREAM_W64K_R256K);
  }

  @Test
  public void testStreamWriter256kReader64k() {
    run(Surface.STREAM_W256K_R64K);
  }

  @Test
  public void testHFileBlock() {
    run(Surface.HFILE_BLOCK);
  }

  @Test
  public void testHFileBlockByteBuff() {
    run(Surface.HFILE_BLOCK_BYTEBUFF);
  }

  @Test
  public void testHFileBlockByteBuffSplit() {
    run(Surface.HFILE_BLOCK_BYTEBUFF_MULTI);
  }

  @Test
  public void testWalValue() {
    run(Surface.WAL_VALUE);
  }

  @Test
  public void testRpcCellBlock() {
    run(Surface.RPC_CELL_BLOCK);
  }

  /**
   * Skipped, with the reasons, when a codec of the algorithm could not be loaded, as when the
   * Hadoop native library is not on the library path.
   */
  @Test
  public void testAllCodecsLoaded() {
    List<String> missing = new ArrayList<>();
    for (CodecSpec c : Codecs.of(algo())) {
      String reason = c.unavailableReason();
      if (reason != null) {
        missing.add(c.getId() + ": " + reason);
      }
    }
    assumeTrue(missing.isEmpty(), "Codecs not loaded, their cells are skipped: " + missing);
  }

  /** The algorithm's section of the report, for subclasses that add to it. */
  protected Report report() {
    return report;
  }

  /** The counts of the algorithm's section so far, for subclasses that check them. */
  protected Map<Outcome, Integer> counts() {
    return report.counts();
  }
}
