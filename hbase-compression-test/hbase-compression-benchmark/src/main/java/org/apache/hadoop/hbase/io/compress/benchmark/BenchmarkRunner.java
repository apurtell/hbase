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
package org.apache.hadoop.hbase.io.compress.benchmark;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.yetus.audience.InterfaceAudience;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.results.format.ResultFormatFactory;
import org.openjdk.jmh.results.format.ResultFormatType;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.ChainedOptionsBuilder;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

/**
 * Runs the codec benchmarks over the valid combinations of suite, algorithm, implementation,
 * direction and input, then writes the JMH results as JSON, a CSV with throughput converted to MB/s
 * of uncompressed data and the compression ratio of each implementation, and readable tables.
 * <p>
 * Options, each written as --name=value, lists separated by commas:
 * <ul>
 * <li>--suites: KERNEL, HBASE (default both)</li>
 * <li>--algorithms: SNAPPY, LZ4, LZO, ZSTD_NEG5, ZSTD_1, ZSTD_3, ZSTD_5, ZSTD_6, ZSTD_7, ZSTD_9,
 * ZSTD_16, BZIP2, BROTLI_1, BROTLI_5, BROTLI_6 (default all), and the tuned Zstandard entries of
 * {@link Algo}, measured only when named</li>
 * <li>--impls: JAVA, JNI, HADOOP, JNI_STREAM, JAVA_DIRECT, JAVA_MIXED, JAVA_STREAM, JAVA_FRAMES,
 * JAVA_FRAMES_STREAM, JAVA_FROM_HADOOP, JAVA_FROM_HADOOP_STREAM, NATIVE, NATIVE_REGION_COPY,
 * NATIVE_DIRECT_COPY, NATIVE_DIRECT (default all)</li>
 * <li>--inputs: the {@link InputClass} names (default all)</li>
 * <li>--directions: COMPRESS, DECOMPRESS (default both)</li>
 * <li>--tiers: tiers of the Java codecs, 8, 17 or 21, each measured in its own forks (default the
 * highest the JVM supports)</li>
 * <li>--forks, --warmup-iterations, --iterations: counts (defaults 2, 4, 5)</li>
 * <li>--threads: benchmark threads per fork, each with its own state; throughput is their sum
 * (default 1)</li>
 * <li>--warmup-time, --time: milliseconds per iteration (defaults 1000, 1000)</li>
 * <li>--jvm-args: arguments for the forked JVMs (default -Xms1g,-Xmx1g)</li>
 * <li>--variants: how many distinct inputs of each class an operation goes through, see
 * {@link Inputs#variants}, one or more counts (default 1); throughput is computed from their total
 * size</li>
 * <li>--prof: JMH profilers separated by '+', each a name with optional options after a colon, for
 * example gc, stack, perfnorm or perfasm:top=5</li>
 * <li>--output: directory for the results (default target/benchmark-results)</li>
 * <li>--echo: also print the CSV and JSON results to standard output</li>
 * <li>--plan: print availability, ratios and the planned runs, and run nothing</li>
 * </ul>
 * MB means 10^6 bytes. Throughput is always computed from the uncompressed size of the input.
 */
@InterfaceAudience.Private
public final class BenchmarkRunner {

  /** The two suites. */
  enum Suite {
    KERNEL(KernelBenchmark.class),
    HBASE(HBasePathBenchmark.class);

    final Class<?> benchmarkClass;

    Suite(Class<?> benchmarkClass) {
      this.benchmarkClass = benchmarkClass;
    }
  }

  /** The two directions, named after the benchmark methods. */
  enum Direction {
    COMPRESS,
    DECOMPRESS;

    String method() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  private final Map<String, String> options = new HashMap<>();
  private final List<Suite> suites;
  private List<Algo> algos;
  private final List<Impl> impls;
  private final List<InputClass> inputs;
  private final List<Direction> directions;
  private final String[] tiers;
  private final String[] variants;
  private final File outputDir;

