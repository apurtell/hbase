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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.hadoop.hbase.io.compress.conformance.Report.Outcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the matrix for one algorithm and one surface: every writer compresses its items once, and
 * every reader decompresses every writer's output.
 * <p>
 * The claim under test is that the Java codec interoperates with every existing codec of a format
 * it reads wherever the existing codecs interoperate with each other. A reader is expected to read
 * a writer's output when it reads the writer's format: its own, or one it also reads, as the Java
 * Zstandard codec reads both Zstandard formats. So, for each existing reader, the items it fails to
 * read when they were written by an existing codec of the same format are established first. Those
 * items are facts about the existing codecs, not about the Java codec: in a cell they are reported
 * apart, as expected-incompatible with the reason, and every other item must decompress to its
 * original bytes or the cell fails. The Java readers get no such allowance: they must read every
 * item of every writer of a format they read.
 * <p>
 * A pair whose reader does not read the writer's format is expected not to interoperate at all: on
 * the plain codec stream surface it is tried on a few small items, and the cell is
 * expected-incompatible only if every one fails; a pair that decodes them is reported as a failure,
 * so the declared formats stay honest. On the other surfaces such pairs are not run.
 */
public final class Matrix {

  private static final Logger LOG = LoggerFactory.getLogger(Matrix.class);

  /** The items tried for pairs expected not to interoperate. */
  static final List<String> INCOMPATIBLE_PROBES =
    Arrays.asList("mixed-257", "mixed-4096", "rpc-cellblock-4k");

  /** How many failing items a cell's detail lists. */
  private static final int MAX_LISTED = 3;

  private Matrix() {
  }

  /** The level a Zstandard writer variant compresses at, or 3. */
  static int zstdLevel(CodecSpec spec) {
    String level = spec.getSettings().get("hbase.io.compress.zstd.level");
    return level == null ? 3 : Integer.parseInt(level);
  }

  /** The quality a Brotli writer compresses at, or HBase's default of 6. */
  static int brotliQuality(CodecSpec spec) {
    String quality = spec.getSettings().get(Codecs.BROTLI_LEVEL_KEY);
    return quality == null ? Codecs.BROTLI_DEFAULT_QUALITY : Integer.parseInt(quality);
  }

  /**
   * The items a writer compresses on a surface. Every item applies, with these reductions, which
   * are recorded in the report: the bzip2 codecs have no block stream, so of the block stream
   * boundary items they take only those up to 4097 bytes, and take the bzip2 block boundary items
   * instead; the other algorithms do not take the bzip2 block boundary items; Zstandard writers at
   * the slowest levels and Brotli writers at the slowest qualities take only the smaller items, to
   * bound run time.
   */
  static List<Corpus.Item> items(Algo algo, Surface surface, CodecSpec writer, Report report) {
    List<Corpus.Item> list = new ArrayList<>();
    int max = Integer.MAX_VALUE;
    if (algo == Algo.ZSTD) {
      int level = zstdLevel(writer);
      if (level >= 13) {
        max = 65537;
      } else if (level >= 6) {
        max = 262145;
      }
      if (max != Integer.MAX_VALUE) {
        report.note("Reduction: Zstandard writers at level " + level
          + " compress only the items of up to " + max + " bytes, to bound run time.");
      }
    } else if (algo == Algo.BROTLI) {
      int quality = brotliQuality(writer);
      if (quality >= 10) {
        max = 65537;
      } else if (quality >= 7) {
        max = 262145;
      }
      if (max != Integer.MAX_VALUE) {
        report.note("Reduction: Brotli writers at quality " + quality
          + " compress only the items of up to " + max + " bytes, to bound run time.");
      }
    }
    for (Corpus.Item item : Corpus.all()) {
      if (!surface.appliesToItem(item) || item.length() > max) {
        continue;
      }
      if (algo == Algo.BZIP2) {
        if (item.getGroup() == Corpus.Group.BOUNDARY && item.length() > 4097) {
          continue;
        }
      } else if (item.getGroup() == Corpus.Group.BZIP2) {
        continue;
      }
      list.add(item);
    }
    if (algo == Algo.BZIP2) {
      report.note("Reduction: bzip2 has no block stream framing, so the bzip2 codecs take only"
        + " the block stream boundary items of up to 4097 bytes, and take the bzip2 block size"
        + " boundary items instead.");
    } else {
      report.note("The bzip2 block size boundary items are used only by the bzip2 codecs.");
    }
    if (surface == Surface.RPC_CELL_BLOCK) {
      report.note("The RPC cell block surface skips the empty item, which has no cells.");
    }
    return list;
  }

