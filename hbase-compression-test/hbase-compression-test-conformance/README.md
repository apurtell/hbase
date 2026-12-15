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

# Compression codec conformance suite

This module checks that the pure Java codecs in `hbase-compression-java` interoperate
with the codecs HBase deployments use today. It holds tests only and is not shipped.

## The claim

For each algorithm (SNAPPY, LZ4, LZO, ZSTD, BZIP2), the Java codec reads what every existing
codec of the same format writes, and every existing codec reads what the Java codec writes,
wherever the existing codecs interoperate with each other. This holds on every surface through
which HBase uses a codec, for every corpus item the surface takes (some surfaces and codecs take
a subset of the corpus, to bound run time; the report lists each reduction).

"Wherever the existing codecs interoperate with each other" matters. The suite does not assume
how the existing codecs relate to each other. It measures it in the same run. Where existing codecs
fail with each other, the failure is reported as a fact about them, with the reason, and is not
counted against the Java codec. The Java readers get no such allowance: they must read every
item from every writer of a format they read.

ZSTD has two formats. HBase's default ZSTD codec class (`Compression.ZSTD_CODEC_CLASS_DEFAULT`)
is Hadoop's `ZStandardCodec`, which writes plain Zstandard frames. The zstd-jni `ZstdCodec` and the
earlier aircompressor `ZstdCodec` write HBase's block stream framing. The Java `ZstdCodec` reads
both formats, and writes the block stream framing by default or plain frames when configured to;
the zstd-jni codec reads both formats (see "Zstandard: both formats" below). So for ZSTD the claim
covers both: the Java codec reads what Hadoop's codec, the zstd-jni codec and the earlier
aircompressor codec write; the zstd-jni and earlier aircompressor codecs read what it writes by
default; and Hadoop's codec and the zstd-jni codec read what it writes when configured to write
frames. The cells with Hadoop's codec need the Hadoop native library; golden vectors written by
Hadoop's codec cover its output on hosts without it. Which codec is the ZSTD default is a separate
decision, and this suite does not change it.

For LZO the evidence is narrower. HBase's default LZO codec class as of commit 84030cd235a was
`hadoop-lzo`'s `LzoCodec`, which cannot take part in the live matrix (see below). The only existing
LZO codec in the live matrix is the earlier aircompressor codec, which shares its lineage with the
Java codec. Reading `hadoop-lzo`'s output is shown instead by golden vectors that `hadoop-lzo`
wrote, which the Java codec must read (see the golden vectors). The other direction, `hadoop-lzo`
reading the Java codec's output, is not checked by the suite's runs.

For BROTLI the existing codec is HBase's Brotli4j codec, the default BROTLI codec class, which needs
Brotli4j's native library. The suite runs Brotli4j on every surface, at every quality and at the
smallest, a middle and the largest window, and the Java codec must read every item Brotli4j
writes, as well as golden vectors Brotli4j wrote. The Java codec writes at quality 6 on every
surface, and as writer at quality 5 and at the same three windows, and Brotli4j must read what it
writes. Where the native library does not load, the cells with Brotli4j are skipped; the Java codec
still writes and reads its own output, and reads the golden vectors.

## The codecs

"Today's codecs" are the codecs that HBase as of commit 84030cd235a, with Hadoop 3.4.3, uses or
offers for each `Compression.Algorithm`:

| Algorithm | Java codec under test | Existing codecs |
|---|---|---|
| SNAPPY | `pure.SnappyCodec` | HBase's earlier aircompressor codec on upstream aircompressor 2.0.3 (`airlift`); `xerial.SnappyCodec` (snappy-java); Hadoop `SnappyCodec` |
| LZ4 | `pure.Lz4Codec` | `airlift`; `lz4.Lz4Codec` (lz4-java); Hadoop `Lz4Codec`, plain and with LZ4 HC |
| LZO | `pure.LzoCodec` | `airlift`; `hadoop-lzo` through golden vectors only (see below) |
| ZSTD | `pure.ZstdCodec`, writing the block stream framing (its default) and configured to write frames, each at level 3 and as writer at levels -5 to 22 | `airlift`; `zstd.ZstdCodec` (zstd-jni) at level 3 and at levels -5 to 22; Hadoop `ZStandardCodec` (native) at level 3 and as writer at levels -5 to 22 |
| BZIP2 | `pure.BZip2Codec`, at block size 9 and as writer at block size 1 | Hadoop `BZip2Codec` in pure Java mode, and in native mode at block sizes 9 and 1 |
| BROTLI | `pure.BrotliCodec`, at quality 6 and as writer at quality 5 and windows 10, 16 and 24 | `brotli.BrotliCodec` (Brotli4j) at quality 6, and as writer at qualities 0 to 11 and windows 10, 16 and 24 |