  /** What loaded, keyed by suite and algorithm and implementation; value is a description. */
  private final Map<String, String> available = new LinkedHashMap<>();
  /** What did not load, with the reason. */
  private final Map<String, String> unavailable = new LinkedHashMap<>();
  /** Compressed sizes, keyed by suite, algorithm, implementation and input. */
  private final Map<String, Integer> compressedSizes = new HashMap<>();

  private BenchmarkRunner(String[] args) {
    for (String arg : args) {
      if (!arg.startsWith("--")) {
        throw new IllegalArgumentException("Unexpected argument " + arg);
      }
      int eq = arg.indexOf('=');
      if (eq < 0) {
        options.put(arg.substring(2), "true");
      } else {
        options.put(arg.substring(2, eq), arg.substring(eq + 1));
      }
    }
    suites = list("suites", Suite.class);
    algos = list("algorithms", Algo.class);
    if (!options.containsKey("algorithms")) {
      algos = algos.stream().filter(a -> !a.isTuned()).collect(Collectors.toList());
    }
    impls = list("impls", Impl.class);
    inputs = list("inputs", InputClass.class);
    directions = list("directions", Direction.class);
    tiers = options.getOrDefault("tiers", Tiers.DEFAULT).split(",");
    variants = options.getOrDefault("variants", "1").split(",");
    outputDir = new File(options.getOrDefault("output", "target/benchmark-results"));
  }

  private <E extends Enum<E>> List<E> list(String name, Class<E> type) {
    String value = options.get(name);
    if (value == null) {
      return Arrays.asList(type.getEnumConstants());
    }
    List<E> result = new ArrayList<>();
    for (String s : value.split(",")) {
      result.add(Enum.valueOf(type, s.trim().toUpperCase(Locale.ROOT)));
    }
    return result;
  }

  private int intOption(String name, int defaultValue) {
    String value = options.get(name);
    return value == null ? defaultValue : Integer.parseInt(value);
  }

  private static String key(Object... parts) {
    return Arrays.stream(parts).map(String::valueOf).collect(Collectors.joining("/"));
  }

  /** Which implementations apply to which suite and algorithm, before trying to load them. */
  private static boolean applies(Suite suite, Algo algo, Impl impl) {
    if (impl == Impl.JNI_STREAM) {
      // Only zstd-jni has a ByteBuff decompressor, and only the HBase path can turn it off
      return suite == Suite.HBASE && algo.isZstd();
    }
    if (impl == Impl.JAVA_STREAM) {
      // Every Java codec has a ByteBuff decompressor
      return suite == Suite.HBASE;
    }
    if (impl == Impl.JAVA_FRAMES || impl == Impl.JAVA_FRAMES_STREAM || impl.readsHadoopOutput()) {
      // Only the Java Zstandard codec writes a second format
      return suite == Suite.HBASE && algo.isZstd();
    }
    if (impl == Impl.JNI) {
      return algo.hasJniImpl();
    }
    if (impl == Impl.HADOOP && algo.isBrotli()) {
      // Hadoop has no Brotli codec
      return false;
    }
    if (impl.isNative() && (impl.codecClassName(algo) == null || algo.isTuned())) {
      // The native Zstandard kernel takes no tuning
      return false;
    }
    if (impl.isKernelOnly()) {
      return suite == Suite.KERNEL;
    }
    return true;
  }

  private static boolean canCompress(Suite suite, Algo algo, Impl impl, Object handle) {
    if (impl.isStream() || impl == Impl.JAVA_FRAMES || impl.readsHadoopOutput()) {
      // These compress as JAVA does
      return false;
    }
    if (suite == Suite.KERNEL) {
      return ((KernelCodec) handle).canCompress();
    }
    return HBasePath.canCompress(algo, impl);
  }

  private static boolean inputApplies(Impl impl, InputClass input) {
    return !impl.isStream() || input.getPath() == InputClass.Path.HFILE_BLOCK;
  }

  private static String reason(Throwable t) {
    Throwable root = t;
    while (root.getCause() != null && root.getCause() != root) {
      root = root.getCause();
    }
    String msg = root.getClass().getSimpleName() + ": " + root.getMessage();
    return msg.replace('\n', ' ');
  }

