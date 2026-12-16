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
package org.apache.hadoop.hbase.io.compress.natives.lib;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.LibraryJni;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.SnappyJniKernel;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.ZstdJniKernel;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Loads the native compression library and hands out its kernels.
 * <p>
 * The library is loaded once per class loader, on first use of any method here. Loading:
 * <ol>
 * <li>maps {@code os.name} and {@code os.arch} to a platform directory ({@code linux-x86_64},
 * {@code linux-aarch_64}, {@code osx-universal}, or {@code osx-<arch>});</li>
 * <li>if the system property {@value #PATH_PROPERTY} names a library file, loads that;</li>
 * <li>otherwise extracts {@code <platform>/<library>} under {@value #NATIVE_RESOURCE_DIR} from this
 * jar into a new file with a unique name in {@value #WORKDIR_PROPERTY} (default
 * {@code java.io.tmpdir}), checks its SHA-256 against the manifest {@value #MANIFEST_RESOURCE},
 * loads it, and deletes the file;</li>
 * <li>requires the library's ABI version to equal {@link LibraryJni#ABI_VERSION} and its build id
 * to equal the HBase version these classes were built as, so a stale or foreign library is
 * rejected;</li>
 * <li>runs short LZ4, Zstandard and Snappy round trips as a self test.</li>
 * </ol>
 * Any failure leaves the library unavailable: {@link #isAvailable()} returns false and
 * {@link #getUnavailableReason()} says why. Nothing here throws on a load failure, and nothing is
 * logged; callers decide how to report it. Setting {@value #DISABLE_PROPERTY} to {@code true}
 * leaves the library unavailable without trying to load it.
 * <p>
 * <b>Concurrency.</b> All methods are thread-safe. Loading happens at most once, under the class
 * initialization lock, and its outcome never changes afterwards. Kernels are immutable and may be
 * shared by any number of threads (see {@link BlockKernel}).
 */
@InterfaceAudience.Private
public final class NativeCompressionLibrary {

  /** Base name of the library, as passed to {@link System#mapLibraryName(String)}. */
  public static final String LIBRARY_NAME = "hbase_compression_native";
  /** System property naming an operator-installed library file to load instead of the bundled. */
  public static final String PATH_PROPERTY =
    "org.apache.hadoop.hbase.io.compress.natives.library.path";
  /** System property naming the directory the bundled library is extracted to. */
  public static final String WORKDIR_PROPERTY =
    "org.apache.hadoop.hbase.io.compress.natives.library.workdir";
  /** System property that, set to {@code true}, disables loading. */
  public static final String DISABLE_PROPERTY =
    "org.apache.hadoop.hbase.io.compress.natives.library.disabled";
  /** Directory of the bundled libraries in the jar. */
  public static final String NATIVE_RESOURCE_DIR = "META-INF/native/hbase-compression-native/";
  /** Manifest of the bundled libraries: lines of {@code <sha256> *<platform>/<file>}. */
  public static final String MANIFEST_RESOURCE = NATIVE_RESOURCE_DIR + "libraries.sha256";

  private static final String BUILD_PROPERTIES =
    "org/apache/hadoop/hbase/io/compress/natives/lib/build.properties";

  private NativeCompressionLibrary() {
  }

  /** Outcome of the one load attempt. */
  private static final class State {
    final boolean available;
    final String reason;
    final Throwable cause;
    final String buildInfo;

    State(boolean available, String reason, Throwable cause, String buildInfo) {
      this.available = available;
      this.reason = reason;
      this.cause = cause;
      this.buildInfo = buildInfo;
    }
  }

  /** Lazy holder: the load runs once, on first access, under the class initialization lock. */
  private static final class Holder {
    static final State STATE = load();
  }

  /** Returns true when the native library is loaded and passed its checks. */
  public static boolean isAvailable() {
    return Holder.STATE.available;
  }

  /** Returns why the library is unavailable, or null when it is available. */
  public static String getUnavailableReason() {
    return Holder.STATE.available ? null : Holder.STATE.reason;
  }

  /** Returns the exception behind an unavailable library, if there was one; otherwise null. */
  public static Throwable getUnavailableCause() {
    return Holder.STATE.cause;
  }

  /** Returns the loaded library's build description, or null when it is unavailable. */
  public static String getBuildInfo() {
    return Holder.STATE.buildInfo;
  }

  /** Returns the build id these classes were built with (the HBase version). */
  public static String getBuildId() {
    return BuildIdHolder.BUILD_ID;
  }

  /** Returns the platform directory name for the running JVM, or null when unsupported. */
  public static String getPlatform() {
    List<String> candidates = platformCandidates();
    return candidates.isEmpty() ? null : candidates.get(0);
  }

  /**
   * Returns the LZ4 kernel with the fast compressor.
   * @throws IllegalStateException if the library is unavailable
   */
  public static BlockKernel lz4() {
    requireAvailable();
    return Lz4JniKernel.fast();
  }

  /**
   * Returns an LZ4 HC kernel at the given level, from 1 to 12.
   * @throws IllegalStateException    if the library is unavailable
   * @throws IllegalArgumentException if the level is out of range
   */
  public static BlockKernel lz4hc(int level) {
    requireAvailable();
    return Lz4JniKernel.hc(level);
  }

  /**
   * Returns a Zstandard kernel compressing at the given level, with or without content checksums.
   * Levels are taken as {@link ZstdJniKernel#of(int, boolean)} describes: 0 selects the default
   * level, 3, and levels outside the accepted range compress at its nearest end.
   * @throws IllegalStateException if the library is unavailable
   */
  public static BlockKernel zstd(int level, boolean checksum) {
    requireAvailable();
    return ZstdJniKernel.of(level, checksum);
  }

  /**
   * Returns the Snappy kernel.
   * @throws IllegalStateException if the library is unavailable
   */
  public static BlockKernel snappy() {
    requireAvailable();
    return SnappyJniKernel.get();
  }

  private static void requireAvailable() {
    State s = Holder.STATE;
    if (!s.available) {
      throw new IllegalStateException("Native compression library unavailable: " + s.reason,
        s.cause);
    }
  }

  private static final class BuildIdHolder {
    static final String BUILD_ID = readBuildId();
  }

  private static String readBuildId() {
    Properties p = new Properties();
    try (InputStream in = getResource(BUILD_PROPERTIES)) {
      if (in != null) {
        p.load(in);
      }
    } catch (IOException e) {
      // Fall through: an unknown build id never matches a library.
    }
    return p.getProperty("build.id", "unknown");
  }

  private static State load() {
    try {
      if (Boolean.getBoolean(DISABLE_PROPERTY)) {
        return unavailable("disabled by system property " + DISABLE_PROPERTY, null);
      }
      String override = System.getProperty(PATH_PROPERTY);
      if (override != null && !override.isEmpty()) {
        Path lib = Paths.get(override).toAbsolutePath();
        if (!Files.isRegularFile(lib)) {
          return unavailable(PATH_PROPERTY + " names " + lib + ", which is not a file", null);
        }
        System.load(lib.toString());
        return verifyLoaded(lib.toString());
      }
      return loadBundled();
    } catch (Throwable t) {
      // UnsatisfiedLinkError, SecurityException, IOException and the like: report, never throw.
      return unavailable("loading failed: " + t, t);
    }
  }

  private static State loadBundled() throws IOException {
    List<String> candidates = platformCandidates();
    if (candidates.isEmpty()) {
      return unavailable("unsupported platform: os.name=" + System.getProperty("os.name")
        + ", os.arch=" + System.getProperty("os.arch"), null);
    }
    String fileName = System.mapLibraryName(LIBRARY_NAME);
    Map<String, String> manifest = readManifest();
    String resource = null;
    for (String platform : candidates) {
      String r = platform + "/" + fileName;
      if (manifest.containsKey(r)) {
        resource = r;
        break;
      }
    }
    if (resource == null) {
      return unavailable("this jar has no native library for " + candidates + " (built without"
        + " -Pnative for this platform?)", null);
    }
    String expected = manifest.get(resource);
    String workdirName = System.getProperty(WORKDIR_PROPERTY, System.getProperty("java.io.tmpdir"));
    Path workdir = Paths.get(workdirName).toAbsolutePath();
    if (!Files.isDirectory(workdir)) {
      return unavailable("extraction directory " + workdir + " does not exist", null);
    }
    int dot = fileName.lastIndexOf('.');
    String prefix = fileName.substring(0, dot) + "-" + getBuildId() + "-";
    Path tmp;
    try (InputStream in = getResource(NATIVE_RESOURCE_DIR + resource)) {
      if (in == null) {
        return unavailable("resource " + NATIVE_RESOURCE_DIR + resource + " is missing", null);
      }
      tmp = extract(in, workdir, prefix, fileName.substring(dot));
    }
    try {
      String actual = sha256(tmp);
      if (!actual.equalsIgnoreCase(expected)) {
        return unavailable(
          "checksum mismatch for " + resource + ": expected " + expected + ", extracted " + actual,
          null);
      }
      System.load(tmp.toString());
      return verifyLoaded(NATIVE_RESOURCE_DIR + resource);
    } finally {
      // The loaded image stays mapped; the file is not needed once System.load returns.
      Files.deleteIfExists(tmp);
    }
  }

  /**
   * Copies a library into a new file in the given directory and returns the file. The file is
   * created under a name of its own, readable and writable by its owner only where the file system
   * has such permissions, and the library is written into that file, so the file checked and loaded
   * afterwards is the one created here.
   */
  static Path extract(InputStream in, Path workdir, String prefix, String suffix)
    throws IOException {
    Path file = Files.createTempFile(workdir, prefix, suffix);
    try (OutputStream out =
      Files.newOutputStream(file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
      byte[] buf = new byte[65536];
      for (int n; (n = in.read(buf)) >= 0;) {
        out.write(buf, 0, n);
      }
    } catch (IOException | RuntimeException e) {
      Files.deleteIfExists(file);
      throw e;
    }
    return file;
  }

  private static State verifyLoaded(String source) {
    int abi = LibraryJni.abiVersion();
    if (abi != LibraryJni.ABI_VERSION) {
      return unavailable(
        "library " + source + " has ABI version " + abi + ", expected " + LibraryJni.ABI_VERSION,
        null);
    }
    String libBuildId = LibraryJni.buildId();
    if (!getBuildId().equals(libBuildId)) {
      return unavailable(
        "library " + source + " has build id " + libBuildId + ", expected " + getBuildId(), null);
    }
    String problem = selfTest();
    if (problem != null) {
      return unavailable("library " + source + " failed its self test: " + problem, null);
    }
    return new State(true, null, null,
      LibraryJni.buildInfo() + "; abi " + abi + "; loaded from " + source);
  }

  /**
   * Round trips a small input through the LZ4, Zstandard and Snappy kernels. Returns null on
   * success.
   */
  private static String selfTest() {
    byte[] in = "HBase native compression self test, self test, self test"
      .getBytes(StandardCharsets.US_ASCII);
    for (BlockKernel k : Arrays.<BlockKernel> asList(Lz4JniKernel.fast(), Lz4JniKernel.hc(9),
      ZstdJniKernel.of(3, true), SnappyJniKernel.get())) {
      byte[] c = new byte[k.maxCompressedLength(in.length)];
      int clen = k.compress(in, 0, in.length, c, 0, c.length);
      byte[] out = new byte[in.length];
      int dlen = k.decompress(c, 0, clen, out, 0, out.length);
      if (dlen != in.length || !Arrays.equals(in, out)) {
        return k + " round trip mismatch";
      }
    }
    return null;
  }

  private static State unavailable(String reason, Throwable cause) {
    return new State(false, reason, cause, null);
  }

  static List<String> platformCandidates() {
    String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    String arch = normalizeArch(System.getProperty("os.arch", ""));
    if (arch == null) {
      return Collections.emptyList();
    }
    List<String> result = new ArrayList<>(2);
    if (os.startsWith("linux")) {
      result.add("linux-" + arch);
    } else if (os.startsWith("mac") || os.startsWith("darwin")) {
      result.add("osx-universal");
      result.add("osx-" + arch);
    }
    return result;
  }

  private static String normalizeArch(String arch) {
    switch (arch.toLowerCase(Locale.ROOT)) {
      case "amd64":
      case "x86_64":
      case "x86-64":
        return "x86_64";
      case "aarch64":
      case "arm64":
        return "aarch_64";
      default:
        return null;
    }
  }

  /** Reads the manifest into a map from {@code <platform>/<file>} to lower case SHA-256. */
  private static Map<String, String> readManifest() throws IOException {
    Map<String, String> result = new HashMap<>();
    try (InputStream in = getResource(MANIFEST_RESOURCE)) {
      if (in == null) {
        return result;
      }
      BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
      for (String line; (line = r.readLine()) != null;) {
        line = line.trim();
        if (line.isEmpty() || line.startsWith("#")) {
          continue;
        }
        String[] parts = line.split("\\s+", 2);
        if (parts.length != 2) {
          continue;
        }
        String path = parts[1].startsWith("*") ? parts[1].substring(1) : parts[1];
        result.put(path, parts[0].toLowerCase(Locale.ROOT));
      }
    }
    return result;
  }

  private static String sha256(Path file) throws IOException {
    MessageDigest md;
    try {
      md = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IOException(e);
    }
    byte[] buf = new byte[65536];
    try (InputStream in = Files.newInputStream(file)) {
      for (int n; (n = in.read(buf)) > 0;) {
        md.update(buf, 0, n);
      }
    }
    StringBuilder sb = new StringBuilder(64);
    for (byte b : md.digest()) {
      sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
    }
    return sb.toString();
  }

  private static InputStream getResource(String name) {
    ClassLoader cl = NativeCompressionLibrary.class.getClassLoader();
    return cl != null ? cl.getResourceAsStream(name) : ClassLoader.getSystemResourceAsStream(name);
  }
}
