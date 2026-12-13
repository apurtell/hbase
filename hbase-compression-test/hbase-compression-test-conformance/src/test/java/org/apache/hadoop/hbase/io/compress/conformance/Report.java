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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * The results of the conformance matrix. Each test class records its results in a section, a
 * Markdown file written under {@code target/conformance} when the class finishes.
 */
public final class Report {

  /** The result of one cell of the matrix. */
  public enum Outcome {
    PASS("pass"),
    FAIL("FAIL"),
    SKIPPED("skipped"),
    EXPECTED_INCOMPATIBLE("expected-incompatible"),
    NOT_APPLICABLE("n/a");

    private final String label;

    Outcome(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }
  }

  /** One cell: a writer, a reader, a surface, the items, and the outcome. */
  public static final class Cell {
    final String writer;
    final String reader;
    final String surface;
    final int items;
    final long bytes;
    final Outcome outcome;
    final String detail;

    Cell(String writer, String reader, String surface, int items, long bytes, Outcome outcome,
      String detail) {
      this.writer = writer;
      this.reader = reader;
      this.surface = surface;
      this.items = items;
      this.bytes = bytes;
      this.outcome = outcome;
      this.detail = detail == null ? "" : detail;
    }

    public Outcome getOutcome() {
      return outcome;
    }

    @Override
    public String toString() {
      return writer + " -> " + reader + " [" + surface + "] " + outcome.label() + " " + detail;
    }
  }

  private final String name;
  private final String title;
  private final List<String> preamble = new ArrayList<>();
  private final List<Cell> cells = Collections.synchronizedList(new ArrayList<>());
  private final List<String> notes = Collections.synchronizedList(new ArrayList<>());

  /**
   * @param name  the file name of the section, which also orders the sections in the report
   * @param title the heading of the section
   */
  public Report(String name, String title) {
    this.name = name;
    this.title = title;
  }

  /** Adds a line of Markdown before the results. */
  public void preamble(String line) {
    preamble.add(line);
  }

  public void note(String note) {
    if (!notes.contains(note)) {
      notes.add(note);
    }
  }

  public Cell add(String writer, String reader, String surface, int items, long bytes,
    Outcome outcome, String detail) {
    Cell c = new Cell(writer, reader, surface, items, bytes, outcome, detail);
    cells.add(c);
    return c;
  }

  public List<Cell> cells() {
    synchronized (cells) {
      return new ArrayList<>(cells);
    }
  }

  public Map<Outcome, Integer> counts() {
    Map<Outcome, Integer> m = new EnumMap<>(Outcome.class);
    for (Outcome o : Outcome.values()) {
      m.put(o, 0);
    }
    for (Cell c : cells()) {
      m.merge(c.outcome, 1, Integer::sum);
    }
    return m;
  }

  /** The section as Markdown. */
  String section() {
    StringBuilder sb = new StringBuilder();
    sb.append("## ").append(title).append("\n\n");
    for (String line : preamble) {
      sb.append(line).append('\n');
    }
    if (!preamble.isEmpty()) {
      sb.append('\n');
    }
    Map<Outcome, Integer> counts = counts();
    sb.append("Cells: ").append(counts(counts)).append("\n\n");
    List<Cell> all = cells();
    if (!all.isEmpty()) {
      sb.append("| writer | reader | surface | items | bytes | result | detail |\n");
      sb.append("|---|---|---|---|---|---|---|\n");
      for (Cell c : all) {
        sb.append("| ").append(c.writer).append(" | ").append(c.reader).append(" | ")
          .append(c.surface).append(" | ").append(c.items).append(" | ").append(c.bytes)
          .append(" | ").append(c.outcome.label()).append(" | ").append(escape(c.detail))
          .append(" |\n");
      }
      sb.append('\n');
    }
    synchronized (notes) {
      if (!notes.isEmpty()) {
        sb.append("Notes:\n\n");
        for (String n : notes) {
          sb.append("- ").append(n).append('\n');
        }
        sb.append('\n');
      }
    }
    return sb.toString();
  }

  static String counts(Map<Outcome, Integer> counts) {
    return counts.entrySet().stream().map(e -> e.getKey().label() + " " + e.getValue())
      .collect(Collectors.joining(", "));
  }

  private static String escape(String s) {
    return s.replace("|", "\\|").replace("\n", " ");
  }

  /** Writes the section. Returns its path. */
  public Path write() {
    try {
      Path dir = Fixtures.reportDir();
      Files.createDirectories(dir);
      Path path = dir.resolve(name + ".md");
      Files.write(path, section().getBytes(StandardCharsets.UTF_8));
      return path;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static String formatBytes(long n) {
    return String.format(Locale.ROOT, "%,d", n);
  }
}
