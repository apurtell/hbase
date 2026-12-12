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

## What is measured

Algorithms: SNAPPY, LZ4, LZO, and ZSTD at levels 1, 3 (the default) and 9.

Implementations:

| Name | What it is |
|---|---|
| JAVA | HBase's Java code in `hbase-compression-java` |
| JNI | the library-backed codecs: snappy-java, lz4-java, zstd-jni |
| HADOOP | Apache Hadoop's codec for the algorithm, where it loads |
| JNI_STREAM | the zstd-jni codec with its ByteBuff decompression turned off (HBase path only) |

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

Throughput is reported in MB/s (10^6 bytes) of uncompressed data.

## Inputs

All inputs are generated in code from fixed seeds, so they are identical on
every run. Nothing is downloaded. See `Inputs.java`.

| Input | Size | Description |
|---|---|---|
| BLOCK_KV | ~64 KiB | An unencoded HFile data block, HFile v3 layout with tags length and memstore timestamp per cell, filled until it reaches 64 KiB as the writer does. One family, as in a store file, with eight qualifiers. |
| BLOCK_FAST_DIFF | ~30 KiB | The cells of BLOCK_KV encoded with the FAST_DIFF data block encoding, as written when that encoding is on. |
| WAL_VALUES | ~64 KiB | About 800 cell values, as WAL value compression sees them. |
| RPC_CELL_BLOCK | ~4 KiB | Cells of a few rows over three families, in KeyValueCodec framing. |
| INCOMPRESSIBLE | 64 KiB | Uniformly random bytes. |
| REPETITIVE | 64 KiB | One 47-byte text record repeated. |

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
- HBase's Java Zstandard compressor offers only the default level, so at levels
  1 and 9 JAVA is measured for decompression only.
- Hadoop's Snappy and LZ4 codecs are built on snappy-java and lz4-java, not on
  libhadoop. Hadoop's Zstandard codec needs a libhadoop built with zstd
  support, and LZO is not part of Hadoop at all; when these do not load, the
  report says so.
