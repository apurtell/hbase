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

import static org.apache.hadoop.hbase.io.compress.conformance.CodecSpec.Role.EXISTING;
import static org.apache.hadoop.hbase.io.compress.conformance.CodecSpec.Role.NEW;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary;

/**
 * The codecs of each algorithm: the Java codec under test, and every existing codec that occupies
 * the same {@code Compression.Algorithm} slot or the same Hadoop codec role, as of Apache HBase
 * commit 84030cd235a with Hadoop 3.4.3.
 */
public final class Codecs {

  /** The package of the Java codecs under test. */
  static final String JAVA = "org.apache.hadoop.hbase.io.compress.pure.";
  /** The package of the codecs with native kernels under test. */
  static final String NATIVE = "org.apache.hadoop.hbase.io.compress.natives.";
  /** The package of the reference copies of HBase's earlier aircompressor codecs. */
  static final String AIRLIFT = "org.apache.hadoop.hbase.io.compress.conformance.airlift.";

  /** The Zstandard levels of the writer variants: one or more from each strategy family. */
  static final int[] ZSTD_LEVELS = { -5, 1, 4, 6, 9, 13, 16, 19, 22 };

  /** The Brotli qualities of the writer variants: every quality other than the default. */
  static final int[] BROTLI_QUALITIES = { 0, 1, 2, 3, 4, 5, 7, 8, 9, 10, 11 };

  /** The Brotli window sizes of the writer variants: the smallest, a middle one and the largest. */
  static final int[] BROTLI_WINDOWS = { 10, 16, 24 };

  /** HBase's default Brotli quality. */
  static final int BROTLI_DEFAULT_QUALITY = 6;

  /** The HBase Brotli codec's settings for the quality and the window. */
  static final String BROTLI_LEVEL_KEY = "hbase.io.compress.brotli.level";
  static final String BROTLI_WINDOW_KEY = "hbase.io.compress.brotli.window";

  /** The class of HBase's Brotli codec built on Brotli4j, the default BROTLI codec class. */
  static final String BROTLI4J = "org.apache.hadoop.hbase.io.compress.brotli.BrotliCodec";

  private static final String BLOCK = "hadoop-block-stream";

  /** The format of Hadoop's ZStandardCodec: a plain Zstandard stream, a sequence of frames. */
  static final String ZSTD_FRAMES = "zstd-stream";

  /** The Java codec's setting for the format it writes. */
  static final String ZSTD_FORMAT_KEY = "hbase.io.compress.zstd.format";

  /**
   * Why Hadoop's pure Java bzip2 cannot be used where HBase takes codecs through
   * {@code Compression.Algorithm}. Checked by {@code TestBZip2Conformance}.
   */
  static final String HADOOP_JAVA_BZIP2_POOL = "in pure Java mode Hadoop's BZip2Codec returns"
    + " placeholder compressors and decompressors whose finished() and end() throw"
    + " UnsupportedOperationException, and Compression.Algorithm calls finished() on every"
    + " compressor and decompressor it takes from the pool, so this codec cannot be used for HFile"
    + " blocks or WAL values";

  private Codecs() {
  }

