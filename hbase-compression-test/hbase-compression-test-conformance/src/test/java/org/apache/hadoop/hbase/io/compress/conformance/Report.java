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

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The conformance report. Each test class records its results in a section, written to its own file
 * when the class finishes. Then the sections of every class of the same run and tier written so far
 * are combined into one Markdown report, {@code target/conformance/report-tier-<tier>.md}, so when
 * the last class finishes the report is complete. Test classes may run in separate JVMs at the same
 * time, so the combining is done under a file lock.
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

  /**
   * Writes the section and the counts of this report, then combines the sections of the run and
   * tier written so far into the report. Returns the path of the report.
   */
  public Path write() {
    try {
      Path base = Fixtures.reportDir();
      String tier = Environment.tier();
      Path sections = base.resolve("sections").resolve(Environment.runId() + "-tier-" + tier);
      Files.createDirectories(sections);
      Files.write(sections.resolve(name + ".md"), section().getBytes(StandardCharsets.UTF_8));
      StringBuilder tsv = new StringBuilder();
      for (Map.Entry<Outcome, Integer> e : counts().entrySet()) {
        tsv.append(e.getKey().name()).append('\t').append(e.getValue()).append('\n');
      }
      Files.write(sections.resolve(name + ".counts"),
        tsv.toString().getBytes(StandardCharsets.UTF_8));
      Path report = base.resolve("report-tier-" + tier + ".md");
      File lockFile = base.resolve(".lock").toFile();
      try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
        FileChannel channel = raf.getChannel(); FileLock lock = channel.lock()) {
        byte[] combined = combine(sections).getBytes(StandardCharsets.UTF_8);
        Files.write(report, combined);
        String export = System.getProperty("conformance.export.dir");
        if (export != null && !export.isEmpty()) {
          Path dir = Fixtures.exportDir();
          Files.createDirectories(dir);
          Files.write(dir.resolve("conformance-report-tier-" + tier + ".md.txt"), combined);
        }
      }
      return report;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String combine(Path sections) throws IOException {
    List<Path> mds;
    try (Stream<Path> s = Files.list(sections)) {
      mds = s.filter(p -> p.getFileName().toString().endsWith(".md")).sorted()
        .collect(Collectors.toList());
    }
    Map<Outcome, Integer> total = new EnumMap<>(Outcome.class);
    for (Outcome o : Outcome.values()) {
      total.put(o, 0);
    }
    Map<String, String> perSection = new LinkedHashMap<>();
    for (Path md : mds) {
      String n = md.getFileName().toString();
      n = n.substring(0, n.length() - 3);
      Path counts = sections.resolve(n + ".counts");
      Map<Outcome, Integer> c = new EnumMap<>(Outcome.class);
      if (Files.exists(counts)) {
        for (String line : Files.readAllLines(counts, StandardCharsets.UTF_8)) {
          String[] f = line.split("\t");
          if (f.length == 2) {
            Outcome o = Outcome.valueOf(f[0]);
            int v = Integer.parseInt(f[1]);
            c.put(o, v);
            total.merge(o, v, Integer::sum);
          }
        }
      }
      perSection.put(n, counts(c));
    }
    StringBuilder sb = new StringBuilder();
    sb.append("# Compression codec conformance report\n\n");
    sb.append("Generated by hbase-compression-test-conformance. A cell is one writer, one reader"
      + " and one surface over a set of corpus items: pass means every item decompressed to its"
      + " original bytes; FAIL means at least one did not; skipped means the writer or reader"
      + " could not be loaded here, with the reason; expected-incompatible means either that the"
      + " reader does not read the writer's format and every item tried failed, or that the"
      + " existing reader also fails on the items listed when existing writers of its format wrote"
      + " them, with the reason; n/a means the surface does not apply to the codec, with the"
      + " reason. The claim is that the Java codec interoperates with each existing codec of a"
      + " format it reads wherever the existing codecs interoperate with each other.\n\n");
    for (Map.Entry<String, String> e : Environment.describe().entrySet()) {
      sb.append("- ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
    }
    sb.append('\n');
    sb.append("Total cells: ").append(counts(total)).append("\n\n");
    sb.append("| section | cells |\n|---|---|\n");
    for (Map.Entry<String, String> e : perSection.entrySet()) {
      sb.append("| ").append(e.getKey()).append(" | ").append(e.getValue()).append(" |\n");
    }
    sb.append('\n');
    for (Path md : mds) {
      sb.append(new String(Files.readAllBytes(md), StandardCharsets.UTF_8));
    }
    return sb.toString();
  }

  static String formatBytes(long n) {
    return String.format(Locale.ROOT, "%,d", n);
  }
}
