<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->

# hbase-compression-benchmark

JMH benchmarks for HBase's compression codecs. They measure compression and
decompression throughput, and compression ratio, for each algorithm and
implementation over inputs that look like what HBase compresses.

## Status: development only

This module exists to support work on the codecs. It is built with the reactor
so that it always compiles against the current code, but its benchmarks never
run during a normal build or test run.

[JMH](https://github.com/openjdk/jmh) is licensed under the GPLv2 with the
Classpath Exception, which suits development use but not distribution with
HBase. So this module is not deployed, nothing depends on it, and it is not
part of the binary assemblies or the shaded artifacts. The benchmarks are
expected to move to a separate repository that builds against HBase artifacts.

## Running

Build the module and what it depends on, then run the script:

```
mvn install -DskipTests -pl hbase-compression-test/hbase-compression-benchmark -am
hbase-compression-test/hbase-compression-benchmark/run-benchmarks.sh
```

The script runs `BenchmarkRunner` through the `run-benchmarks` execution of
the exec plugin, which only runs when named. The runner first loads every
implementation in its own JVM, records which ones load (and why the others do
not), measures compression ratios, and checks that each implementation
reproduces the inputs. Then it runs JMH once for each valid combination of
suite, algorithm, implementation and direction, and writes to
`target/benchmark-results`:

- `results.json`: JMH's JSON results, which JMH tooling can read;
- `results.csv`: one line per benchmark, with throughput in MB/s of
  uncompressed data, its 99.9% confidence half-interval, and the ratio;
- `results.md`: tables per suite and algorithm, with Java's throughput as a
  percentage of the JNI codec's and of the fastest other implementation's.

Options are passed as `--name=value`, lists separated by commas:

| Option | Default | Meaning |
|---|---|---|
| `--suites` | `KERNEL,HBASE` | which benchmark classes to run |
| `--algorithms` | all | `SNAPPY,LZ4,LZO,ZSTD_NEG5,ZSTD_1,ZSTD_3,ZSTD_5,ZSTD_6,ZSTD_7,ZSTD_9,ZSTD_16,BZIP2,BROTLI_1,BROTLI_5,BROTLI_6` |
| `--impls` | all | `JAVA,JNI,HADOOP,JNI_STREAM,JAVA_DIRECT,JAVA_MIXED,JAVA_STREAM,JAVA_FRAMES,JAVA_FRAMES_STREAM,JAVA_FROM_HADOOP,JAVA_FROM_HADOOP_STREAM,NATIVE,NATIVE_REGION_COPY,NATIVE_DIRECT_COPY,NATIVE_DIRECT` |
| `--inputs` | all | input classes, see below |
| `--directions` | both | `COMPRESS,DECOMPRESS` |
| `--tiers` | the JVM's highest | tiers of the Java codecs to measure, `8,17,21`, each in its own forks |
| `--forks` | 2 | JMH forks per benchmark |
| `--threads` | 1 | benchmark threads per fork, each with its own state; throughput is their sum |
| `--warmup-iterations`, `--warmup-time` | 4, 1000 ms | JMH warmup |
| `--iterations`, `--time` | 5, 1000 ms | JMH measurement |
| `--jvm-args` | `-Xms1g,-Xmx1g` | options for the forked JVMs |
| `--variants` | 1 | how many distinct inputs of each class one operation goes through, one or more counts, see below |
| `--prof` | none | JMH profilers separated by `+`, each a name with its options after a colon as on JMH's command line, for example `gc`, `stack`, `perfnorm+perfasm:top=5` or `async:libPath=/path/to/libasyncProfiler.so;event=cycles` |
| `--output` | `target/benchmark-results` | where to write results |
| `--echo` | off | also print the CSV and JSON to standard output |
| `--plan` | off | print what loads, the ratios and the planned runs, and stop |

With the defaults each benchmark takes about 20 seconds and the whole suite
about 300 benchmarks, so a full run takes one to two hours. Restrict
`--algorithms` or `--suites` for a quicker answer.

## What is measured

Algorithms: SNAPPY, LZ4, LZO, ZSTD at levels -5, 1, 3 (the default), 5, 6, 7, 9 and
16, BZIP2, and BROTLI at qualities 1, 5 and 6 (the default). For sources of up to 128 KiB, such as 64 KiB HFile blocks, the
reference parameter table selects the fast strategy at levels -5 and 1, double
fast at 3, greedy at 5, lazy at 6, lazy2 at 7 and 9, and btultra at 16. Sources
of up to 16 KiB, such as WAL values and RPC cell blocks, select lazy at 5,
lazy2 at 6 and 7, btlazy2 at 9 and btultra2 at 16. Both HBase codecs give the
source size: each compresses a whole buffer in one call. At level 3 the Java
codec uses its original double fast compressor; at other levels it follows the
reference strategies and parameters. For BROTLI the JNI implementation is
Brotli4j, which writes the reference output, and the Java implementation
compresses at qualities 5 and 6, with a window of 22 bits, and decompresses at
every quality.

Implementations:

| Name | What it is |
|---|---|
| JAVA | HBase's Java code in `hbase-compression-java` |
| JNI | the library-backed codecs: snappy-java, lz4-java, zstd-jni |
| HADOOP | Apache Hadoop's codec for the algorithm, where it loads |
| JNI_STREAM | the zstd-jni codec with its ByteBuff decompression turned off (HBase path only) |
| JAVA_STREAM | the Java codec with its ByteBuff decompression turned off, so HFile blocks go through the stream path (HBase path only) |
| JAVA_FRAMES | the Java Zstandard codec configured to write plain Zstandard frames, decompressing its own output instead of the reference output (HBase path, ZSTD only) |
| JAVA_FRAMES_STREAM | JAVA_FRAMES with ByteBuff decompression turned off (HBase path, ZSTD only) |
| JAVA_FROM_HADOOP | the Java Zstandard codec decompressing the output of Hadoop's ZStandardCodec, which needs Hadoop's native library, instead of the reference output (HBase path, ZSTD only, decompression only) |
| JAVA_FROM_HADOOP_STREAM | JAVA_FROM_HADOOP with ByteBuff decompression turned off |
| JAVA_DIRECT | JAVA through its ByteBuffer API, with direct buffers on both sides (kernel only) |
| JAVA_MIXED | JAVA through its byte array API, after setup has run it through both its byte array API and its direct buffer API for three seconds, so the measured code is compiled for both kinds of memory, as in a server that uses both (kernel only) |
| NATIVE | the native kernels of `hbase-compression-native` through JNI, behind HBase's adapters (`Lz4NativeCodec` on the HBase path), with the binding's default array access (LZ4 only) |
| NATIVE_REGION_COPY | NATIVE with the JNI binding copying array regions in native code instead of critical array access |
| NATIVE_DIRECT_COPY | NATIVE with the JNI binding copying arrays through per-thread direct buffers |
| NATIVE_DIRECT | the native kernels through their direct buffer methods, on direct buffers (kernel only) |

The native implementations need the native library of `hbase-compression-native` for the
platform, built with its `native` profile or supplied with `-Dnative.prebuilt.dir`; without it
they report themselves unavailable, and on the HBase path they never fall back to the Java kernels.

Two suites:

- **Kernel** (`KernelBenchmark`): one buffer compressed, or one compressed
  buffer decompressed, per operation, calling each implementation as directly
  as it allows, on heap byte arrays. For HADOOP this is the codec's
  `Compressor` and `Decompressor` for one buffer, which is the work the block
  streams ask of them.
- **HBase path** (`HBasePathBenchmark`): the same data through the code HBase
  runs, with the implementation's codec class configured for the algorithm in
  `Compression.Algorithm`:
  - block inputs go through `HFileBlockDefaultEncodingContext` and
    `HFileBlockDefaultDecodingContext`, which the HFile block writer and reader
    use. Reading takes the ByteBuff decompression path when the codec has one.
    Read buffers are direct, as with the region server's buffer pool.
  - WAL values go through one long-lived compression stream that is flushed
    after every value, and one long-lived decompression stream, as WAL value
    compression does.
  - the RPC cell block goes through a codec stream created for each block with
    pooled compressors, as the RPC cell block builder does.

Decompression benchmarks of an algorithm all read the output of one reference
implementation (JNI where there is one, otherwise JAVA), so every decoder does
the same work. Each benchmark checks at setup that it reproduces the input from
that data and that the reference implementation reproduces the input from its
own compressed output. The compression ratio is reported for each
implementation's own output.

Exceptions in the HBase path suite: the Zstandard implementations that write
plain Zstandard frames decompress their own output at the same level instead of
the reference output. They are Hadoop's ZStandardCodec, which reads that
format, and JAVA_FRAMES and JAVA_FRAMES_STREAM, which measure the Java codec
reading plain Zstandard frames, which it writes when configured to.

Throughput is reported in MB/s (10^6 bytes) of uncompressed data.

## Inputs

All inputs are generated in code from fixed seeds, so they are identical on
every run. Nothing is downloaded. See `Inputs.java`.

| Input | Size | Description |
|---|---|---|
| BLOCK_KV | ~64 KiB | An unencoded HFile data block, HFile v3 layout with tags length and memstore timestamp per cell, filled until it reaches 64 KiB as the writer does. One family, as in a store file, with eight qualifiers. |
| BLOCK_FAST_DIFF | ~47 KiB | The cells of BLOCK_KV encoded with the FAST_DIFF data block encoding, as written when that encoding is on. |
| WAL_VALUES | ~64 KiB | About 840 cell values averaging 78 bytes, as WAL value compression sees them. |
| RPC_CELL_BLOCK | ~4 KiB | Cells of a few rows over three families, in KeyValueCodec framing. |
| INCOMPRESSIBLE | 64 KiB | Uniformly random bytes. |
| REPETITIVE | 64 KiB | One 47-byte text record repeated. |
| TINY | 128 B | Cell values, one buffer, for the fixed cost of a call. |

### Variants

By default an operation compresses or decompresses one input, the same one
every time. A decoder's branches then follow the same pattern on every
operation, and the branch predictor can learn the whole input, which flatters
decoders whose branches depend on the data. With `--variants=N` each operation
goes through N distinct inputs of the class in turn, through the same codec
objects, contexts, streams and output buffers, and throughput is computed from
their total size. The variants of a class are generated in sequence from the
same seeded source: successive HFile blocks of one file (and their FAST_DIFF
encodings), further values of the same WAL, further cell blocks of the same
rows, more random bytes, or another record repeated. Variant 0 is the input of
the default mode. On the HBase path the WAL variants are written through the
same compression stream and read through the same decompression stream, as one
longer WAL would be.

Choose N so that the compressed inputs plus one output buffer stay within the
L2 cache (for example 16 for the 64 KiB inputs, about 400 KB of ZSTD_1 data
plus a 64 KiB output), so that the mode measures branch prediction rather than
cache misses.

### Collector pressure

With `-Dhbase.compress.benchmark.allocThreads=N` in `--jvm-args`, the kernel suite runs N
background threads that allocate garbage (1 to 64 KiB arrays, about 64 MB kept live per thread)
during each trial, and prints the allocation rate they achieved at its end. Add a GC log, for
example `-Xlog:gc:file=gc-%p.log`, to see the pauses.

### Writer

Decompression reads the output of the algorithm's reference implementation
(the library-backed codec where there is one). To measure the decoding of data
written by another implementation, for example HBase's Java codec, pass
`--jvm-args=...,-Dhbase.compress.benchmark.writer=JAVA`. Setup still checks
every direction against the reference implementation.

The cells have row keys with a long shared prefix (`t042/u0001234567`),
timestamps that mostly agree within a row, and values of mixed types and sizes:
8-byte counters and epoch timestamps, short decimal numbers, status strings,
names and e-mail addresses made of words, JSON-like documents of 150 to 1500
bytes, and random byte strings of 16 to 200 bytes (hashes, identifiers,
ciphertext). The words come from a generated vocabulary with a skewed
frequency, so text compresses roughly as natural text does. In multi-family
inputs the columns are spread over three families.

## Caveats

- Results depend on the CPU, the JDK and the operating system. Numbers from a
  virtual machine are useful only relative to each other.
- For Zstandard, JAVA measures the level compressor at every level, as HBase's
  Java Zstandard codec uses it.
- Hadoop's Snappy and LZ4 codecs are built on snappy-java and lz4-java, not on
  libhadoop. Hadoop's Zstandard codec needs a libhadoop built with zstd
  support, and LZO is not part of Hadoop at all; when these do not load, the
  report says so.
- bzip2 is a stream format. Both bzip2 codecs do their work in the streams they
  create, so the kernel suite measures BZIP2 through the codec's streams, one
  stream per buffer, rather than through a compressor and decompressor.
  Without Hadoop's native library, Hadoop's BZip2Codec uses its pure Java
  streams, and it cannot provide the pooled compressor the HBase paths need,
  so on the HBase suite HADOOP BZIP2 loads only with the native library.
