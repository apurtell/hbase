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

import java.io.File;
import java.lang.reflect.Field;
import java.net.URISyntaxException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.hadoop.io.compress.ZStandardCodec;
import org.apache.hadoop.io.compress.bzip2.Bzip2Factory;
import org.apache.hadoop.io.compress.zstd.ZStandardCompressor;
import org.apache.hadoop.util.NativeCodeLoader;
import org.apache.hadoop.util.VersionInfo;

/**
 * What the conformance run ran on: the JVM, the libraries behind each codec and their versions, and
 * which native libraries were loaded. Versions declared in the build are passed to the test JVM as
 * system properties; the rest are read at run time.
 */
public final class Environment {

  /** The system property that selects the Java codecs' implementation tier, where supported. */
  public static final String TIER_PROPERTY = Tier.PROPERTY;

  private Environment() {
  }

  /** The tier the Java codecs selected, which names the report. */
  public static String tier() {
    return Integer.toString(Tier.selected());
  }

  /** The tier the run was asked to use, or null if none. A blank value counts as none. */
  static String requestedTier() {
    String tier = System.getProperty(TIER_PROPERTY);
    return tier == null || tier.trim().isEmpty() ? null : tier.trim();
  }

  /** Where the Java codec classes were loaded from: their jar, or a class directory. */
  static File codecLocation() {
    try {
      return new File(Tier.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Why the Java codecs do not run the tier this run is meant to test, or null if they do. That
   * tier is the one requested with the system property, or else the highest the runtime supports.
   * The codecs must be loaded from their multi-release jar: from a class directory the
   * multi-release overlay does not apply and only tier 8 is available, whatever the runtime.
   */
  static String tierProblem() {
    int selected = Tier.selected();
    File location = codecLocation();
    if (location.isDirectory()) {
      return "The Java codec classes were loaded from the directory " + location + ", not from"
        + " their multi-release jar. The multi-release overlay does not apply to a directory, so"
        + " the codecs run tier " + selected + " whatever the JVM, and the conformance tests"
        + " refuse to run. Run them against"
        + " the packaged jar: install hbase-compression-java first and run this module on"
        + " its own, or run mvn verify or mvn install, not mvn test, over both modules.";
    }
    int runtime = Tier.runtimeVersion();
    int highest = Tier.select(runtime, null);
    String requested = requestedTier();
    int expected = highest;
    if (requested != null) {
      int tier;
      try {
        tier = Integer.parseInt(requested);
      } catch (NumberFormatException e) {
        tier = -1;
      }
      if ((tier != 8 && tier != 17 && tier != 21) || tier > highest) {
        return TIER_PROPERTY + "=" + requested + " requests a tier Java " + runtime
          + " cannot run: the tier must be 8, 17 or 21 and at most " + highest;
      }
      expected = tier;
    }
    if (selected != expected) {
      return "The Java codecs selected tier " + selected + ", but this run tests tier " + expected
        + " (" + TIER_PROPERTY + ": " + (requested == null ? "unset" : requested) + ", Java "
        + runtime + "); the codec jar at " + location + " may lack the tier " + expected
        + " classes";
    }
    return null;
  }

  /**
   * Why a concern of the Java codecs resolved so far in this JVM uses another tier than the
   * selected one, or null if none does.
   */
  static String loadedTierProblem() {
    Map<String, Integer> loaded = Tier.loaded();
    for (Map.Entry<String, Integer> e : loaded.entrySet()) {
      if (e.getValue() != Tier.selected()) {
        return "The Java codecs selected tier " + Tier.selected() + ", but " + e.getKey()
          + " uses tier " + e.getValue() + ": " + loaded;
      }
    }
    return null;
  }

  /** The identifier of this build's test run, shared by all test JVMs of one Maven run. */
  public static String runId() {
    String id = System.getProperty("conformance.run.id");
    return id == null || id.isEmpty() ? "standalone" : id;
  }

  static String declaredVersion(String library) {
    String v = System.getProperty("conformance.version." + library);
    return v == null || v.isEmpty() ? "unknown" : v;
  }

  public static boolean hadoopNativeLoaded() {
    return NativeCodeLoader.isNativeCodeLoaded();
  }

  public static boolean hadoopZstdLoaded() {
    try {
      return ZStandardCodec.isNativeCodeLoaded();
    } catch (Throwable t) {
      return false;
    }
  }

  public static boolean hadoopNativeBzip2Loaded() {
    Configuration conf = new Configuration();
    conf.set("io.compression.codec.bzip2.library", "system-native");
    try {
      return Bzip2Factory.isNativeBzip2Loaded(conf);
    } catch (Throwable t) {
      return false;
    }
  }

  /** A description of the native support of Hadoop's codecs. */
  static String hadoopNative() {
    if (!hadoopNativeLoaded()) {
      return "libhadoop not loaded";
    }
    StringBuilder sb = new StringBuilder("libhadoop loaded");
    if (hadoopZstdLoaded()) {
      String lib;
      try {
        lib = ZStandardCompressor.getLibraryName();
      } catch (Throwable t) {
        lib = "unknown library";
      }
      sb.append("; Zstandard: ").append(lib);
    } else {
      sb.append("; Zstandard: not loaded");
    }
    if (hadoopNativeBzip2Loaded()) {
      Configuration conf = new Configuration();
      conf.set("io.compression.codec.bzip2.library", "system-native");
      sb.append("; bzip2: ").append(Bzip2Factory.getLibraryName(conf));
    } else {
      sb.append("; bzip2: not loaded");
    }
    return sb.toString();
  }

  static String snappyJava() {
    String v = "snappy-java " + declaredVersion("snappy-java");
    try {
      return v + " (native library " + org.xerial.snappy.Snappy.getNativeLibraryVersion() + ")";
    } catch (Throwable t) {
      return v + " (native library not loaded: " + t + ")";
    }
  }

  static String lz4Java() {
    String v = "lz4-java " + declaredVersion("lz4-java");
    try {
      return v + " (" + net.jpountz.lz4.LZ4Factory.fastestInstance() + ")";
    } catch (Throwable t) {
      return v + " (" + t + ")";
    }
  }

  static String zstdJni() {
    String v = "zstd-jni " + declaredVersion("zstd-jni");
    try {
      com.github.luben.zstd.Zstd.defaultCompressionLevel();
      return v + " (Zstandard " + com.github.luben.zstd.util.ZstdVersion.VERSION + ")";
    } catch (Throwable t) {
      return v + " (native library not loaded: " + t + ")";
    }
  }

  /**
   * Why hadoop-lzo cannot be used in this JVM, or null if it can. hadoop-lzo is never a dependency;
   * it is used only when it is supplied on the class path and its native libraries on the library
   * path. It is reached by reflection, so this module does not need it to compile or to run.
   */
  static String hadoopLzoUnavailable() {
    try {
      Class<?> c = Class.forName(Codecs.HADOOP_LZO);
      Object loaded =
        c.getMethod("isNativeLzoLoaded", Configuration.class).invoke(null, new Configuration());
      return Boolean.TRUE.equals(loaded) ? null : "hadoop-lzo's native library is not loaded";
    } catch (ClassNotFoundException e) {
      return "hadoop-lzo is not on the class path";
    } catch (ReflectiveOperationException | LinkageError e) {
      return "hadoop-lzo cannot be used: " + e;
    }
  }

  /** hadoop-lzo, with the version of the liblzo2 it loaded when it is available. */
  static String hadoopLzo() {
    String unavailable = hadoopLzoUnavailable();
    if (unavailable != null) {
      return "hadoop-lzo LzoCodec (" + unavailable + ")";
    }
    try {
      // LzoDecompressor is not public
      Field f = Class.forName("com.hadoop.compression.lzo.LzoDecompressor")
        .getDeclaredField("LZO_LIBRARY_VERSION");
      f.setAccessible(true);
      int v = f.getInt(null);
      return String.format(Locale.ROOT, "hadoop-lzo LzoCodec (liblzo2 %d.%02d)", (v >> 12) & 0xf,
        (v >> 4) & 0xff);
    } catch (ReflectiveOperationException | LinkageError e) {
      return "hadoop-lzo LzoCodec (liblzo2 version unknown: " + e + ")";
    }
  }

  /** Brotli4j, with whether its native library loaded. */
  static String brotli4j() {
    String v = "Brotli4j " + declaredVersion("brotli4j");
    try {
      if (com.aayushatharva.brotli4j.Brotli4jLoader.isAvailable()) {
        return v + " (native library loaded)";
      }
      return v + " (native library not loaded: "
        + com.aayushatharva.brotli4j.Brotli4jLoader.getUnavailabilityCause() + ")";
    } catch (Throwable t) {
      return v + " (native library not loaded: " + t + ")";
    }
  }

  static String aircompressor() {
    return "aircompressor " + declaredVersion("aircompressor");
  }

  static String hbaseNative() {
    if (NativeCompressionLibrary.isAvailable()) {
      return NativeCompressionLibrary.getBuildInfo() + ", "
        + NativeCompressionLibrary.getPlatform();
    }
    return "not loaded";
  }

  static String hadoop() {
    return "Hadoop " + VersionInfo.getVersion();
  }

  /** The environment as name and value pairs, in report order. */
  static Map<String, String> describe() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("Run", runId());
    String requested = requestedTier();
    m.put("Tier of the Java codecs", tier() + ", selected by the codecs (" + TIER_PROPERTY + ": "
      + (requested == null ? "unset" : requested) + "), loaded from " + codecLocation().getName());
    m.put("JVM", System.getProperty("java.vm.name") + " " + System.getProperty("java.version")
      + " (" + System.getProperty("java.vendor") + ")");
    m.put("OS", System.getProperty("os.name") + " " + System.getProperty("os.version") + " "
      + System.getProperty("os.arch"));
    m.put("Hadoop", hadoop() + " (build declares " + declaredVersion("hadoop") + ")");
    m.put("Hadoop native", hadoopNative());
    m.put("snappy-java", snappyJava());
    m.put("lz4-java", lz4Java());
    m.put("zstd-jni", zstdJni());
    m.put("Brotli4j", brotli4j());
    m.put("aircompressor", aircompressor() + " (upstream, for the reference codecs)");
    return m;
  }
}