Notes on the existing codecs, all established by running them, not by reading their
documentation:

- `airlift` is a copy, under `src/test/java/.../conformance/airlift`, of the HBase aircompressor
  codec classes as they were before `hbase-compression-java` carried its own copy of the
  codec library. The copy runs on the upstream `io.airlift:aircompressor` 2.0.3 artifact. Only the
  package differs, plus one change: like the Java codecs, the reference compressor does not
  implement HBase's `CanReinit`. Its `reinit(Configuration)`, required by Hadoop's `Compressor`
  interface, only resets the compressor.
- In Hadoop 3.4.3, `SnappyCodec` is built on snappy-java and `Lz4Codec` on lz4-java. Neither uses
  libhadoop, so both always run.
- Hadoop `ZStandardCodec`, HBase's default ZSTD codec class, needs libhadoop. It writes one plain
  Zstandard stream, not the block stream framing that HBase's zstd-jni and earlier aircompressor
  `ZstdCodec`s write, so it is listed as a different format. Pairs whose reader does not declare
  the writer's format are tried as expected-incompatible on a few small items: Hadoop's codec
  reading the block stream framing, and the earlier aircompressor codec reading frames. The Java
  and zstd-jni codecs read both formats, so they are expected to read every writer.
- Hadoop `BZip2Codec` in pure Java mode cannot be used through `Compression.Algorithm`. Its
  placeholder compressor and decompressor throw `UnsupportedOperationException` from `finished()`
  (and `end()`; their `reset()` does nothing), and `Compression.Algorithm` calls `finished()` on
  every compressor and decompressor it takes from the pool. So on
  the HFile block and WAL value surfaces it is reported as n/a, with that reason, and
  `TestBZip2Conformance` checks that the reason still holds. It is tested on the codec stream
  and RPC surfaces.
- Block stream readers need a buffer at least as large as the writer's chunks. With a 64 KiB
  reader buffer and a 256 KiB writer buffer, every existing reader fails on chunks larger than its
  buffer, including chunks written by its own codec. The Java readers read those chunks too.
- Hadoop has no Brotli codec. HBase's `brotli.BrotliCodec` writes HBase's block stream framing,
  with one complete Brotli stream per chunk. It needs Brotli4j's native library, which Brotli4j
  ships for some platforms only; the report records whether it loaded.
- `hadoop-lzo` is not in the live matrix. It is licensed under the GPL, so it cannot be a
  dependency of an Apache project, even at test scope. Its output is covered by golden vectors
  instead; see the claim for what that does not show.

## The surfaces

Each surface goes through the classes HBase itself uses:

| Surface | What it exercises |
|---|---|
| `STREAM` | the codec's block compression stream and decompression stream, as created by the codec, with the default buffer of 256 KiB |
| `STREAM_PIECEWISE` | the same, with writes and reads of 1 to 8191 bytes |
| `STREAM_BUFFER_64K` | the same, with a non-default 64 KiB buffer on both sides |
| `STREAM_W64K_R256K`, `STREAM_W256K_R64K` | the same, with different writer and reader buffers |
| `HFILE_BLOCK` | HFile blocks, through `HFileBlockDefaultEncodingContext` and `HFileBlockDefaultDecodingContext`, decompressing through the stream |
| `HFILE_BLOCK_BYTEBUFF` | the same, decompressing through the codec's `ByteBuffDecompressor` into direct buffers |
| `HFILE_BLOCK_BYTEBUFF_MULTI` | the same, with input and output split over several direct buffers |
| `WAL_VALUE` | WAL value compression, through the WAL `CompressionContext` value compressor |
| `RPC_CELL_BLOCK` | RPC cell blocks, through the RPC `CellBlockBuilder` with `KeyValueCodec` |