  /** Loads each implementation in this JVM, records what loaded, and measures ratios. */
  private void probe() {
    for (Suite suite : suites) {
      for (Algo algo : algos) {
        for (Impl impl : impls) {
          if (!applies(suite, algo, impl)) {
            continue;
          }
          String k = key(suite, algo, impl);
          Object handle;
          try {
            if (suite == Suite.KERNEL) {
              KernelCodec codec = KernelCodec.create(algo, impl);
              available.put(k, codec.describe());
              handle = codec;
            } else {
              HBasePath.open(algo, impl, InputClass.BLOCK_KV).close();
              available.put(k, impl.codecClassName(algo));
              handle = null;
            }
          } catch (Throwable t) {
            unavailable.put(k, impl.codecClassName(algo) + ": " + reason(t));
            continue;
          }
          if (!canCompress(suite, algo, impl, handle)) {
            continue;
          }
          for (InputClass input : inputs) {
            try {
              byte[] data = Inputs.get(input).getData();
              int size;
              if (suite == Suite.KERNEL) {
                KernelCodec codec = (KernelCodec) handle;
                size = codec.compress(data, data.length,
                  new byte[codec.maxCompressedLength(data.length)]);
              } else {
                HBasePath path = HBasePath.open(algo, impl, input);
                size = path.compress();
                path.close();
              }
              compressedSizes.put(key(suite, algo, impl, input), size);
            } catch (Throwable t) {
              unavailable.put(key(suite, algo, impl, input), "ratio: " + reason(t));
            }
          }
        }
      }
    }
  }

  /** One JMH invocation: a suite, algorithm, implementation and direction, over the inputs. */
  private static final class PlannedRun {
    final Suite suite;
    final Algo algo;
    final Impl impl;
    final Direction direction;
    final List<InputClass> inputs;

    PlannedRun(Suite suite, Algo algo, Impl impl, Direction direction, List<InputClass> inputs) {
      this.suite = suite;
      this.algo = algo;
      this.impl = impl;
      this.direction = direction;
      this.inputs = inputs;
    }

    @Override
    public String toString() {
      return key(suite, algo, impl, direction) + " " + inputs;
    }
  }

  private List<PlannedRun> plan() {
    List<PlannedRun> runs = new ArrayList<>();
    for (Suite suite : suites) {
      for (Algo algo : algos) {
        for (Impl impl : impls) {
          if (!available.containsKey(key(suite, algo, impl))) {
            continue;
          }
          List<InputClass> in =
            inputs.stream().filter(i -> inputApplies(impl, i)).collect(Collectors.toList());
          for (Direction direction : directions) {
            if (direction == Direction.COMPRESS) {
              boolean anyRatio =
                in.stream().anyMatch(i -> compressedSizes.containsKey(key(suite, algo, impl, i)));
              if (!anyRatio) {
                continue;
              }
            }
            runs.add(new PlannedRun(suite, algo, impl, direction, in));
          }
        }
      }
    }
    return runs;
  }

  private List<RunResult> execute(List<PlannedRun> runs) throws RunnerException {
    List<RunResult> results = new ArrayList<>();
    String[] jvmArgs = options.getOrDefault("jvm-args", "-Xms1g,-Xmx1g").split(",");
    int n = 0;
    for (PlannedRun run : runs) {
      n++;
      System.out.println("### Run " + n + " of " + runs.size() + ": " + run);
      System.out.println("### Load average before run " + n + ": " + loadAverage());
      ChainedOptionsBuilder builder = new OptionsBuilder()
        .include("^"
          + Pattern.quote(run.suite.benchmarkClass.getName() + "." + run.direction.method()) + "$")
        .param("algorithm", run.algo.name()).param("impl", run.impl.name())
        .param("input", run.inputs.stream().map(Enum::name).toArray(String[]::new))
        .param("tier", tiers).param("variants", variants).forks(intOption("forks", 2))
        .threads(intOption("threads", 1)).warmupIterations(intOption("warmup-iterations", 4))
        .warmupTime(TimeValue.milliseconds(intOption("warmup-time", 1000)))
        .measurementIterations(intOption("iterations", 5))
        .measurementTime(TimeValue.milliseconds(intOption("time", 1000))).jvmArgs(jvmArgs)
        .shouldFailOnError(false);
      if (options.containsKey("prof")) {
        // Profilers separated by '+', each a name with optional JMH options after a colon, for
        // example perfnorm or perfasm:intelSyntax=true;top=5
        for (String prof : options.get("prof").split("\\+")) {
          int colon = prof.indexOf(':');
          if (colon < 0) {
            builder.addProfiler(prof);
          } else {
            builder.addProfiler(prof.substring(0, colon), prof.substring(colon + 1));
          }
        }
      }
      results.addAll(new Runner(builder.build()).run());
      System.out.println("### Load average after run " + n + ": " + loadAverage());
    }
    return results;
  }