  /** Compressed output of one writer: per item, the compressed segments or the failure. */
  private static final class Written {
    final List<Corpus.Item> items;
    final Map<String, byte[][]> compressed = new HashMap<>();
    final Map<String, Throwable> failed = new HashMap<>();

    Written(List<Corpus.Item> items) {
      this.items = items;
    }
  }

  /** The outcome of one reader over one writer's items: per item, null or why it failed. */
  private static final class ReadResult {
    final List<Corpus.Item> tried;
    final Map<String, String> failures = new LinkedHashMap<>();
    final Set<String> writerFailures = new LinkedHashSet<>();

    ReadResult(List<Corpus.Item> tried) {
      this.tried = tried;
    }
  }

  /** Runs the surface for the algorithm and records the cells in the report. */
  public static void run(Algo algo, Surface surface, Report report) {
    run(algo, surface, report, Codecs.of(algo));
  }

  /** Runs the surface with the given codecs and records the cells in the report. */
  static void run(Algo algo, Surface surface, Report report, List<CodecSpec> codecs) {
    if (!surface.appliesTo(algo)) {
      return;
    }
    String s = surface.name();
    List<CodecSpec> writers = new ArrayList<>();
    for (CodecSpec c : codecs) {
      // Variants run only where compressors are created from the codec
      if (c.isWriter() && !(c.isStreamOnly() && surface.isAlgorithmPath())) {
        writers.add(c);
      }
    }
    List<CodecSpec> readers = new ArrayList<>();
    for (CodecSpec c : codecs) {
      if (c.isReader()) {
        readers.add(c);
      }
    }

    // Write
    Map<String, Written> written = new HashMap<>();
    for (CodecSpec writer : writers) {
      if (writer.unavailableReason() == null && writer.limitation(surface) == null) {
        written.put(writer.getId(), write(writer, surface, items(algo, surface, writer, report)));
      }
    }

    // Read, reader by reader, so the algorithm is reloaded once per reader
    Map<String, Map<String, ReadResult>> results = new HashMap<>();
    Map<String, String> notApplicable = new HashMap<>();
    for (CodecSpec reader : readers) {
      if (reader.unavailableReason() != null || reader.limitation(surface) != null) {
        continue;
      }
      Surface.Pass pass;
      try {
        pass = new Surface.Pass(reader, surface, false);
      } catch (Throwable t) {
        notApplicable.put(reader.getId(), "FAIL:reader could not be set up: " + describe(t));
        continue;
      }
      if (!surface.appliesToReader(pass, null)) {
        notApplicable.put(reader.getId(), "reader: no ByteBuff decompression for these buffers");
        continue;
      }
      Map<String, ReadResult> byWriter = new HashMap<>();
      for (CodecSpec writer : writers) {
        Written w = written.get(writer.getId());
        if (w == null) {
          continue;
        }
        boolean compatible = reader.reads(writer.getFormat());
        if (!compatible && surface != Surface.STREAM) {
          continue;
        }
        byWriter.put(writer.getId(), read(surface, pass, w, compatible));
      }
      results.put(reader.getId(), byWriter);
    }

    // The items each existing reader fails on when existing codecs of its format wrote them
    Map<String, Map<String, String>> established = new HashMap<>();
    for (CodecSpec reader : readers) {
      Map<String, ReadResult> byWriter = results.get(reader.getId());
      if (reader.isNew() || byWriter == null) {
        continue;
      }
      Map<String, String> items = new LinkedHashMap<>();
      for (CodecSpec writer : writers) {
        ReadResult rr = byWriter.get(writer.getId());
        if (writer.isNew() || rr == null || !writer.getFormat().equals(reader.getFormat())) {
          continue;
        }
        for (Map.Entry<String, String> e : rr.failures.entrySet()) {
          if (!rr.writerFailures.contains(e.getKey())) {
            items.putIfAbsent(e.getKey(), writer.getId() + " output: " + e.getValue());
          }
        }
      }
      established.put(reader.getId(), items);
      if (!items.isEmpty()) {
        report.note(String.format(Locale.ROOT,
          "On %s, existing reader %s fails on %d items written by existing codecs of its format,"
            + " for example %s. These items are reported as expected-incompatible for this reader.",
          s, reader.getId(), items.size(), first(items)));
      }
    }

    // Report, writer by writer
    for (CodecSpec writer : writers) {
      String w = writer.getId();
      for (CodecSpec reader : readers) {
        String r = reader.getId();
        if (writer.unavailableReason() != null) {
          report.add(w, r, s, 0, 0, Outcome.SKIPPED, "writer: " + writer.unavailableReason());
          continue;
        }
        if (writer.limitation(surface) != null) {
          report.add(w, r, s, 0, 0, Outcome.NOT_APPLICABLE,
            "writer: " + writer.limitation(surface));
          continue;
        }
        if (reader.unavailableReason() != null) {
          report.add(w, r, s, 0, 0, Outcome.SKIPPED, "reader: " + reader.unavailableReason());
          continue;
        }
        if (reader.limitation(surface) != null) {
          report.add(w, r, s, 0, 0, Outcome.NOT_APPLICABLE,
            "reader: " + reader.limitation(surface));
          continue;
        }
        String na = notApplicable.get(r);
        if (na != null) {
          if (na.startsWith("FAIL:")) {
            report.add(w, r, s, 0, 0, Outcome.FAIL, na.substring(5));
          } else {
            report.add(w, r, s, 0, 0, Outcome.NOT_APPLICABLE, na);
          }
          continue;
        }
        boolean compatible = reader.reads(writer.getFormat());
        if (!compatible && surface != Surface.STREAM) {
          report.add(w, r, s, 0, 0, Outcome.EXPECTED_INCOMPATIBLE,
            "formats differ (" + writer.getFormat() + ", " + reader.getFormat()
              + "); tried on the STREAM surface only");
          continue;
        }
        ReadResult rr = results.get(r).get(w);
        Map<String, String> allowed = established.get(r);
        cell(report, writer, reader, surface, rr, compatible, allowed);
      }
    }
  }

