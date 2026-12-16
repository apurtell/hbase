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

# hbase-compression-native

Native compression kernels compiled from vendored upstream sources and HBase-owned C sources, and
the JNI binding that loads them. The library holds LZ4: the block format, with fast and HC
compression and bounded decompression. Fast compression is HBase's own block compressor
(`src/main/native/lz4/`); HC compression and decompression are the vendored LZ4 library. It also
holds Zstandard: one-shot compression of a frame at every level, and bounded one-shot
decompression of frames.

Without the `native` profile the module builds a jar with the Java classes only, and
`NativeCompressionLibrary.isAvailable()` returns false with a reason. Nothing needs a C toolchain
unless the profile is on.

## Layout

| Path | Contents |
|---|---|
| `src/main/native/vendor/<lib>/` | Upstream sources, byte-identical to the pinned release |
| `src/main/native/vendor/<lib>.sha256` | Provenance (URL, archive SHA-256) and per-file SHA-256 manifest |
| `src/main/patches/<lib>/` | Patch series applied at build time, in file name order |
| `src/main/native/lz4/` | HBase-owned LZ4 block compressor, specialised for one-shot block compression |
| `src/main/native/binding/` | Plain C core: entry points with explicit pointer, capacity, offset and length |
| `src/main/native/binding/jni/` | Thin JNI layer over the C core |
| `src/main/native/cmake/` | CMake includes: flags and hardening, vendored source check and patching, JNI headers, export list, export audit |
| `src/main/native/test/` | C unit tests (ctest) |
| `src/main/native/package-libraries.sh` | Bundles the libraries into the jar with their SHA-256 manifest |
| `src/main/java/org/apache/hadoop/hbase/io/compress/natives/lib/` | `BlockKernel`, the loader `NativeCompressionLibrary`, `NativeCompressionException` |
| `src/main/java/.../natives/lib/jni/` | JNI entry points and the `Lz4JniKernel`, `ZstdJniKernel` and `SnappyJniKernel` implementations |
| `dev-support/native-compression/` (repository root) | Container build of the Linux library |

## Building

Requirements for `-Pnative`: CMake 3.20 or later, a C compiler, `patch`, and a JDK with
`include/jni.h` (the JDK running Maven is used). The build runs these steps:

1. `compile`: `javac -h` writes the JNI headers to `target/native/javah`; then
   `cmake -S src/main/native -B target/native` and `cmake --build`. The configure step checks
   each vendored tree against its manifest, fails if a file differs, copies the tree into the
   build directory and applies the patch series there. The export audit runs after every link.
2. `process-classes`: copy the library, and any found under `native.prebuilt.dir`, to
   `META-INF/native/hbase-compression-native/<platform>/` and write the manifest
   `META-INF/native/hbase-compression-native/libraries.sha256`.
3. `test`: `ctest` (C unit tests and the export audit), then the Java tests, which fail instead
   of skipping when the library does not load.

```
# Java classes only
mvn -pl hbase-compression/hbase-compression-native -am install
# With the library for this platform
mvn -pl hbase-compression/hbase-compression-native -am -Pnative install
# Also an AddressSanitizer and UndefinedBehaviorSanitizer build of the C core and tests
mvn -pl hbase-compression/hbase-compression-native -am -Pnative,native-sanitize install
```

Properties: `native.cmake` and `native.ctest` (the executables, so they can run in a container),
`native.glibc.max` (default `2.17`), `native.prebuilt.dir` (libraries built elsewhere, laid out as
`<dir>/<platform>/<library>`; setting it activates the `native-prebuilt` profile, which bundles
them without building, so a library built on one host can be packaged on another), and for
`native-sanitize`, `native.sanitize.cmake` and `native.sanitize.ctest`.

Platform directories: `linux-x86_64`, `linux-aarch_64`, `osx-universal` (arm64 and x86_64 in one
dylib, macOS 11 or later).

The CMake project can also be used on its own, for example
`cmake -S src/main/native -B /tmp/b -DHBCN_SANITIZE=ON && cmake --build /tmp/b && ctest --test-dir /tmp/b`.

## ABI version and build id

`LibraryJni.ABI_VERSION` is the one definition of the version of the contract between the Java
binding and the library. `javac -h` puts it in the generated header the JNI layer is compiled
with, so a library reports the value of the classes it was built with. The build id is the HBase
version (`${project.version}`), compiled into the library and filtered into `build.properties`.
The loader requires both to match exactly.

## Linux baseline: glibc 2.17

The Linux libraries must load on glibc 2.17 systems. The export audit enforces this: the build
fails if the library requires any `GLIBC_` symbol version above `native.glibc.max` (default 2.17).
The CMake harness does not depend on where it runs.

For a reproducible toolchain, build in a container. `dev-support/native-compression/native-container.sh`
runs `cmake` or `ctest` in a pinned manylinux_2_28 image for the architecture, with the module
directory and `JAVA_HOME` mounted at their host paths; Maven and the Java tests stay on the host:

```
mvn -pl hbase-compression/hbase-compression-native -am -Pnative install \
  -Dnative.cmake=$PWD/dev-support/native-compression/container-cmake.sh \
  -Dnative.ctest=$PWD/dev-support/native-compression/container-ctest.sh
```

`HBASE_NATIVE_CONTAINER_ARCH`, `HBASE_NATIVE_CONTAINER_IMAGE`, `HBASE_NATIVE_CONTAINER_ENGINE`
(docker or podman) and `HBASE_NATIVE_CONTAINER_CPUS` override the defaults. The pinned images:

- `quay.io/pypa/manylinux_2_28_aarch64@sha256:daedec8eee37001857cff8e048a301ccb6b70ac8e3c7200b6c431a8748028e96`
  (glibc 2.28, GCC 14.2.1, CMake 4.5.1). The linux-aarch_64 library is built and tested with it.
