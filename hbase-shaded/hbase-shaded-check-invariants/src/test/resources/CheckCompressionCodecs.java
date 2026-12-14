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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;

/**
 * Checks that the default SNAPPY, LZ4, LZO and BZIP2 codecs, HBase's Java codecs, work when loaded
 * from a shaded artifact, with no other HBase jar and no snappy-java or lz4-java on the classpath,
 * that the Java ZSTD codec works too, that the Java codecs use their tier 17 kernels, and that the
 * artifact carries no library-backed codec or native codec library. Run with the
 * single-file source launcher in a fresh JVM:
 * {@code java -cp <shaded jar>:<other jars> CheckCompressionCodecs.java <shaded jar>}
 */
public class CheckCompressionCodecs {

  private static final String JAVA_CODEC_PACKAGE =
    "org.apache.hadoop.hbase.io.compress.pure";

  /** Entries the shaded artifact must contain, at their original names. */
  private static final List<String> REQUIRED_ENTRIES =
    Arrays.asList("org/apache/hadoop/hbase/io/compress/pure/SnappyCodec.class",
      "org/apache/hadoop/hbase/io/compress/pure/Lz4Codec.class",
      "org/apache/hadoop/hbase/io/compress/pure/LzoCodec.class",
      "org/apache/hadoop/hbase/io/compress/pure/BZip2Codec.class",
      "org/apache/hadoop/hbase/io/compress/pure/lib/snappy/SnappyRawCompressor.class",
      "org/apache/hadoop/hbase/io/compress/pure/lib/lz4/Lz4RawCompressor.class",
      "org/apache/hadoop/hbase/io/compress/pure/lib/lzo/LzoRawCompressor.class",
      "org/apache/hadoop/hbase/io/compress/pure/lib/bzip2/CBZip2OutputStream.class",
      // the tier 8 and tier 17 implementations of the codec kernels, both at the root
      "org/apache/hadoop/hbase/io/compress/pure/lib/MemoryAccess8.class",
      "org/apache/hadoop/hbase/io/compress/pure/lib/MemoryAccess17.class",
      "org/apache/hadoop/hbase/io/compress/pure/lib/lz4/Lz4RawArrayDecompressor8.class",
      "org/apache/hadoop/hbase/io/compress/pure/lib/lz4/Lz4RawArrayDecompressor17.class");

  /**
   * Entries the shaded artifact must not contain: the library-backed codec modules, the libraries
   * they wrap, under any relocation prefix, and those libraries' native code. Their native code
   * binds to fixed JNI names, so they cannot be relocated and are not bundled. Nor may it contain
   * the Java codec module's multi-release entries: the shaded artifact is not a multi-release jar,
   * so they would be ignored, and the tier 17 classes are moved to the root instead.
   */
  private static final Pattern FORBIDDEN_ENTRIES =
    Pattern.compile("^org/apache/hadoop/hbase/io/compress/(xerial|lz4|zstd|brotli)/"
      + "|^META-INF/versions/\\d+/org/apache/hadoop/hbase/io/compress/pure/"
      + "|(^|/)org/xerial/snappy/" + "|(^|/)net/jpountz/" + "|(^|/)com/github/luben/zstd/"
      + "|(^|/)com/aayushatharva/brotli4j/"
      + "|(^|/)[^/]*(snappyjava|lz4-java|zstd-jni|brotli)[^/]*\\.(so|dylib|dll|jnilib)$");

  public static void main(String[] args) {
    if (args.length != 1) {
      throw new IllegalArgumentException("Usage: CheckCompressionCodecs <shaded jar>");
    }
    try {
      run(args[0]);
    } catch (Throwable t) {
      // Report on standard output, which the build log always shows
      System.out.println("Compression codec check failed for " + args[0]);
      t.printStackTrace(System.out);
      System.exit(1);
    }
  }

  private static void run(String shadedJar) throws Exception {
    checkContents(shadedJar);
    checkSource(Compression.class, shadedJar);
    checkTier(shadedJar);
    check(Compression.Algorithm.SNAPPY, Compression.SNAPPY_CODEC_CLASS_DEFAULT,
      JAVA_CODEC_PACKAGE + ".SnappyCodec", shadedJar);
    check(Compression.Algorithm.LZ4, Compression.LZ4_CODEC_CLASS_DEFAULT,
      JAVA_CODEC_PACKAGE + ".Lz4Codec", shadedJar);
    check(Compression.Algorithm.LZO, Compression.LZO_CODEC_CLASS_DEFAULT,
      JAVA_CODEC_PACKAGE + ".LzoCodec", shadedJar);
    check(Compression.Algorithm.BZIP2, Compression.BZIP2_CODEC_CLASS_DEFAULT,
      JAVA_CODEC_PACKAGE + ".BZip2Codec", shadedJar);
    System.out.println(
      "Default compression codecs in " + new File(shadedJar).getName() + " are good");
  }

