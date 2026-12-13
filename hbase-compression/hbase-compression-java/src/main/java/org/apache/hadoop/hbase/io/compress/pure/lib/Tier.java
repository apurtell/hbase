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
 * diagnosis; a value higher than the runtime supports, or not a tier, is ignored. Each concern
 * resolves its implementation once, into a static final field, so the choice costs nothing after
 * class initialization. If the classes of the chosen tier cannot be loaded, because the codec
 * classes were not loaded from their multi-release jar (for example from a build output directory,
 * or from a jar repackaged without its multi-release entries), the highest tier below it whose
 * classes load is selected instead.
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
    int chosen = select(runtime, requested);
    if (requested != null && !requested.trim().equals(Integer.toString(chosen))) {
      LOG.warn("Ignoring {}={}: the tier must be one of 8, 17 or 21 and at most {}, the highest"
        + " tier Java {} supports", PROPERTY, requested, select(runtime, null), runtime);
    }
    int available = available(chosen);
    if (available < chosen) {
      LOG.info("Using tier {} of the Java codec kernels on Java {}: tier {} classes are not"
        + " available, which happens when the codec classes are not loaded from their"
        + " multi-release jar", available, runtime, chosen);
    } else {
      LOG.debug("Using tier {} of the Java codec kernels on Java {}", available, runtime);
    }
    SELECTED = available;
  }

  private Tier() {
  }

  /** Returns the selected tier: 8, 17 or 21. */
  public static int selected() {
    return SELECTED;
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
    int tier;
    try {
      tier = Integer.parseInt(requested.trim());
    } catch (NumberFormatException e) {
      return highest;
    }
    for (int t : TIERS) {
      if (t == tier && t <= highest) {
        return t;
      }
    }
    return highest;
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