  /**
   * The host's load averages, from /proc/loadavg where there is one (Linux, including containers,
   * which share the host's kernel), so that results from a shared host can be read with the load
   * they were measured under.
   */
  private static String loadAverage() {
    try {
      return new String(Files.readAllBytes(new File("/proc/loadavg").toPath()),
        StandardCharsets.US_ASCII).trim();
    } catch (IOException | RuntimeException e) {
      return "unavailable (" + e.getClass().getSimpleName() + ")";
    }
  }

  /** One measured row, in MB/s of uncompressed data. */
  private static final class Row {
    final String tier;
    final int variants;
    final Suite suite;
    final Algo algo;
    final Impl impl;
    final InputClass input;
    final Direction direction;
    final double mbps;
    final double errorMbps;

    Row(String tier, int variants, Suite suite, Algo algo, Impl impl, InputClass input,
      Direction direction, double mbps, double errorMbps) {
      this.tier = tier;
      this.variants = variants;
      this.suite = suite;
      this.algo = algo;
      this.impl = impl;
      this.input = input;
      this.direction = direction;
      this.mbps = mbps;
      this.errorMbps = errorMbps;
    }
  }

  private static List<Row> rows(List<RunResult> results) {
    List<Row> rows = new ArrayList<>();
    for (RunResult r : results) {
      String benchmark = r.getParams().getBenchmark();
      Suite suite =
        benchmark.startsWith(KernelBenchmark.class.getName()) ? Suite.KERNEL : Suite.HBASE;
      Direction direction =
        benchmark.endsWith(".compress") ? Direction.COMPRESS : Direction.DECOMPRESS;
      Algo algo = Algo.valueOf(r.getParams().getParam("algorithm"));
      Impl impl = Impl.valueOf(r.getParams().getParam("impl"));
      InputClass input = InputClass.valueOf(r.getParams().getParam("input"));
      int v = Integer.parseInt(r.getParams().getParam("variants"));
      double bytes = Inputs.totalSize(input, v);
      double score = r.getPrimaryResult().getScore();
      double error = r.getPrimaryResult().getScoreError();
      if (Double.isNaN(error)) {
        error = 0;
      }
      rows.add(new Row(r.getParams().getParam("tier"), v, suite, algo, impl, input, direction,
        score * bytes / 1e6, error * bytes / 1e6));
    }
    return rows;
  }

  private String ratio(Suite suite, Algo algo, Impl impl, InputClass input) {
    Integer size = compressedSizes.get(key(suite, algo, impl, input));
    if (size == null) {
      return "";
    }
    return String.format(Locale.ROOT, "%.3f", (double) Inputs.get(input).getData().length / size);
  }

  private String csv(List<Row> rows) {
    StringBuilder sb = new StringBuilder("tier,suite,algorithm,impl,input,direction,mb_per_s,"
      + "error_mb_per_s,uncompressed_bytes,ratio,variants\n");
    for (Row r : rows) {
      sb.append(String.format(Locale.ROOT, "%s,%s,%s,%s,%s,%s,%.1f,%.1f,%d,%s,%d%n", r.tier,
        r.suite, r.algo, r.impl, r.input, r.direction, r.mbps, r.errorMbps,
        Inputs.totalSize(r.input, r.variants), ratio(r.suite, r.algo, r.impl, r.input),
        r.variants));
    }
    return sb.toString();
  }