  /** The codecs of an algorithm, the Java codec first. */
  public static List<CodecSpec> of(Algo algo) {
    List<CodecSpec> list = new ArrayList<>();
    switch (algo) {
      case SNAPPY:
        list.add(java(algo, "SnappyCodec").build());
        list.add(airlift(algo, "SnappyCodec").build());
        // The Java codec with the kernels of the native library; never the Java fallback, which
        // would only measure the Java codec again
        list.add(CodecSpec.builder(algo, "native", NEW, NATIVE + "SnappyNativeCodec")
          .set("hbase.io.compress.native.required", "true").format(BLOCK + "/snappy")
          .library("Native codec under test: Snappy from hbase-compression-native, through JNI ("
            + Environment.hbaseNative() + ")")
          .unavailableWhen(Codecs::hbaseNativeUnavailable).build());
        list.add(CodecSpec
          .builder(algo, "xerial", EXISTING,
            "org.apache.hadoop.hbase.io.compress.xerial.SnappyCodec")
          .format(BLOCK + "/snappy").library(Environment.snappyJava())
          .unavailableWhen(Codecs::snappyJavaUnavailable).build());
        list.add(
          CodecSpec.builder(algo, "hadoop", EXISTING, "org.apache.hadoop.io.compress.SnappyCodec")
            .format(BLOCK + "/snappy")
            .library(Environment.hadoop() + " SnappyCodec, which uses " + Environment.snappyJava())
            .unavailableWhen(Codecs::snappyJavaUnavailable)
            .note("In Hadoop 3.4.3 SnappyCodec is built on snappy-java and does not use libhadoop")
            .build());
        break;
      case LZ4:
        list.add(java(algo, "Lz4Codec").build());
        list.add(airlift(algo, "Lz4Codec").build());
        // The Java codec with the kernels of the native library; never the Java fallback, which
        // would only measure the Java codec again
        list.add(CodecSpec.builder(algo, "native", NEW, NATIVE + "Lz4NativeCodec")
          .set("hbase.io.compress.native.required", "true").format(BLOCK + "/lz4")
          .library("Native codec under test: LZ4 from hbase-compression-native, through JNI ("
            + Environment.hbaseNative() + ")")
          .unavailableWhen(Codecs::hbaseNativeUnavailable).build());
        list.add(CodecSpec
          .builder(algo, "lz4-java", EXISTING, "org.apache.hadoop.hbase.io.compress.lz4.Lz4Codec")
          .format(BLOCK + "/lz4").library(Environment.lz4Java()).build());
        list
          .add(CodecSpec.builder(algo, "hadoop", EXISTING, "org.apache.hadoop.io.compress.Lz4Codec")
            .format(BLOCK + "/lz4")
            .library(Environment.hadoop() + " Lz4Codec, which uses " + Environment.lz4Java())
            .note("In Hadoop 3.4.3 Lz4Codec is built on lz4-java and does not use libhadoop")
            .build());
        list.add(
          CodecSpec.builder(algo, "hadoop-hc", EXISTING, "org.apache.hadoop.io.compress.Lz4Codec")
            .set("io.compression.codec.lz4.use.lz4hc", "true").variant().format(BLOCK + "/lz4")
            .library(
              Environment.hadoop() + " Lz4Codec with LZ4 HC, which uses " + Environment.lz4Java())
            .build());
        break;
      case LZO:
        list.add(java(algo, "LzoCodec").build());
        list.add(airlift(algo, "LzoCodec").build());
        break;
      case ZSTD:
        // The Java codec writes the block stream framing by default, and plain Zstandard frames
        // when configured to; in either setting it reads both
        list.add(
          java(algo, "ZstdCodec").set("hbase.io.compress.zstd.level", "3").alsoReads(ZSTD_FRAMES)
            .library("Java codec under test (hbase-compression-java), writing the block framing")
            .build());
        list.add(javaZstd(algo, "java-frame", 3, false).build());
        for (int level : ZSTD_LEVELS) {
          list.add(javaZstd(algo, "java@" + level, level, true).variant().build());
        }
        for (int level : ZSTD_LEVELS) {
          list.add(javaZstd(algo, "java-frame@" + level, level, false).variant().build());
        }
        // The Java codec with the kernels of the native library, in both formats
        list.add(nativeZstd(algo, "native", 3, true).build());
        list.add(nativeZstd(algo, "native-frame", 3, false).build());
        for (int level : ZSTD_LEVELS) {
          list.add(nativeZstd(algo, "native@" + level, level, true).variant().build());
        }
        list.add(airlift(algo, "ZstdCodec").build());
        list.add(zstdJni(algo, "zstd-jni", 3).build());
        for (int level : ZSTD_LEVELS) {
          list.add(zstdJni(algo, "zstd-jni@" + level, level).variant().build());
        }
        list.add(hadoopZstd(algo, "hadoop", 3)
          .note("Writes one plain Zstandard stream, not the block stream framing").build());
        for (int level : ZSTD_LEVELS) {
          list.add(hadoopZstd(algo, "hadoop@" + level, level).variant().build());
        }
        break;
      case BZIP2:
        list.add(java(algo, "BZip2Codec").build());
        list.add(CodecSpec.builder(algo, "java-bs1", NEW, JAVA + "BZip2Codec")
          .set("hbase.io.compress.bzip2.blocksize", "1").variant().pureJava().format("bzip2")
          .library("Java codec under test, block size 1 (100 KB)").build());
        list.add(CodecSpec
          .builder(algo, "hadoop-java", EXISTING, "org.apache.hadoop.io.compress.BZip2Codec")
          .set("io.compression.codec.bzip2.library", "java-builtin").format("bzip2")
          .library(Environment.hadoop() + " BZip2Codec, pure Java").pureJava()
          .limitation(Surface.HFILE_BLOCK, HADOOP_JAVA_BZIP2_POOL)
          .limitation(Surface.WAL_VALUE, HADOOP_JAVA_BZIP2_POOL).build());
        Supplier<String> noNative =
          () -> Environment.hadoopNativeBzip2Loaded() ? null : "Hadoop native bzip2 is not loaded";
        list.add(CodecSpec
          .builder(algo, "hadoop-native", EXISTING, "org.apache.hadoop.io.compress.BZip2Codec")
          .set("io.compression.codec.bzip2.library", "system-native").format("bzip2")
          .library(Environment.hadoop() + " BZip2Codec, native (libhadoop and libbz2)")
          .unavailableWhen(noNative).build());
        list.add(CodecSpec
          .builder(algo, "hadoop-native-bs1", EXISTING, "org.apache.hadoop.io.compress.BZip2Codec")
          .set("io.compression.codec.bzip2.library", "system-native")
          .set("bzip2.compress.blocksize", "1").variant().format("bzip2")
          .library(Environment.hadoop() + " BZip2Codec, native, block size 1 (100 KB)")
          .unavailableWhen(noNative).build());
        break;
      case BROTLI:
        list.add(java(algo, "BrotliCodec").build());
        list.add(javaBrotli(algo, "java@5", 5, -1).variant().build());
        for (int window : BROTLI_WINDOWS) {
          list.add(
            javaBrotli(algo, "java-w" + window, BROTLI_DEFAULT_QUALITY, window).variant().build());
        }
        list.add(brotli4j(algo, "brotli4j", BROTLI_DEFAULT_QUALITY, -1).build());
        for (int quality : BROTLI_QUALITIES) {
          list.add(brotli4j(algo, "brotli4j@" + quality, quality, -1).variant().build());
        }
        for (int window : BROTLI_WINDOWS) {
          list.add(brotli4j(algo, "brotli4j-w" + window, BROTLI_DEFAULT_QUALITY, window).variant()
            .build());
        }
        break;
      default:
        throw new IllegalArgumentException(algo.toString());
    }
    return list;
  }

