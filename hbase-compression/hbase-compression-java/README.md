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
[aircompressor](https://github.com/airlift/aircompressor), with HBase codec glue.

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
`T17` and `T21`, and resolves its implementation once, into a static final field, so the choice
costs nothing after class initialization.

The system property `hbase.io.compress.pure.tier` (`8`, `17` or `21`) forces a lower
tier, for testing, benchmarking and diagnosis. A value higher than the runtime supports, or not a
tier, is ignored with a warning.

If the classes of the chosen tier cannot be loaded, because the codec classes were not loaded from
the multi-release jar (for example from a build output directory, or from a jar repackaged
without its `META-INF/versions` entries), the codecs use the highest tier below it that loads and
log a warning.

### Building

The tier 8 sources are in `src/main/java`, the tier 17 sources in `src/main/java17` and the tier
21 sources in `src/main/java21`. The base is compiled with `--release 8`, tier 17 with
`--release 17`. Tier 21 is compiled with `--release 21` only when the build runs on JDK 21 or
later (profile `build-tier-21`); a build on JDK 17 produces a jar with tiers 8 and 17.

**Release builds must run on JDK 21 or later**, so that the released jar carries every tier.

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