  private static String pct(Double a, Double b) {
    if (a == null || b == null || b == 0) {
      return "";
    }
    return String.format(Locale.ROOT, "%.0f%%", 100 * a / b);
  }

  private String tables(List<Row> rows) {
    StringBuilder sb = new StringBuilder();
    sb.append("# Codec benchmark results\n\n");
    sb.append("Generated ").append(Instant.now()).append(" on ")
      .append(System.getProperty("java.vm.name")).append(' ')
      .append(System.getProperty("java.runtime.version")).append(", ")
      .append(System.getProperty("os.name")).append(' ').append(System.getProperty("os.arch"))
      .append(", ").append(Runtime.getRuntime().availableProcessors()).append(" CPUs.\n\n");
    sb.append(String.format(Locale.ROOT,
      "JMH: %d forks, %d warmup iterations of %d ms, %d measurement iterations of %d ms. "
        + "Throughput in MB/s (10^6 bytes) of uncompressed data, with the 99.9%% confidence "
        + "half-interval. Ratio is uncompressed size over compressed size, for each "
        + "implementation's own output.%n%n",
      intOption("forks", 2), intOption("warmup-iterations", 4), intOption("warmup-time", 1000),
      intOption("iterations", 5), intOption("time", 1000)));
    if (variants.length > 1 || !"1".equals(variants[0])) {
      sb.append("With N variants, each operation goes through N distinct inputs of its class, and "
        + "throughput is computed from their total size.\n\n");
    }
    sb.append("## Implementations\n\n");
    available.forEach((k, v) -> sb.append("- ").append(k).append(": ").append(v).append('\n'));
    if (!unavailable.isEmpty()) {
      sb.append("\nNot available in this JVM:\n\n");
      unavailable.forEach((k, v) -> sb.append("- ").append(k).append(": ").append(v).append('\n'));
    }
    sb.append("\n## Inputs\n\n");
    for (InputClass input : inputs) {
      sb.append("- ").append(input).append(": ").append(Inputs.get(input).getData().length)
        .append(" bytes, ").append(Inputs.get(input).getRecordCount()).append(" record(s)\n");
    }
    for (String tier : tiers) {
      for (String v : variants) {
        int count = Integer.parseInt(v);
        List<Row> tierRows = rows.stream().filter(r -> tier.equals(r.tier) && r.variants == count)
          .collect(Collectors.toList());
        List<String> notes = new ArrayList<>();
        if (!Tiers.DEFAULT.equals(tier)) {
          notes.add("tier " + tier);
        }
        if (variants.length > 1 || count > 1) {
          notes.add(count + (count == 1 ? " variant" : " variants"));
        }
        suiteTables(sb, tierRows, notes.isEmpty() ? "" : " (" + String.join(", ", notes) + ")");
      }
    }
    return sb.toString();
  }