The block stream and ByteBuff surfaces do not apply to bzip2. Writer variants that differ only in
settings, such as Zstandard levels, run only on the codec stream surfaces. The other surfaces take
compressors from HBase's codec pool, which is shared by every configuration of a codec class.

## The corpus

`Corpus` generates about 16.5 MB in 97 items. Generation is deterministic: fixed seeds, no clock,
nothing that depends on the host. Each item has a stable name. Its length and SHA-256 are recorded
in `src/test/resources/conformance/corpus-manifest.tsv`, and `TestCorpus` checks them. The items:

- sizes around every framing and buffer boundary: empty, one byte, powers of two, and one less
  and one more than each block stream maximum (B/6+32 overhead, Hadoop LZ4's B/255+16, zstd-jni's
  compressBound) at 64 KiB and 256 KiB buffers, plus multiples of them and 1,000,000 bytes;
- zeros, one repeated byte, short and long period repeats, random data, low entropy symbols,
  skewed distributions;
- text: a byte-for-byte copy of `hbase-default.xml` from this repository as of commit
  028de4a4366, kept under `src/test/resources/conformance/text/`, and tiled text;
- HBase data: HFile data blocks with and without tags, with FAST_DIFF and PREFIX encoding, and
  with cells larger than a chunk; WAL values and WAL edit cells; RPC cell blocks;
- format probes: matches at the maximum offset and length, incompressible data around 64 KiB, and
  inputs that select Zstandard raw, RLE and compressed blocks, repeated offsets and literal-heavy
  sequences;
- bzip2: long runs, repetitive input, and sizes one below, at and one above the block limit for
  block sizes 1 and 9.

## Golden vectors

The live matrix runs only the codecs that load on the test host. The golden vectors cover the
rest. They are output written by today's codecs, committed under
`src/test/resources/conformance/golden/`:

- stream vectors: a few corpus items, compressed by every existing codec of a format the Java codec
  reads (plus zstd-jni at levels 1 and 19, and Brotli4j at qualities 1 and 11), and one item written
  with a 64 KiB buffer. Hadoop's `ZStandardCodec` is the exception: its vectors are kept apart (see
  "Zstandard: both formats");
- one small complete HFile per algorithm with tags and no encoding, and one without tags with
  FAST_DIFF, written by the HFile writer;
- one small WAL per algorithm, with WAL compression and value compression, written by the WAL
  writer;
- for LZO, the same stream, HFile and WAL vectors written by `hadoop-lzo`, under
  `golden/lzo/hadoop-lzo/`.

The HFiles and WALs are written by the codec that HBase used by default for the algorithm as of
commit 84030cd235a, where that codec can be used here. Otherwise they are written by the existing
codec HBase provides: Hadoop's codecs for SNAPPY and LZ4, `airlift` for LZO, and Hadoop's native
bzip2 for BZIP2, and Brotli4j for BROTLI. ZSTD is the exception: in this set its HFiles and WAL are
written by zstd-jni, in the block stream framing, and those of the default, Hadoop's
`ZStandardCodec`, which writes plain frames, are in a separate set with its own manifest, described
under "Zstandard: both formats".

`TestGoldenVectors` reads every vector with the Java codec: stream vectors through the stream,
HFiles through `HFile.createReader` with ByteBuff decompression on and off, and WALs through
`WALFactory.createStreamReader`. Their plain content is regenerated and compared, by SHA-256, with the manifest. As in the live matrix,
each HFile and WAL read and write checks that the algorithm uses the intended codec class, and the
HFile reads check that ByteBuff decompression is taken exactly when it is on and the codec supports
it.

`golden/manifest.tsv` records, for each vector: the algorithm, the producing codec and its class,
the library and version, the framing and the surface it went through, the parameters, the plain
content, and the length and SHA-256 of both the plain and the compressed bytes. It also records
the environment the vectors were generated in.