  /** The class of hadoop-lzo's LZO codec. */
  static final String HADOOP_LZO = "com.hadoop.compression.lzo.LzoCodec";

  /**
   * hadoop-lzo's LzoCodec, HBase's default LZO codec as of commit 84030cd235a. hadoop-lzo is
   * licensed under the GPL, so it is never a dependency of this module and does not take part in
   * the live matrix. This describes the producer of the committed hadoop-lzo golden vectors, which
   * {@link GoldenVectorGenerator} writes when hadoop-lzo and its native libraries are supplied at
   * run time.
   */
  static CodecSpec hadoopLzo() {
    return CodecSpec.builder(Algo.LZO, "hadoop-lzo", EXISTING, HADOOP_LZO).format(BLOCK + "/lzo")
      .library(Environment.hadoopLzo()).unavailableWhen(Environment::hadoopLzoUnavailable).build();
  }

  /** The codec of the algorithm with the given id. */
  static CodecSpec get(Algo algo, String id) {
    for (CodecSpec c : of(algo)) {
      if (c.getId().equals(id)) {
        return c;
      }
    }
    throw new IllegalArgumentException(algo + "/" + id);
  }

  private static CodecSpec.Builder java(Algo algo, String simpleName) {
    return CodecSpec.builder(algo, "java", NEW, JAVA + simpleName).pureJava()
      .format(algo == Algo.BZIP2 ? "bzip2" : BLOCK + "/" + algo.name().toLowerCase())
      .library("Java codec under test (hbase-compression-java)");
  }

  private static CodecSpec.Builder airlift(Algo algo, String simpleName) {
    return CodecSpec.builder(algo, "airlift", EXISTING, AIRLIFT + simpleName).pureJava()
      .format(BLOCK + "/" + algo.name().toLowerCase())
      .library("HBase aircompressor codec as of 84030cd235a, on " + Environment.aircompressor());
  }

  /**
   * The Java Zstandard codec at a level, writing the block framing, its default, which is left
   * unconfigured, or configured to write frames.
   */
  private static CodecSpec.Builder javaZstd(Algo algo, String id, int level, boolean block) {
    CodecSpec.Builder b = CodecSpec.builder(algo, id, NEW, JAVA + "ZstdCodec").pureJava()
      .set("hbase.io.compress.zstd.level", Integer.toString(level));
    if (block) {
      b.format(BLOCK + "/zstd").alsoReads(ZSTD_FRAMES);
    } else {
      b.set(ZSTD_FORMAT_KEY, "frame").format(ZSTD_FRAMES).alsoReads(BLOCK + "/zstd");
    }
    return b.library("Java codec under test, writing " + (block ? "the block framing" : "frames")
      + (level == 3 ? "" : ", level " + level));
  }

  /**
   * The Zstandard codec with the kernels of the native library at a level, writing the block
   * framing or frames; never the Java fallback, which would only measure the Java codec again.
   */
  private static CodecSpec.Builder nativeZstd(Algo algo, String id, int level, boolean block) {
    CodecSpec.Builder b = CodecSpec.builder(algo, id, NEW, NATIVE + "ZstdNativeCodec")
      .set("hbase.io.compress.native.required", "true")
      .set("hbase.io.compress.zstd.level", Integer.toString(level));
    if (block) {
      b.format(BLOCK + "/zstd").alsoReads(ZSTD_FRAMES);
    } else {
      b.set(ZSTD_FORMAT_KEY, "frame").format(ZSTD_FRAMES).alsoReads(BLOCK + "/zstd");
    }
    return b
      .library("Native codec under test: Zstandard from hbase-compression-native, through JNI ("
        + Environment.hbaseNative() + "), writing " + (block ? "the block framing" : "frames")
        + (level == 3 ? "" : ", level " + level))
      .unavailableWhen(Codecs::hbaseNativeUnavailable);
  }

