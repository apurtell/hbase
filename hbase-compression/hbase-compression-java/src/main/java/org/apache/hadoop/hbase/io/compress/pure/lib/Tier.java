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
package org.apache.hadoop.hbase.io.compress.pure.lib;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import org.apache.yetus.audience.InterfaceAudience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Selects the implementation tier of the codec library's performance critical code.
 * <p>
 * Some code exists in up to three implementations, each limited to the Java class library of one
 * Java release: tier 8, which runs on Java 8; tier 17, which may use any API up to Java 17; and
 * tier 21, which may use any final API up to Java 21. Each concern that varies by tier (memory
 * access, and each codec's byte array kernels) has an internal type {@code T} with implementations
 * named {@code T} followed by the tier number, for example {@code MemoryAccess8},
 * {@code MemoryAccess17} and {@code MemoryAccess21}. The tier 8 implementations are compiled for
 * Java 8 and packaged in the base of the multi-release jar; the others are compiled for their Java
 * release and packaged under {@code META-INF/versions/17} and {@code META-INF/versions/21}, so a
 * runtime older than their release never sees them.
 * <p>
 * The tier is chosen once, when this class is initialized: the highest tier the running Java
 * release supports. The system property {@value #PROPERTY} may force a lower tier, for testing and
 * diagnosis; a value higher than the runtime supports, or not a tier, is ignored, and a blank value
 * counts as unset. Each concern resolves its implementation once, into a static final field, so
 * there is no per-call selection. If the classes of the chosen tier cannot be loaded, because the
 * codec classes were not loaded from their multi-release jar (for example from a build output
 * directory, or from a jar repackaged without its multi-release entries or without the
 * {@code Multi-Release: true} manifest attribute), the highest tier below it whose classes load is
 * selected instead. Falling back to tier 8 on Java 17 or later without having been asked to is
 * logged as a warning, since tier 8 is slower; other fallbacks are logged at INFO.
 * <p>
 * The system property {@value #LZ4_LONG_FAST_MATCHES_PROPERTY}, {@code true} or {@code false},
 * selects one of two variants of the fast loop of the LZ4 byte array decoders, at every tier, for
 * testing and diagnosis: whether the fast loop also decodes matches of 19 to 40 bytes. Unset, the
 * decoders choose by platform (on aarch64 only). Both variants decode exactly the same way, so the
 * tests run with each on every platform; only their speed differs. A blank value counts as unset,
 * and any other value is ignored with a warning. Like the tier, it is read once, into a static
 * final field.
 * <p>
 * Some compressor kernels at tiers 17 and 21 also come in variants that write the same bytes and
 * differ only in speed, which depends on the platform; each is chosen once from a system property
 * read with {@link #booleanProperty(String, boolean)}, with a default by platform, into a static
 * final field, so that the JIT compiler compiles only the chosen code. The properties are listed
 * with their constants below.
 * <p>
 * A kernel implementation keeps its instance entry points as thin delegates to private static
 * methods holding the actual code. The JIT compiler then compiles the hot loop as a static method
 * with no receiver, as it did before the code was tiered; with the loop in the instance method,
 * some runs compiled a markedly slower version of it. A variant overrides the instance entry point
 * and gives itself a static body the same way.
 */
@InterfaceAudience.Private
public final class Tier {

  private static final Logger LOG = LoggerFactory.getLogger(Tier.class);

  /** System property that forces a lower tier than the runtime supports, for testing. */
  public static final String PROPERTY = "hbase.io.compress.pure.tier";

  /**
   * System property that selects whether the fast loop of the LZ4 byte array decoders also decodes
   * matches of 19 to 40 bytes, {@code true} or {@code false}, for testing and diagnosis. Unset, the
   * decoders choose by platform.
   */
  public static final String LZ4_LONG_FAST_MATCHES_PROPERTY =
    "hbase.io.compress.pure.lz4.longFastMatches";

  /**
   * System property that selects whether the hash table of the LZ4 byte array compressor at tiers
   * 17 and 21 holds input indexes, {@code true} or {@code false}, for testing and diagnosis. Unset,
   * the compressor does so on every platform.
   */
  public static final String LZ4_INDEX_TABLE_PROPERTY = "hbase.io.compress.pure.lz4.indexTable";

  /**
   * System property that selects whether the LZ4 byte array compressor at tiers 17 and 21 takes the
   * bytes at a position from the eight byte load made for its hash, {@code true} or {@code false},
   * for testing and diagnosis. Unset, the compressor chooses by platform and tier (on aarch64, and
   * on x86-64 at tier 21).
   */
  public static final String LZ4_CARRY_WINDOW_PROPERTY = "hbase.io.compress.pure.lz4.carryWindow";

  /**
   * System property that selects whether the LZO byte array compressor at tiers 17 and 21 handles
   * short literals and matches without loops, {@code true} or {@code false}, for testing and
   * diagnosis. Unset, the compressor chooses by platform (on x86-64 only).
   */
  public static final String LZO_SHORT_PATHS_PROPERTY = "hbase.io.compress.pure.lzo.shortPaths";

  /**
   * System property that selects whether the Snappy byte array compressor at tiers 17 and 21 writes
   * copies of up to 64 bytes with one store, {@code true} or {@code false}, for testing and
   * diagnosis. Unset, the compressor does so on every platform.
   */
  public static final String SNAPPY_COPY_STORES_PROPERTY =
    "hbase.io.compress.pure.snappy.copyStores";

  /**
   * System property that selects whether the Snappy byte array compressor at tiers 17 and 21
   * searches sixteen positions from four eight byte loads and handles short literals and the first
   * eight bytes of a match without loops, {@code true} or {@code false}, for testing and diagnosis.
   * Unset, the compressor chooses by platform (on x86-64 only).
   */
  public static final String SNAPPY_FAST_SEARCH_PROPERTY =
    "hbase.io.compress.pure.snappy.fastSearch";

  /** The tiers, in descending order. */
  private static final int[] TIERS = { 21, 17, 8 };

  /** The concern whose classes decide whether a tier is available. */
  private static final String MEMORY_ACCESS =
    "org.apache.hadoop.hbase.io.compress.pure" + ".lib.MemoryAccess";

  private static final int SELECTED;

  /** The tier each concern loaded, by the name of its type. */
  private static final Map<String, Integer> LOADED = new TreeMap<>();

  static {
    int runtime = runtimeVersion();
    String requested = System.getProperty(PROPERTY);
    if (requested != null && requested.trim().isEmpty()) {
      requested = null;
    }
    int chosen = select(runtime, requested);
    if (requested != null && parseTier(requested) != chosen) {
      LOG.warn("Ignoring {}={}: the tier must be one of 8, 17 or 21 and at most {}, the highest"
        + " tier Java {} supports", PROPERTY, requested, select(runtime, null), runtime);
    }
    int available = available(chosen);
    String warning = fallbackWarning(runtime, chosen, available);
    if (warning != null) {
      LOG.warn(warning);
    } else if (available < chosen) {
      LOG.info(
        "Using tier {} of the Java codec kernels on Java {}: tier {} classes are not present",
        available, runtime, chosen);
    } else {
      LOG.debug("Using tier {} of the Java codec kernels on Java {}", available, runtime);
    }
    SELECTED = available;
  }

  private Tier() {
  }

  /** Returns whether the JVM runs on x86-64, as its {@code os.arch} property says. */
  public static boolean isX86_64() {
    String arch = System.getProperty("os.arch");
    return "amd64".equals(arch) || "x86_64".equals(arch);
  }

  /** Returns the selected tier: 8, 17 or 21. */
  public static int selected() {
    return SELECTED;
  }

  /**
   * Returns the value of a boolean system property of the codec library: {@code true} or
   * {@code false}, ignoring case and surrounding blanks, or {@code defaultValue} when the property
   * is unset or blank. Any other value is ignored with a warning, and a value that differs from the
   * default is logged at DEBUG. Call once, from a static initializer, and keep the result in a
   * static final field.
   * @param name         the name of the system property
   * @param defaultValue the value when the property is unset, blank or not a boolean
   */
  public static boolean booleanProperty(String name, boolean defaultValue) {
    String value = System.getProperty(name);
    if (value == null || value.trim().isEmpty()) {
      return defaultValue;
    }
    boolean result;
    if ("true".equalsIgnoreCase(value.trim())) {
      result = true;
    } else if ("false".equalsIgnoreCase(value.trim())) {
      result = false;
    } else {
      LOG.warn("Ignoring {}={}: the value must be true or false", name, value);
      return defaultValue;
    }
    if (result != defaultValue) {
      LOG.debug("{}={} overrides the default, {}", name, result, defaultValue);
    }
    return result;
  }

  /** Returns the feature release number of the running Java runtime, for example 8 or 17. */
  public static int runtimeVersion() {
    return parseVersion(System.getProperty("java.specification.version"));
  }

  /**
   * Parses a Java specification version, "1.8" for Java 8 or the release number for later releases.
   * Returns 8 for anything that cannot be parsed.
   */
  static int parseVersion(String version) {
    if (version == null) {
      return 8;
    }
    String v = version.trim();
    if (v.startsWith("1.")) {
      v = v.substring(2);
    }
    int dot = v.indexOf('.');
    if (dot >= 0) {
      v = v.substring(0, dot);
    }
    try {
      return Integer.parseInt(v);
    } catch (NumberFormatException e) {
      return 8;
    }
  }

  /**
   * Returns the tier for a runtime of the given Java release and an optional requested tier: the
   * requested tier if it is one of the tiers and not above the highest tier the runtime supports,
   * otherwise the highest tier the runtime supports.
   * @param runtimeVersion the feature release number of the runtime
   * @param requested      the requested tier, or null
   */
  public static int select(int runtimeVersion, String requested) {
    int highest = 8;
    for (int tier : TIERS) {
      if (tier <= runtimeVersion) {
        highest = tier;
        break;
      }
    }
    if (requested == null) {
      return highest;
    }
    int tier = parseTier(requested);
    for (int t : TIERS) {
      if (t == tier && t <= highest) {
        return t;
      }
    }
    return highest;
  }

  /** Parses a requested tier, returning -1 if it is not a number. */
  private static int parseTier(String requested) {
    try {
      return Integer.parseInt(requested.trim());
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /**
   * Returns the warning to log when the codecs fall back from the chosen tier to the available one,
   * or null if no warning is needed. A fallback to tier 8 from a higher chosen tier, which can only
   * happen on Java 17 or later and only when tier 8 was not forced, means that the codec classes
   * were not loaded from a multi-release jar, typically because they were repackaged into a jar
   * that is not one. On heap buffers tier 8 is slower than tier 17. A fallback from tier 21 to tier
   * 17 gets no warning: a jar built on JDK 17, and the hbase-shaded jars, carry no tier 21 classes
   * by design. For tests.
   * @param runtimeVersion the feature release number of the runtime
   * @param chosen         the tier chosen for the runtime and the system property
   * @param available      the highest tier, at most {@code chosen}, whose classes load
   */
  public static String fallbackWarning(int runtimeVersion, int chosen, int available) {
    if (available != 8 || chosen == 8) {
      return null;
    }
    return "Using tier 8 of the Java codec kernels on Java " + runtimeVersion + " instead of tier "
      + chosen + ", which is slower on most paths: the tier " + chosen
      + " classes are not present, because the"
      + " codec classes were not loaded from their multi-release jar. This happens when"
      + " hbase-compression-java is repackaged into a jar without the 'Multi-Release:"
      + " true' manifest attribute or without its META-INF/versions entries, for example by a"
      + " shade or assembly plugin without a manifest transformer, and when the codec classes are"
      + " loaded from a build output directory. Add 'Multi-Release: true' to the repackaged jar's"
      + " manifest and keep its META-INF/versions entries, or use the hbase-shaded artifacts.";
  }

  /**
   * Returns the highest tier, at most {@code tier}, whose classes can be loaded. They cannot when
   * the codec classes are not loaded from their multi-release jar, for example from a build output
   * directory, or from a jar repackaged without its multi-release entries.
   */
  private static int available(int tier) {
    for (int t : TIERS) {
      if (t <= tier && (t == 8 || present(MEMORY_ACCESS + t))) {
        return t;
      }
    }
    return 8;
  }

  private static boolean present(String className) {
    try {
      Class.forName(className, false, Tier.class.getClassLoader());
      return true;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  /**
   * Returns, for each concern resolved so far, the tier of the implementation it uses, keyed by the
   * name of the concern's type. For tests and diagnosis.
   */
  public static Map<String, Integer> loaded() {
    synchronized (LOADED) {
      return Collections.unmodifiableMap(new TreeMap<>(LOADED));
    }
  }

  /**
   * Returns an instance of the implementation of {@code type} for the selected tier, or for the
   * highest tier below it whose implementation loads. Call once per concern, from a static
   * initializer, and keep the result in a static final field.
   * @param lookup a lookup in the package of the implementations, which may be package-private
   * @param type   the concern's type; its implementations are named after it plus the tier
   */
  public static <T> T load(MethodHandles.Lookup lookup, Class<T> type) {
    for (int tier : TIERS) {
      if (tier > SELECTED) {
        continue;
      }
      T instance = instantiate(lookup, type, tier);
      if (instance != null) {
        if (tier < SELECTED) {
          LOG.warn(
            "Using tier {} of {} instead of tier {}: tier {} classes are not available,"
              + " which happens when the codec classes are not loaded from their multi-release jar",
            tier, type.getName(), SELECTED, SELECTED);
        }
        synchronized (LOADED) {
          LOADED.put(type.getName(), tier);
        }
        return instance;
      }
    }
    throw new IllegalStateException("No implementation of " + type.getName() + " loads");
  }

  /**
   * Returns an instance of the implementation of {@code type} for exactly the given tier, or null
   * if that implementation is not available. For tests and benchmarks that compare tiers in one
   * JVM; the codec library itself uses {@link #load}.
   * @param lookup a lookup in the package of the implementations, which may be package-private
   * @param type   the concern's type; its implementations are named after it plus the tier
   * @param tier   the tier
   */
  public static <T> T instantiate(MethodHandles.Lookup lookup, Class<T> type, int tier) {
    Class<?> clazz;
    try {
      clazz = Class.forName(type.getName() + tier, true, type.getClassLoader());
    } catch (ClassNotFoundException | LinkageError e) {
      return null;
    }
    if (!type.isAssignableFrom(clazz)) {
      throw new IllegalStateException(clazz.getName() + " is not a " + type.getName());
    }
    try {
      MethodHandle constructor = lookup.findConstructor(clazz, MethodType.methodType(void.class));
      return type.cast(constructor.invoke());
    } catch (Throwable t) {
      throw new IllegalStateException("Cannot instantiate " + clazz.getName(), t);
    }
  }
}