- `quay.io/pypa/manylinux_2_28_x86_64@sha256:a68affc83eb85ea2d53c3ae9a72166148da53633b0a0e78b09b4ada08d958f5e`
  (the same release of the image). The linux-x86_64 path is untested.

The image is manylinux_2_28 for its compiler: the LZ4 decoder built with GCC 14 runs about 5%
faster on Graviton than with GCC 10. Building against glibc 2.28 headers does not raise the
baseline by itself, because the library calls only functions whose symbol versions are at or below
2.17 (on aarch64 every symbol's base version is `GLIBC_2.17`; on x86-64 `memcpy@GLIBC_2.14` is
below the ceiling). The audit fails the build if a newer version is ever referenced, so no
`.symver` pinning is needed.

The libraries are C only: no C++ is compiled into them, and the audit fails on any needed library
other than the C library (with `libpthread`, where C libraries before glibc 2.34 keep
thread-specific data) and on any C++ runtime symbol.

## Symbols and hardening

- Everything is compiled with `-fvisibility=hidden`; `LZ4LIB_VISIBILITY`, `ZSTDLIB_VISIBLE` and
  `ZSTDERRORLIB_VISIBLE` are emptied so the LZ4 and Zstandard APIs are hidden too. The link uses a version script (Linux) or an exported symbols list (macOS)
  that admits only `Java_org_apache_hadoop_hbase_io_compress_natives_*` and `JNI_OnUnload`.
- The export audit (`src/main/native/cmake/export-audit.sh`) fails the build on any other exported
  symbol; on Linux also on a needed library other than `libc`, `libm`, `libpthread` or the
  dynamic loader, a
  `GLIBC_` version above the ceiling, a missing `GNU_RELRO` or `BIND_NOW`, an executable stack or
  text relocations; on macOS on a linked library other than `libSystem`. It writes
  `target/native/out/<platform>/export-audit.txt`.
- Flags: `-O3` (as upstream LZ4 builds; with GCC on aarch64, Zstandard's
  `zstd_decompress_block.c` at `-O2`, which decodes faster there), `-fstack-protector-strong`, `-fstack-clash-protection`
  (where supported), `-D_FORTIFY_SOURCE=2`, `-fPIC`, `-mbranch-protection=standard` (aarch64),
  `-fcf-protection=full` (x86-64), `-Wformat -Werror=format-security`, and on Linux
  `-z relro -z now -z noexecstack --exclude-libs,ALL -static-libgcc`. The module's own C code also
  builds with `-Werror`. Build paths are mapped out of the objects for reproducibility.

## Loading

`NativeCompressionLibrary` loads once per class loader: it picks the platform directory, extracts
the library from the jar to a uniquely named file under `java.io.tmpdir` (or
`-Dorg.apache.hadoop.hbase.io.compress.natives.library.workdir`), checks its SHA-256 against the
manifest, loads it, deletes the file, checks the library's ABI version and build id, and runs
LZ4, Zstandard and Snappy round trips. `-Dorg.apache.hadoop.hbase.io.compress.natives.library.path` loads an
operator-installed library instead; `-Dorg.apache.hadoop.hbase.io.compress.natives.library.disabled=true`
turns loading off. Failures are reported through `getUnavailableReason()`, never thrown or logged.

## Codecs

`Lz4NativeCodec`, `ZstdNativeCodec` and `SnappyNativeCodec`, in
`org.apache.hadoop.hbase.io.compress.natives`, extend the Java codecs of hbase-compression-java and
keep their formats, framing, streams, limits and settings; only the kernels differ. Configure one as
the codec of its algorithm (`hbase.io.compress.lz4.codec`, `hbase.io.compress.zstd.codec`,
`hbase.io.compress.snappy.codec`) to use it. `NativeKernels` holds the settings they share:
`hbase.io.compress.native.compress` and `.decompress` choose the native or Java kernel per
direction, and `hbase.io.compress.native.required` makes an unavailable library an error rather than
a fallback to the Java kernels. The LZ4 and Snappy codecs leave inputs below a size measured per
algorithm and direction to the Java kernel, where the fixed cost of a native call outweighs the
native kernel's speed; the sizes are constants of `NativeKernels`.

`ZstdNativeCodec` compresses at the configured level with the level's own parameters, those of the
reference implementation: `hbase.io.compress.zstd.tuning` does not apply to the native kernel,
only to the Java kernel it falls back to. Its output is not byte for byte that of the Java codec
but is the same format, read by the Java, zstd-jni and Hadoop codecs, and it reads theirs. In the
frame format it writes one frame per buffer of data. The library keeps one Zstandard compression
and one decompression context per thread, freed when the thread exits; a compression context keeps
the working memory of the largest level and input compressed on its thread. When the JVM unloads the
library (after the class loader that loaded it is collected), `JNI_OnUnload` unregisters the
library's thread-exit destructor; the contexts of threads still alive then stay allocated.

`SnappyNativeCodec` uses the library's own Snappy block encoder and decoder
(`src/main/native/snappy/`), written from the format with the Java kernels as the reference. Its
output is valid Snappy, read by the Java, snappy-java and Hadoop codecs, though not necessarily byte
for byte that of the Java encoder; it reads their output, and refuses exactly the blocks the Java
decoder refuses. The library keeps the encoder's 32 KiB hash table per thread.

## Updating a vendored library

Replace `vendor/<lib>/` with the new release's files verbatim in one commit, update
`vendor/<lib>.sha256` (URL, archive SHA-256, file hashes) and the LICENSE entries, then rebase the
patch series, dropping patches upstream has taken.

The series for a library holds patches that make it enforce its format's rules first, then
performance patches. Each patch states in its header what it changes and its measured cost or
gain.
