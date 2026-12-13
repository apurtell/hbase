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

import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.hadoop.conf.Configuration;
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
  public static final String TIER_PROPERTY = "hbase.io.compress.pure.tier";

  private Environment() {
  }

  /** The tier the run was asked to use, or "unset". */
  public static String tier() {
    String tier = System.getProperty(TIER_PROPERTY);
    return tier == null || tier.trim().isEmpty() ? "unset" : tier.trim();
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

  static String aircompressor() {
    return "aircompressor " + declaredVersion("aircompressor");
  }

  static String hadoop() {
    return "Hadoop " + VersionInfo.getVersion();
  }

  /** The environment as name and value pairs, in report order. */
  static Map<String, String> describe() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("Run", runId());
    m.put("Tier (" + TIER_PROPERTY + ")", tier());
    m.put("JVM", System.getProperty("java.vm.name") + " " + System.getProperty("java.version")
      + " (" + System.getProperty("java.vendor") + ")");
    m.put("OS", System.getProperty("os.name") + " " + System.getProperty("os.version") + " "
      + System.getProperty("os.arch"));
    m.put("Hadoop", hadoop() + " (build declares " + declaredVersion("hadoop") + ")");
    m.put("Hadoop native", hadoopNative());
    m.put("snappy-java", snappyJava());
    m.put("lz4-java", lz4Java());
    m.put("zstd-jni", zstdJni());
    m.put("aircompressor", aircompressor() + " (upstream, for the reference codecs)");
    return m;
  }
}