  private void suiteTables(StringBuilder sb, List<Row> rows, String heading) {
    Map<String, Row> index = new HashMap<>();
    for (Row r : rows) {
      index.put(key(r.suite, r.algo, r.impl, r.input, r.direction), r);
    }
    for (Suite suite : suites) {
      sb.append("\n## ").append(suite == Suite.KERNEL ? "Kernel" : "HBase path").append(heading)
        .append("\n");
      for (Algo algo : algos) {
        List<Impl> present = new ArrayList<>();
        for (Impl impl : impls) {
          if (rows.stream().anyMatch(r -> r.suite == suite && r.algo == algo && r.impl == impl)) {
            present.add(impl);
          }
        }
        if (present.isEmpty()) {
          continue;
        }
        sb.append("\n### ").append(algo).append("\n\n| input | direction |");
        for (Impl impl : present) {
          sb.append(' ').append(impl).append(" MB/s |");
        }
        sb.append(" JAVA vs JNI | JAVA vs fastest other |");
        for (Impl impl : present) {
          if (!impl.isStream()) {
            sb.append(" ratio ").append(impl).append(" |");
          }
        }
        sb.append("\n|---|---|");
        for (int i = 0; i < present.size(); i++) {
          sb.append("---:|");
        }
        sb.append("---:|---:|");
        for (Impl impl : present) {
          if (!impl.isStream()) {
            sb.append("---:|");
          }
        }
        sb.append('\n');
        for (InputClass input : inputs) {
          for (Direction direction : directions) {
            Map<Impl, Double> mbps = new EnumMap<>(Impl.class);
            StringBuilder line = new StringBuilder();
            line.append("| ").append(input).append(" | ").append(direction.method()).append(" |");
            for (Impl impl : present) {
              Row r = index.get(key(suite, algo, impl, input, direction));
              if (r == null) {
                line.append(" |");
              } else {
                mbps.put(impl, r.mbps);
                line.append(String.format(Locale.ROOT, " %.0f ± %.0f |", r.mbps, r.errorMbps));
              }
            }
            if (mbps.isEmpty()) {
              continue;
            }
            Double fastestOther = mbps.entrySet().stream().filter(e -> !e.getKey().isJava())
              .map(Map.Entry::getValue).max(Double::compare).orElse(null);
            line.append(' ').append(pct(mbps.get(Impl.JAVA), mbps.get(Impl.JNI))).append(" | ")
              .append(pct(mbps.get(Impl.JAVA), fastestOther)).append(" |");
            for (Impl impl : present) {
              if (!impl.isStream()) {
                line.append(' ')
                  .append(direction == Direction.COMPRESS ? ratio(suite, algo, impl, input) : "")
                  .append(" |");
              }
            }
            sb.append(line).append('\n');
          }
        }
      }
    }
  }

  private String availabilityReport() {
    StringBuilder sb = new StringBuilder("Available:\n");
    available.forEach((k, v) -> sb.append("  ").append(k).append(": ").append(v).append('\n'));
    sb.append("Not available:\n");
    unavailable.forEach((k, v) -> sb.append("  ").append(k).append(": ").append(v).append('\n'));
    sb.append("Compression ratios:\n");
    compressedSizes.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(
      e -> sb.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append(" bytes\n"));
    return sb.toString();
  }

  private void run() throws IOException, RunnerException {
    probe();
    List<PlannedRun> runs = plan();
    System.out.println(availabilityReport());
    System.out.println("Planned runs (" + runs.size() + "):");
    runs.forEach(r -> System.out.println("  " + r));
    if (options.containsKey("plan")) {
      return;
    }
    List<RunResult> results = execute(runs);
    if (!outputDir.isDirectory() && !outputDir.mkdirs()) {
      throw new IOException("Cannot create " + outputDir);
    }
    File json = new File(outputDir, "results.json");
    try (PrintStream out = new PrintStream(json, StandardCharsets.UTF_8.name())) {
      ResultFormatFactory.getInstance(ResultFormatType.JSON, out).writeOut(results);
    }
    List<Row> rows = rows(results);
    String csv = csv(rows);
    String tables = tables(rows);
    Files.write(new File(outputDir, "results.csv").toPath(), csv.getBytes(StandardCharsets.UTF_8));
    Files.write(new File(outputDir, "results.md").toPath(),
      tables.getBytes(StandardCharsets.UTF_8));
    System.out.println();
    System.out.println(tables);
    if (options.containsKey("echo")) {
      System.out.println("=== BEGIN results.csv ===");
      System.out.print(csv);
      System.out.println("=== END results.csv ===");
      System.out.println("=== BEGIN results.json ===");
      System.out.println(new String(Files.readAllBytes(json.toPath()), StandardCharsets.UTF_8));
      System.out.println("=== END results.json ===");
    }
    System.out.println("Results written to " + outputDir.getAbsolutePath());
  }

  public static void main(String[] args) throws Exception {
    new BenchmarkRunner(args).run();
  }
}