The vectors were generated with the Hadoop native library loaded, so they include Hadoop's
native bzip2 output. To regenerate them:

```
M=hbase-compression-test/hbase-compression-test-conformance
mvn test -pl $M -Dtest=GoldenVectorGenerator -Dconformance.golden.generate=true \
  -Dconformance.export.dir=$PWD/$M/src/test/resources/conformance
```

Run this with libhadoop on `LD_LIBRARY_PATH`, as described below. Vectors whose producer cannot load
are not written, and the run logs which. To write the vectors of some algorithms only, add
`-Dconformance.golden.generate.algorithms=` with a comma separated list of algorithms: the committed
rows of the other algorithms are kept in the manifest unchanged, and the environment of the new
vectors is added to its header. The BROTLI vectors were written that way, with
`-Dconformance.golden.generate.algorithms=BROTLI`, on Linux x86-64. Production is deterministic: the
HFile creation time and the WAL write times are fixed. `TestGoldenVectorsReproducible` produces
every vector again with whatever producers are available. Vectors of pure Java producers (`airlift`
and Hadoop's pure Java bzip2) must be byte-identical on any platform. The output of producers backed
by native code (snappy-java, lz4-java, zstd-jni and Hadoop's native bzip2) can differ between
platforms and native library versions and still be valid: snappy-java, for example, writes different
bytes on macOS aarch64 than on Linux aarch64. For those, today's output must decode with the Java
codec to the vector's plain content, and a difference in bytes is listed in the report, not failed.
The vectors of Hadoop's native `ZStandardCodec` are produced again under the same rule, by
`TestHadoopZstdGolden`.

The `hadoop-lzo` vectors have their own manifest, `golden/lzo/hadoop-lzo/manifest.tsv`, which
records the `hadoop-lzo` build that wrote them, the liblzo2 version it loaded, and the platform.
`TestHadoopLzoGoldenVectors` reads them with the Java codec, as `TestGoldenVectors` reads the
others, and does not need `hadoop-lzo`. `TestGoldenVectorsReproducible` does not produce them
again. To regenerate them, supply a `hadoop-lzo` build to that run only: its jar on the test class
path, its native libraries (libgplcompression and liblzo2) on the library path, and its version and
commit, which `hadoop-lzo` does not report at run time, in a system property:

```
M=hbase-compression-test/hbase-compression-test-conformance
LD_LIBRARY_PATH=/path/to/hadoop-lzo/native \
  mvn test -pl $M -Dtest=GoldenVectorGenerator#generateHadoopLzo \
  -Dconformance.golden.generate.hadoop-lzo=true \
  -Dconformance.golden.hadoop-lzo.build='<version> at commit <commit>, built with <JDK> against liblzo2 <version>, <platform>' \
  -Dmaven.test.additionalClasspath=/path/to/hadoop-lzo.jar \
  -Dconformance.export.dir=$PWD/$M/src/test/resources/conformance
```

Never add `hadoop-lzo` to a pom, at any scope.

## Negative controls

`TestNegativeControl` checks that the suite would notice a problem. A golden vector with one byte
changed, or truncated, must be reported. In the live matrix, a reader that returns one wrong byte
and a writer that writes one must fail their cells.

## Running

Default run, without the Hadoop native library:

```
mvn test -pl hbase-compression-test/hbase-compression-test-conformance
```

The Hadoop native codecs (Hadoop's native Zstandard and bzip2) cannot load, so their cells are
reported as skipped, never as passed. `testAllCodecsLoaded` is also skipped in the test results,
with the list of missing codecs.

With the Hadoop native library, put the directory that holds libhadoop and its dependencies on
the library path. For example, with a Hadoop 3.4.3 distribution:

```
LD_LIBRARY_PATH=$HADOOP_HOME/lib/native \
  mvn test -pl hbase-compression-test/hbase-compression-test-conformance
```

The report then shows the Hadoop native library as loaded, with the codecs it provides.

The Java codecs have implementation tiers for Java 8, 17 and 21 (see the README of
`hbase-compression-java`), and one build tests every tier the JVM supports. The default
test executions test the highest tier, and the tier executions run the suite again with each lower
tier forced through the system property `hbase.io.compress.pure.tier`: tier 8 always,
and tier 17 on JDK 21 or later. `-Dconformance.tier=<tier>` forces a tier in the default
executions too.

Each test class checks, before it runs, that the codecs selected the tier the execution tests,
and fails otherwise. The codecs must be loaded from their multi-release jar: from a class
directory, as with `mvn test` over both the codec module and this one, the multi-release overlay
does not apply and only tier 8 is available, so the suite refuses to run, with a message saying
why. Install the codec module first and run this module on its own, as above, or run `mvn verify`
or `mvn install` over both.

## Reading the report

Each run writes `target/conformance/report-tier-<tier>.md` for each tier tested, where `<tier>` is
the tier the codecs selected. The report starts with the environment: the tier, how it was chosen
and the jar the codecs came from, JVM, OS, the Hadoop version and whether
libhadoop and its codecs loaded, and the versions of snappy-java, lz4-java, zstd-jni and
aircompressor. Then come the totals and one section per algorithm. Each section has:

- a table of the codecs: role (new or existing), class, settings, format, library, and why it did
  not load, if it did not;
- one row per cell, that is per writer, reader and surface, with the number of items and bytes,
  the result, and details;
- notes, including every reduction of the item set and every established incompatibility among
  the existing codecs.

The results are:

- `pass`: every item decompressed to its original bytes;
- `FAIL`: at least one item did not, and the detail names up to three of them with the error;
- `skipped`: the writer or reader could not be loaded here, with the reason;
- `expected-incompatible`: either the two codecs write different formats and every item tried
  failed, or, for an existing reader, the items listed also fail with the existing writers of its
  format. In a cell where only some items are expected to fail, those items are reported in a
  separate row.
- `n/a`: the surface does not apply to the codec, with the reason.

Sections for the golden vectors follow, with one row per producer, reader and kind of vector, and
for the Zstandard probes of `TestZstdHadoopCompatibility`, with one row per probe and reader.

## Byte identity

Interoperability is about reading. The suite does not require that the Java codecs write the same
bytes as the existing codecs. For Snappy, LZ4 and LZO, encoders legitimately differ, and the suite
never compares their output.

For Zstandard, byte identity with the reference implementation is a property of the level
compressor. `TestZstdLevelCompressor`, in `hbase-compression-test-java`, checks every
level against zstd-jni 1.5.7, and this suite does not repeat that check. The exception is level 3,
the default. At level 3 the codec uses the original aircompressor compressor, whose output is valid
but not byte-identical to the reference, so codec output at level 3 is not identical to zstd-jni's.

For bzip2, `TestBZip2Conformance` measures, for a set of items, whether the Java codec writes the
same bytes as Hadoop's pure Java codec and, with libhadoop, its native codec. It records the result
in the report and asserts nothing.

## Zstandard: both formats

The Java Zstandard codec reads both Zstandard formats in use, and writes either. Hadoop's
`ZStandardCodec` writes a plain Zstandard stream, a sequence of frames. The zstd-jni codec writes
Hadoop's block stream framing, and reads both formats; it reads frames without a dictionary. The
Java codec writes the block framing by default, and plain frames with
`hbase.io.compress.zstd.format=frame`, for interoperation with data written by Hadoop's codec, once
every reader of the data reads both formats. On every path both codecs detect the format from the
first four bytes: the frame magic number or a skippable frame magic number means frames, and
anything else is the length of the first block.

In the matrix, the ZSTD codecs are:

- `java`, writing the block framing, its default, and `java-frame`, configured to write frames.
  Both read both formats. As writers they are expected to interoperate with every reader of the
  format they write: `java` with zstd-jni and `airlift`, and `java-frame` with Hadoop's codec.
- `java@<level>` and `java-frame@<level>`, writers at the levels of the other variants.
- `hadoop@<level>`, Hadoop's codec as a writer at those levels, beside `hadoop` at level 3.

A codec declares the format it writes and may declare other formats it reads. A pair is expected
to interoperate when the reader reads the writer's format. Pairs that are not, such as Hadoop's
codec reading the block framing or `airlift` reading frames, are tried on the stream surface and
must fail. On every surface the matrix covers these directions: Hadoop writes, and the Java codec
and zstd-jni read; the Java codec, configured to write frames, writes, and Hadoop and zstd-jni
read; zstd-jni writes the block framing and the Java codec reads; and the Java codec writes the
block framing, its default, and zstd-jni reads. The pairs with Hadoop's codec need the Hadoop
native library.

Golden vectors written by Hadoop's native codec are in
`src/test/resources/conformance/golden/hadoop-zstd/`, with their own manifest: codec streams at
levels 1, 3, 19 and 22, two small HFiles and a WAL with value compression. They are written as the
other golden vectors are, so they cover Hadoop's output on hosts without the native library.
`TestHadoopZstdGolden` reads them with both Java variants and, where its native library loads, with
the zstd-jni codec: codec streams through the codec streams
and through the HFile block contexts, with stream and ByteBuff decompression; HFiles through the
HFile reader with ByteBuff decompression off and on; the WAL through the WAL reader. Where the
native library loads, it also produces them again with Hadoop's codec. Hadoop's codec is backed by
native code, so, as for the other golden vectors of such producers, today's output must decode
with the Java codec to the vector's plain content, and a difference in bytes is listed in the
report, not failed. To generate them again, with the native library on the library path:

```
M=hbase-compression-test/hbase-compression-test-conformance
mvn test -pl $M -Dtest=HadoopZstdGoldenGenerator -Dconformance.golden.hadoop-zstd.generate=true \
  -Dconformance.export.dir=$PWD/$M/src/test/resources/conformance
```

`TestZstdHadoopCompatibility` reads a set of probes with both Java variants and, where the native
library loads, with Hadoop's codec: concatenated, skippable and empty frames; empty, truncated and
trailing input; checksums; a frame that needs a dictionary; and block framing, including a block
whose length field starts with three bytes of the frame magic number, an empty block, a chunk of
length zero, and lengths at and above the limit that makes detection exact. Each probe states
what each reader must do, and the report shows what it did. The readers differ on purpose in two
places: Hadoop's codec fails on empty input, where the Java codec returns no data, as block
framing readers do; and only the Java codec reads the block framing. The same test records how
Hadoop's codec frames its output, and checks that the Java codec frames its output the same way
where HBase depends on it: one frame per finish, an empty frame for a finish with no data, nothing
written on flush, and writes after a finish refused until the stream is reset.

Neither the Java codec nor Hadoop's uses Zstandard dictionaries. Data written by zstd-jni with
`hbase.io.compress.zstd.dictionary` set is not readable by either.

## Not covered

- `hadoop-lzo` in the live matrix, because it is GPL licensed (see above). The Java codec's reading
  of its output is covered by golden vectors; `hadoop-lzo`'s reading of the Java codec's output is
  not covered.
- Brotli without Brotli4j's native library: only the Java codec runs, writing and reading its own
  output and reading the golden vectors.
- Writing Brotli with the Java codec at qualities other than 5 and 6, which it writes at the nearest
  of the two. That the Java codec writes the same bytes as Brotli4j at qualities 5 and 6 is checked
  by the Java codec module's tests, not by this suite.
- Zstandard dictionaries: zstd-jni's codec supports a dictionary
  (`hbase.io.compress.zstd.dictionary`), and the Java codec does not. Data written with a
  dictionary is not readable by the Java codec.
- Other operating systems and architectures, other Hadoop versions, and other versions of the
  native libraries than the ones recorded in the report.

## Run time

A run takes about a minute per tier on a recent aarch64 machine, with or without the native library.
To bound run time, Zstandard writers at levels 6 and 9 compress only items of up to 256 KiB + 1, and
those at levels 13 and above only items of up to 64 KiB + 1. Brotli writers at qualities 7 to 9
compress only items of up to 256 KiB + 1, and those at qualities 10 and 11 only items of up to
64 KiB + 1. bzip2 skips the larger block stream boundary items. Each reduction is listed in the
report.
