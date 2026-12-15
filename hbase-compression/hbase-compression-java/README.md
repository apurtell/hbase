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

# hbase-compression-java

Pure Java implementations of the LZ4, LZO, Snappy and Zstandard codecs, derived from
[aircompressor](https://github.com/airlift/aircompressor), with HBase codec glue, and a pure Java
Brotli codec (see [Brotli](#brotli)).

The `hbase-compression-aircompressor` module and its codec classes, in
`org.apache.hadoop.hbase.io.compress.aircompressor`, remain available unchanged.

## Implementation tiers

The performance critical code exists in up to three implementations, each limited to the Java
class library of one Java release:

| Tier | Runs on      | May use                         | Packaged in                |
|------|--------------|---------------------------------|----------------------------|
| 8    | Java 8+      | the Java 8 class library        | the base of the jar        |
| 17   | Java 17+     | any API up to Java 17           | `META-INF/versions/17`     |
| 21   | Java 21+     | any final API up to Java 21     | `META-INF/versions/21`     |

Tier 21 excludes preview and incubator APIs. The jar is a multi-release jar (`Multi-Release: true`
in its manifest), so a runtime never sees the classes of a release newer than its own.

What varies by tier:

* Memory access (`lib.MemoryAccess`). Tier 8 reads and writes multi-byte values in byte arrays
  with `sun.misc.Unsafe`, through `HBasePlatformDependent` from `hbase-unsafe`, as branch-2 does,
  after checking the index against the array, and uses the absolute `ByteBuffer` methods for
  buffers. Tier 17 uses byte array and byte buffer view `VarHandle`s.
* The kernels specialized for byte arrays: Snappy, LZ4 and LZO block compression and
  decompression, and the Zstandard Huffman literal and sequence decoding loops. Tier 8 counts LZO
  match lengths eight bytes at a time, where tier 17 uses `Arrays.mismatch`.

Tier 21 currently has the same implementations as tier 17: each tier 21 class extends its tier
17 class without changes. Everything else in the module exists once and is compiled for Java 8.

All tiers produce byte for byte the same compressed output.

### Selection

The tier is chosen once, when `lib.Tier` is initialized: the highest tier the running Java release
supports. Each concern that varies by tier is an internal type `T` with implementations named `T8`,
`T17` and `T21`, and resolves its implementation once, into a static final field, so there is no
per-call selection.

The system property `hbase.io.compress.pure.tier` (`8`, `17` or `21`) forces a lower
tier, for testing, benchmarking and diagnosis. A value higher than the runtime supports, or not a
tier, is ignored with a warning. A blank value counts as unset.

The system property `hbase.io.compress.pure.lz4.longFastMatches` (`true` or `false`)
selects one of two variants of the fast loop of the LZ4 byte array decoders, at every tier, for
testing and diagnosis: whether the fast loop also decodes matches of 19 to 40 bytes. Unset, the
decoders choose by platform: on aarch64 they do, elsewhere they do not, because on x86-64 the extra
code costs the rest of the loop registers. Both variants decode exactly the same way; the test
module runs the LZ4 tests with each, at each tier, on every platform. A blank value counts as
unset, and any other value is ignored with a warning.

The system property `hbase.io.compress.pure.lz4.wideFastCopies` (`true` or `false`)
selects in the same way whether that fast loop copies a fixed number of bytes whatever the lengths
(sixteen literal bytes and twenty-four match bytes) instead of choosing the number of eight byte
moves by the lengths. Unset, the decoders choose by platform and tier: on aarch64 at tiers 17 and
21 they do, because the tests on the lengths that the fixed copies replace are ones the branch
predictor cannot learn on real data; on x86-64 they do not, because there the extra moves cost the
rest of the loop registers, and at tier 8 they do not on any platform. When both properties are
in effect, the fast loop decodes two sequences per iteration and takes each token from the same
load as the offset before it.

If the classes of the chosen tier cannot be loaded, because the codec classes were not loaded from
the multi-release jar (for example from a build output directory, or from a jar repackaged
without its `META-INF/versions` entries), the codecs use the highest tier below it that loads.
A fallback to tier 8 on Java 17 or later is logged as a warning, because tier 8 is slower. A
fallback from tier 21 to tier 17 is logged at INFO, because jars built on JDK 17, and the
hbase-shaded jars, carry no tier 21 classes by design.

### Repackaging

A JVM uses the classes under `META-INF/versions` only when the jar's manifest has
`Multi-Release: true`. A tool that repackages this module into another jar, such as the
maven-shade-plugin or maven-assembly-plugin building an application's fat jar, typically writes a
new manifest without that attribute. The resulting jar still works, but the codecs then run tier 8
on every Java release, and log the warning above. To keep the faster tiers, either add
`Multi-Release: true` to the repackaged jar's manifest (and keep the `META-INF/versions` entries),
or depend on the hbase-shaded artifacts, whose build moves the tier 17 classes to the root of the
shaded jar.

### Building

The tier 8 sources are in `src/main/java`, the tier 17 sources in `src/main/java17` and the tier
21 sources in `src/main/java21`. The base is compiled with `--release 8`, tier 17 with
`--release 17`. Tier 21 is compiled with `--release 21` only when the build runs on JDK 21 or
later (profile `build-tier-21`); a build on JDK 17 produces a jar with tiers 8 and 17.

**Release builds must run on JDK 21 or later**, so that the released jar carries every tier. The
`release` profile enforces this for this module.

The tests in `hbase-compression-test/hbase-compression-test-java` run once at the
highest tier the test JVM supports and again with each lower tier forced, and check the jar's
layout. They test the packaged jar, so run them with `mvn verify` or `mvn install`. With
`-Djava8.home=<JDK 8 home>` they also run the tier 8 kernels on a Java 8 runtime.

### Adding a variant

To try a faster implementation of a concern for one tier:

1. Override the methods in that tier's class, for example `Lz4RawArrayDecompressor21`, or edit
   the tier's own class. Keep classes in `META-INF/versions` package-private and named after their
   tier, so that they never replace a class in the base of the jar.
2. Keep the code in a private static method behind the instance method, as the existing kernels
   do: the JIT compiler then compiles the hot loop as a static method with no receiver. With the
   loop in the instance method, some JVM runs compiled a markedly slower version of it.
3. Use only the APIs the tier allows; the compiler's `--release` setting enforces this.
4. Keep the output byte for byte the same as the other tiers'; the cross-tier tests check it.
5. Measure it against the tier below, forcing each tier with the system property. Keep it only
   if it is no slower.

A new concern needs an internal type with a static final `INSTANCE` field initialized by
`Tier.load`, an implementation per tier, and an entry in the tests' list of concerns.

Two limits of the tiered surface matter when planning variants:

* Only memory access and the byte array kernels listed above are tiered. The Zstandard generic and
  direct buffer decoding, the whole Zstandard compressor (`ZstdCompressInternal`, the block
  compressors and match finders), and the generic buffer paths of Snappy, LZ4 and LZO exist once,
  compiled for Java 8, and use the selected memory access. A variant of any of them first needs a
  new concern: an internal type, an implementation per tier, the static body shape above, and an
  entry in the tests' list of concerns and in the shaded jar check. That is a change of its own,
  not an edit of one class.
* Each tier 21 class extends its tier 17 class, so a change to a tier 17 class also changes tier
  21. Measure both tiers when changing tier 17.

## Zstandard tuning

`ZstdCodec` chooses its compression parameters by `hbase.io.compress.zstd.tuning`:

| Value | Parameters |
|-------|------------|
| `throughput` (default) | At levels 3 to 7, the settings of `lib.zstd.ZstdTuning.throughput`: faster compression for output a few percent larger than the reference implementation's at the same level. At every other level, the level's own parameters. |
| `reference` | The level's own parameters at every level: the same bytes as the reference implementation (1.5.7) at that level. |

Other values are refused. Measured on Graviton 2 (Neoverse-N1), 64 KiB HFile blocks without
encoding, 16 variants, Java 17 / Java 21: the speed of the throughput settings against the
level's own parameters (a timing probe), the Java codec's speed with them against zstd-jni's at
the same level (JMH, HFile blocks without encoding), and the largest increase in
total compressed size over the benchmark inputs (HFile blocks with and without FAST_DIFF, WAL
values, RPC cell blocks, incompressible and repetitive data) against the reference output:

| Level | Against the level's own | Against zstd-jni | Size increase |
|-------|-------------------------|------------------|---------------|
| 3 | 1.72 / 1.40 | 0.80 / 0.79 | 4.4% |
| 4 | 1.35 / 1.63 | 0.82 / 0.81 | 3.6% |
| 5 | 2.00 / 2.22 | 1.02 / 1.11 | 3.8% |
| 6 | 3.19 / 2.75 | 1.38 / 1.47 | 4.3% |
| 7 | 3.41 / 3.67 | 1.66 / 1.76 | 4.7% |

Levels 1 and 2 have no throughput settings: the fastest settings found within the same size
increase were only 1.04 and 1.05 to 1.07 times as fast as the level's own.

## Limits on chunks

The codecs write Hadoop's block stream framing: each write to a codec's output stream becomes one
or more chunks, and a chunk holds at most the buffer size of the writing codec of data
(`hbase.io.compress.<codec>.buffersize`, 256 KiB by default), whatever the size of the HFile block,
WAL value or cell block written. A reader holds one compressed chunk in memory, and decompresses a
chunk that does not fit its own buffer into a larger one, so it limits both, with a limit derived
from its own buffer size, in `ChunkLimits`:

| Limit | Value |
|-------|-------|
| What one chunk may decompress to | 256 times the buffer size, and at least 64 MiB |
| The length of one compressed chunk | That, a quarter more, and 1 KiB |

With the default buffer size a chunk may decompress to 64 MiB, 256 times the largest chunk a writer
with default settings produces. A lower buffer size does not lower the limits. To read data whose
writer used a buffer size above 64 MiB, raise the reader's buffer size: at 1 MiB the limit is 256
MiB, which is also the largest buffer size the Zstandard codec accepts.

A chunk beyond a limit fails with an IOException that names the limit and the buffer size key. A
compressed chunk length above the limit fails before any of the chunk is read. A chunk whose format
records its decompressed length (Snappy, and Zstandard frames with a content size, as HBase's
Zstandard codecs write them) fails before anything is allocated for it; any other fails when its
output reaches the limit. The Brotli decompressor and the reader of the Zstandard frame format
decode as a stream and hold no chunk's data, and ByteBuff decompression of HFile blocks writes into
the caller's buffer, whose size bounds it.

## Brotli

`BrotliCodec` reads and writes the Brotli data of HBase's Brotli codec in
`hbase-compression-brotli`, built on Brotli4j: Hadoop's block stream framing, with one complete
Brotli stream per chunk. It needs no native library. It is selected by setting:

| Key | Value |
|-----|-------|
| `hbase.io.compress.brotli.codec` | `org.apache.hadoop.hbase.io.compress.pure.BrotliCodec` |

It compresses at qualities 5 and 6, and for each chunk writes the same bytes as the reference
encoder (as of its version 1.2.0, which Brotli4j 1.24.0 uses) at the same quality and window size.
It reads the settings of the Brotli4j codec:

| Key | Default | Values |
|-----|---------|--------|
| `hbase.io.compress.brotli.level` | 6 | 5 or 6. Levels 0 to 4 are written at quality 5, and levels 7 to 11 and -1 (the reference encoder's default, 11) at quality 6, with a warning logged once. Other values are refused |
| `hbase.io.compress.brotli.window` | 22 | 10 to 24 bits, or -1 for 22. Other values are refused |
| `hbase.io.compress.brotli.buffersize` | 256 KiB | The stream buffer size |
| `hbase.io.compress.brotli.allowByteBuffDecompression` | true | Whether HFile blocks are decompressed directly between ByteBuffs |

The encoder, in `lib/brotli`, is adapted from the C encoder of the
[Brotli](https://github.com/google/brotli) project, under the MIT license (see `LICENSE.txt`). It
compresses one chunk held in memory per call into an output it sizes to the longest stream the
input can compress to. A compressor keeps its encoder's working memory, which grows with the
largest chunk it has compressed, from one chunk to the next: up to 1 MiB of match finder tables at
quality 5 and 2 MiB at quality 6 (2.5 and 5 MiB for chunks of 1 MiB or more with windows of 19 bits
or more), plus buffers of a few times the chunk length. Its quality and window size are those of
the codec that created it, or of the configuration the HFile block writer gives it on reinit, that
of the column family.

The decoder, in `lib/brotli`, is adapted from the Java decoder of the
[Brotli](https://github.com/google/brotli) project, under the MIT license (see `LICENSE.txt`). It
decodes streams held in memory into output bounded by the caller: a stream that declares more
output than the caller accepts is refused before its window is allocated, and the window is at
most twice the stream's declared output, or 16 KiB if that is larger, and never larger than the
stream's window size. Large window streams and compound dictionaries are
not supported. Malformed input, including bytes after the end of a stream, ends in an
`IOException`. A decoder keeps its window and tables from one stream to the next, so that decoding
the blocks of an HFile allocates little after the first; a window larger than 1 MiB is released
when the next stream starts. The decoder exists once, compiled for Java 8, and is not tiered: it
uses checked array access only, and its static dictionary is immutable.