  private static void cell(Report report, CodecSpec writer, CodecSpec reader, Surface surface,
    ReadResult rr, boolean compatible, Map<String, String> allowed) {
    String w = writer.getId();
    String r = reader.getId();
    String s = surface.name();
    if (!compatible) {
      int ok = rr.tried.size() - rr.failures.size();
      if (ok == 0 && !rr.tried.isEmpty()) {
        report.add(w, r, s, rr.tried.size(), bytes(rr.tried), Outcome.EXPECTED_INCOMPATIBLE,
          "formats differ (" + writer.getFormat() + ", " + reader.getFormat() + "); "
            + first(rr.failures));
      } else {
        report.add(w, r, s, rr.tried.size(), bytes(rr.tried), Outcome.FAIL,
          String.format(Locale.ROOT,
            "formats declared different (%s, %s) but %d of %d items decoded", writer.getFormat(),
            reader.getFormat(), ok, rr.tried.size()));
      }
      return;
    }
    List<Corpus.Item> expectedBad = new ArrayList<>();
    List<Corpus.Item> rest = new ArrayList<>();
    Map<String, String> unexpected = new LinkedHashMap<>();
    Map<String, String> expected = new LinkedHashMap<>();
    for (Corpus.Item item : rr.tried) {
      String f = rr.failures.get(item.getName());
      boolean writerFailed = rr.writerFailures.contains(item.getName());
      if (f != null && !writerFailed && allowed != null && allowed.containsKey(item.getName())) {
        expectedBad.add(item);
        expected.put(item.getName(), f);
      } else {
        rest.add(item);
        if (f != null) {
          unexpected.put(item.getName(), f);
        }
      }
    }
    if (!rest.isEmpty() || expectedBad.isEmpty()) {
      if (unexpected.isEmpty()) {
        report.add(w, r, s, rest.size(), bytes(rest), Outcome.PASS,
          expectedBad.isEmpty() ? "" : "every item except those in the next row");
      } else {
        report.add(w, r, s, rest.size(), bytes(rest), Outcome.FAIL,
          unexpected.size() + " of " + rest.size() + " items failed: " + list(unexpected));
      }
    }
    if (!expectedBad.isEmpty()) {
      report.add(w, r, s, expectedBad.size(), bytes(expectedBad), Outcome.EXPECTED_INCOMPATIBLE,
        "these items also fail for this reader with existing writers of its format, as "
          + first(allowed) + "; here: " + list(expected));
    }
  }