  private static void checkContents(String shadedJar) throws Exception {
    List<String> missing = new ArrayList<>(REQUIRED_ENTRIES);
    List<String> forbidden = new ArrayList<>();
    try (JarFile jar = new JarFile(shadedJar)) {
      for (String name : Collections.list(jar.entries()).stream().map(e -> e.getName())
        .toArray(String[]::new)) {
        missing.remove(name);
        if (FORBIDDEN_ENTRIES.matcher(name).find()) {
          forbidden.add(name);
        }
      }
    }
    if (!missing.isEmpty()) {
      throw new AssertionError(shadedJar + " does not contain " + missing);
    }
    if (!forbidden.isEmpty()) {
      throw new AssertionError(shadedJar + " contains library-backed codec classes or native"
        + " libraries, " + forbidden.size() + " entries, for example "
        + forbidden.subList(0, Math.min(10, forbidden.size())));
    }
  }

  /** Every concern of the Java codecs that varies by tier, by the name of its type. */
  private static final List<String> TIER_CONCERNS =
    Arrays.asList("MemoryAccess", "lz4.Lz4RawArrayCompressor", "lz4.Lz4RawArrayDecompressor",
      "lzo.LzoRawArrayCompressor", "lzo.LzoRawArrayDecompressor",
      "snappy.SnappyRawArrayCompressor", "snappy.SnappyRawArrayDecompressor",
      "zstd.HuffmanArrayDecoder", "zstd.ZstdArraySequenceDecoder");

  /**
   * The Java codecs use their tier 17 kernels on Java 17 and later, the tier 17 classes having been
   * moved to the root of the shaded jar, which is not a multi-release jar.
   */
  private static void checkTier(String shadedJar) throws Exception {
    Class<?> tier = Class.forName(JAVA_CODEC_PACKAGE + ".lib.Tier");
    checkSource(tier, shadedJar);
    // Resolve every concern that varies by tier. The input is compressible but not trivial, so
    // that Zstandard writes Huffman coded literals and sequences, whose decoders are concerns.
    byte[] data = new byte[64 * 1024];
    Random rand = new Random(17);
    for (int i = 0; i < data.length; i++) {
      data[i] = (byte) ('a' + rand.nextInt(8));
    }
    for (Compression.Algorithm algo : new Compression.Algorithm[] { Compression.Algorithm.SNAPPY,
      Compression.Algorithm.LZ4, Compression.Algorithm.LZO }) {
      Compressor compressor = algo.getCompressor();
      Decompressor decompressor = algo.getDecompressor();
      try {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (OutputStream os = algo.createCompressionStream(compressed, compressor, 0)) {
          os.write(data);
        }
        roundTrip(algo, decompressor, compressed.toByteArray(), data, "tier");
      } finally {
        algo.returnCompressor(compressor);
        algo.returnDecompressor(decompressor);
      }
    }
    // The default ZSTD codec is Hadoop's native one, so use the Java ZSTD codec directly, in its
    // default format, the block stream framing, and configured to write plain Zstandard frames
    zstdRoundTrip(data, shadedJar, null);
    zstdRoundTrip(data, shadedJar, "frame");
    Object selected = tier.getMethod("selected").invoke(null);
    java.util.Map<?, ?> loaded = (java.util.Map<?, ?>) tier.getMethod("loaded").invoke(null);
    if (!Integer.valueOf(17).equals(selected)) {
      throw new AssertionError("The Java codecs use tier " + selected + ", expected 17: " + loaded);
    }
    for (String concern : TIER_CONCERNS) {
      Object t = loaded.get(JAVA_CODEC_PACKAGE + ".lib." + concern);
      if (!Integer.valueOf(17).equals(t)) {
        throw new AssertionError(
          "The Java codecs use tier " + t + " for " + concern + ", expected 17: " + loaded);
      }
    }
    for (Object t : loaded.values()) {
      if (!Integer.valueOf(17).equals(t)) {
        throw new AssertionError("The Java codecs use tiers " + loaded + ", expected 17");
      }
    }
    System.out.println("Java codecs in " + new File(shadedJar).getName() + " use tiers " + loaded);
  }

  /** The first four bytes of a Zstandard frame, the magic number stored little-endian. */
  private static final byte[] ZSTD_FRAME_MAGIC = { 0x28, (byte) 0xB5, 0x2F, (byte) 0xFD };