  private static CodecSpec.Builder hadoopZstd(Algo algo, String id, int level) {
    return CodecSpec.builder(algo, id, EXISTING, "org.apache.hadoop.io.compress.ZStandardCodec")
      .set("io.compression.codec.zstd.level", Integer.toString(level)).format(ZSTD_FRAMES)
      .library(Environment.hadoop() + " ZStandardCodec (libhadoop)"
        + (level == 3 ? "" : ", level " + level))
      .unavailableWhen(
        () -> Environment.hadoopZstdLoaded() ? null : "Hadoop native Zstandard is not loaded");
  }

  private static CodecSpec.Builder zstdJni(Algo algo, String id, int level) {
    return CodecSpec
      .builder(algo, id, EXISTING, "org.apache.hadoop.hbase.io.compress.zstd.ZstdCodec")
      .set("hbase.io.compress.zstd.level", Integer.toString(level)).format(BLOCK + "/zstd")
      .alsoReads(ZSTD_FRAMES)
      .library(Environment.zstdJni() + (level == 3 ? "" : ", level " + level))
      .unavailableWhen(Codecs::zstdJniUnavailable);
  }

  /**
   * The Java Brotli codec at a quality, and at a window size, or -1 for the codec's default (22).
   */
  private static CodecSpec.Builder javaBrotli(Algo algo, String id, int quality, int window) {
    CodecSpec.Builder b = CodecSpec.builder(algo, id, NEW, JAVA + "BrotliCodec").pureJava()
      .set(BROTLI_LEVEL_KEY, Integer.toString(quality)).format(BLOCK + "/brotli");
    if (window >= 0) {
      b.set(BROTLI_WINDOW_KEY, Integer.toString(window));
    }
    return b.library(
      "Java codec under test" + (quality == BROTLI_DEFAULT_QUALITY ? "" : ", quality " + quality)
        + (window < 0 ? "" : ", window " + window));
  }

  /**
   * HBase's Brotli codec on Brotli4j at a quality, and at a window size, or -1 for the codec's
   * default, which leaves the window to the library (22).
   */
  private static CodecSpec.Builder brotli4j(Algo algo, String id, int quality, int window) {
    CodecSpec.Builder b = CodecSpec.builder(algo, id, EXISTING, BROTLI4J)
      .set(BROTLI_LEVEL_KEY, Integer.toString(quality)).format(BLOCK + "/brotli");
    if (window >= 0) {
      b.set(BROTLI_WINDOW_KEY, Integer.toString(window));
    }
    return b.library(
      Environment.brotli4j() + (quality == BROTLI_DEFAULT_QUALITY ? "" : ", quality " + quality)
        + (window < 0 ? "" : ", window " + window))
      .unavailableWhen(Codecs::brotli4jUnavailable);
  }

  /** Why Brotli4j's native library cannot be used here, or null if it can. */
  static String brotli4jUnavailable() {
    try {
      if (com.aayushatharva.brotli4j.Brotli4jLoader.isAvailable()) {
        return null;
      }
      return "Brotli4j native library not loaded: "
        + com.aayushatharva.brotli4j.Brotli4jLoader.getUnavailabilityCause();
    } catch (Throwable t) {
      return "Brotli4j native library not loaded: " + t;
    }
  }

  /**
   * Why the native library cannot be used, or null. With {@code hbase.test.native.required} set the
   * library must load, and its absence fails the run.
   */
  private static String hbaseNativeUnavailable() {
    if (NativeCompressionLibrary.isAvailable()) {
      return null;
    }
    String reason = "hbase-compression-native library not loaded: "
      + NativeCompressionLibrary.getUnavailableReason();
    if (Boolean.getBoolean("hbase.test.native.required")) {
      throw new IllegalStateException(reason + " (hbase.test.native.required=true)");
    }
    return reason;
  }

  private static String snappyJavaUnavailable() {
    try {
      org.xerial.snappy.Snappy.getNativeLibraryVersion();
      org.xerial.snappy.Snappy.maxCompressedLength(1);
      return null;
    } catch (Throwable t) {
      return "snappy-java native library not loaded: " + t;
    }
  }

  private static String zstdJniUnavailable() {
    try {
      com.github.luben.zstd.Zstd.defaultCompressionLevel();
      return null;
    } catch (Throwable t) {
      return "zstd-jni native library not loaded: " + t;
    }
  }
}