  private static long bytes(List<Corpus.Item> items) {
    long n = 0;
    for (Corpus.Item item : items) {
      n += item.length();
    }
    return n;
  }

  private static String first(Map<String, String> m) {
    Map.Entry<String, String> e = m.entrySet().iterator().next();
    return e.getKey() + " (" + e.getValue() + ")";
  }

  private static String list(Map<String, String> failures) {
    StringBuilder sb = new StringBuilder();
    int i = 0;
    for (Map.Entry<String, String> e : failures.entrySet()) {
      if (i == MAX_LISTED) {
        sb.append("; and ").append(failures.size() - MAX_LISTED).append(" more");
        break;
      }
      if (i > 0) {
        sb.append("; ");
      }
      sb.append(e.getKey()).append(": ").append(e.getValue());
      i++;
    }
    return sb.toString();
  }

  private static Written write(CodecSpec writer, Surface surface, List<Corpus.Item> items) {
    Written written = new Written(items);
    Surface.Pass pass;
    try {
      pass = new Surface.Pass(writer, surface, true);
    } catch (Throwable t) {
      for (Corpus.Item item : items) {
        written.failed.put(item.getName(), t);
      }
      return written;
    }
    for (Corpus.Item item : items) {
      try {
        written.compressed.put(item.getName(), surface.compress(pass, item));
      } catch (Throwable t) {
        LOG.warn("{} {} failed to compress {}", writer, surface, item, t);
        written.failed.put(item.getName(), t);
      }
    }
    return written;
  }

  private static ReadResult read(Surface surface, Surface.Pass pass, Written written,
    boolean compatible) {
    List<Corpus.Item> tried = written.items;
    if (!compatible) {
      tried = new ArrayList<>();
      for (Corpus.Item item : written.items) {
        if (INCOMPATIBLE_PROBES.contains(item.getName())) {
          tried.add(item);
        }
      }
    }
    ReadResult rr = new ReadResult(tried);
    for (Corpus.Item item : tried) {
      Throwable wf = written.failed.get(item.getName());
      if (wf != null) {
        rr.failures.put(item.getName(), "writer failed: " + describe(wf));
        rr.writerFailures.add(item.getName());
        continue;
      }
      String failure = readOne(surface, pass, item, written.compressed.get(item.getName()));
      if (failure != null) {
        rr.failures.put(item.getName(), failure);
      }
    }
    return rr;
  }

  /** Decompresses one item, returning null if it reproduced the original, else why not. */
  static String readOne(Surface surface, Surface.Pass pass, Corpus.Item item, byte[][] c) {
    if (c == null) {
      return "not written";
    }
    try {
      byte[] plain = surface.decompress(pass, item, c);
      if (!Arrays.equals(item.getData(), plain)) {
        int at = Arrays.mismatch(item.getData(), plain);
        return "output differs at byte " + at + " (" + plain.length + " bytes, expected "
          + item.length() + ")";
      }
      return null;
    } catch (Throwable t) {
      return describe(t);
    }
  }

  static String describe(Throwable t) {
    String s = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
    if (s.length() > 200) {
      s = s.substring(0, 200) + "...";
    }
    return s;
  }
}