  private static void zstdRoundTrip(byte[] data, String shadedJar, String format)
    throws Exception {
    Class<?> clazz = Class.forName(JAVA_CODEC_PACKAGE + ".ZstdCodec");
    checkSource(clazz, shadedJar);
    CompressionCodec codec = (CompressionCodec) clazz.getDeclaredConstructor().newInstance();
    Configuration conf = new Configuration();
    if (format != null) {
      conf.set("hbase.io.compress.zstd.format", format);
    }
    ((org.apache.hadoop.conf.Configurable) codec).setConf(conf);
    Compressor compressor = codec.createCompressor();
    Decompressor decompressor = codec.createDecompressor();
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (OutputStream os = codec.createOutputStream(compressed, compressor)) {
      os.write(data);
    }
    byte[] head = Arrays.copyOf(compressed.toByteArray(), ZSTD_FRAME_MAGIC.length);
    if (Arrays.equals(ZSTD_FRAME_MAGIC, head) != (format != null)) {
      throw new AssertionError("ZSTD with " + clazz.getName() + " and format " + format
        + " wrote " + (format != null ? "no frame" : "a frame") + " where expected");
    }
    byte[] result = new byte[data.length];
    try (InputStream is =
      codec.createInputStream(new ByteArrayInputStream(compressed.toByteArray()), decompressor)) {
      IOUtils.readFully(is, result, 0, result.length);
    }
    if (!Arrays.equals(data, result)) {
      throw new AssertionError(
        "ZSTD with " + clazz.getName() + " and format " + format + " did not round trip");
    }
  }

  private static void checkSource(Class<?> clazz, String shadedJar) {
    String location = clazz.getProtectionDomain().getCodeSource().getLocation().getPath();
    if (!new File(location).getName().equals(new File(shadedJar).getName())) {
      throw new AssertionError(
        clazz.getName() + " was loaded from " + location + ", not from " + shadedJar);
    }
  }

  private static void check(Compression.Algorithm algo, String configuredDefault,
    String expectedCodec, String shadedJar) throws Exception {
    if (!expectedCodec.equals(configuredDefault)) {
      throw new AssertionError(
        algo + " default is " + configuredDefault + ", expected " + expectedCodec);
    }

    byte[] data = new byte[1024 * 1024];
    Random rand = new Random(algo.ordinal());
    for (int i = 0; i < data.length; i++) {
      // Compressible but not trivial
      data[i] = (byte) ('a' + rand.nextInt(8));
    }

    // The codec in use is the default, loaded from the shaded jar, without a reload
    Compressor compressor = algo.getCompressor();
    Decompressor decompressor = algo.getDecompressor();
    try {
      for (Object o : new Object[] { compressor, decompressor }) {
        if (!o.getClass().getName().startsWith(expectedCodec + "$")) {
          throw new AssertionError(algo + " uses " + o.getClass().getName() + ", expected an "
            + expectedCodec + " compressor and decompressor");
        }
        checkSource(o.getClass(), shadedJar);
      }

      // The WAL value pattern: one buffered stream, finished on flush
      ByteArrayOutputStream compressed = new ByteArrayOutputStream();
      try (OutputStream os = algo.createCompressionStream(compressed, compressor, 0)) {
        os.write(data);
      }
      roundTrip(algo, decompressor, compressed.toByteArray(), data, "stream");

      // The HFile block pattern: one plain stream per block
      compressor.reset();
      decompressor.reset();
      compressed.reset();
      CompressionOutputStream cos = algo.createPlainCompressionStream(compressed, compressor);
      cos.write(data, 0, 64 * 1024);
      cos.flush();
      cos.finish();
      roundTrip(algo, decompressor, compressed.toByteArray(), Arrays.copyOf(data, 64 * 1024),
        "block");
    } finally {
      algo.returnCompressor(compressor);
      algo.returnDecompressor(decompressor);
    }
    System.out.println(algo + " with " + expectedCodec + " from " + new File(shadedJar).getName()
      + " compressed and decompressed");
  }

  private static void roundTrip(Compression.Algorithm algo, Decompressor decompressor,
    byte[] compressed, byte[] expected, String what) throws Exception {
    byte[] result = new byte[expected.length];
    try (InputStream is =
      algo.createDecompressionStream(new ByteArrayInputStream(compressed), decompressor, 0)) {
      IOUtils.readFully(is, result, 0, result.length);
    }
    if (!Arrays.equals(expected, result)) {
      throw new AssertionError(algo + " " + what + " did not round trip");
    }
  }
}
