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
package org.apache.hadoop.hbase.io.compress.pure;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Runs every tier of the Java codec library that the JVM supports side by side, each in its own
 * class loader with the tier forced, and checks that all tiers produce byte for byte the same
 * compressed output and decompress each other's output.
 * <p>
 * The kernels of different tiers must make the same choices, so that a file or block written by one
 * tier is the same whichever tier wrote it; only the speed may differ.
 */
@Tag(MediumTests.TAG)
public class TestAircompressorCrossTier {

  private static final String PACKAGE = "org.apache.hadoop.hbase.io.compress.pure.";

  /** Loads the codec library and the check from their own locations, not from the parent. */
  private static final class TierClassLoader extends URLClassLoader {

    TierClassLoader(URL[] urls, ClassLoader parent) {
      super(urls, parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (!name.startsWith(PACKAGE)) {
        return super.loadClass(name, resolve);
      }
      synchronized (getClassLoadingLock(name)) {
        Class<?> loaded = findLoadedClass(name);
        if (loaded == null) {
          loaded = findClass(name);
        }
        if (resolve) {
          resolveClass(loaded);
        }
        return loaded;
      }
    }
  }

  /** One tier of the codec library, in its own class loader. */
  private static final class TierInstance {
    final int tier;
    final Method run;
    final Method compressCorpus;
    final Method decompressCorpus;

    TierInstance(int tier, URL[] urls) throws Exception {
      this.tier = tier;
      ClassLoader loader =
        new TierClassLoader(urls, TestAircompressorCrossTier.class.getClassLoader());
      // The tier is chosen when Tier is initialized, from the system property
      synchronized (System.getProperties()) {
        String saved = System.getProperty(Tier.PROPERTY);
        System.setProperty(Tier.PROPERTY, Integer.toString(tier));
        try {
          Class<?> tierClass = Class.forName(Tier.class.getName(), true, loader);
          assertNotSame(Tier.class, tierClass, "the codec library was not loaded again");
          assertEquals(tier, tierClass.getMethod("selected").invoke(null));
        } finally {
          if (saved == null) {
            System.clearProperty(Tier.PROPERTY);
          } else {
            System.setProperty(Tier.PROPERTY, saved);
          }
        }
      }
      Class<?> check = Class.forName(KernelTierCheck.class.getName(), true, loader);
      run = check.getMethod("run", int.class);
      compressCorpus = check.getMethod("compressCorpus", String.class);
      decompressCorpus = check.getMethod("decompressCorpus", String.class, byte[][].class);
    }

    Object invoke(Method method, Object... args) throws Exception {
      try {
        return method.invoke(null, args);
      } catch (InvocationTargetException e) {
        if (e.getCause() instanceof Exception) {
          throw (Exception) e.getCause();
        }
        if (e.getCause() instanceof Error) {
          throw (Error) e.getCause();
        }
        throw e;
      }
    }
  }

  @Test
  public void testTiersAgree() throws Exception {
    File codecJar =
      new File(Tier.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    if (codecJar.isDirectory()) {
      fail("The codec classes were loaded from the directory " + codecJar + ", not from their"
        + " multi-release jar. Run the tests with mvn verify or mvn install.");
    }
    URL checkLocation = KernelTierCheck.class.getProtectionDomain().getCodeSource().getLocation();
    URL[] urls = { codecJar.toURI().toURL(), checkLocation };

    List<TierInstance> tiers = new ArrayList<>();
    int highest = Tier.select(Tier.runtimeVersion(), null);
    for (int tier : new int[] { 8, 17, 21 }) {
      if (tier <= highest) {
        TierInstance instance = new TierInstance(tier, urls);
        // every concern uses the forced tier, and the output matches the expected checksums
        instance.invoke(instance.run, tier);
        tiers.add(instance);
      }
    }

    for (String codec : KernelTierCheck.CODECS) {
      Map<Integer, byte[][]> outputs = new LinkedHashMap<>();
      for (TierInstance instance : tiers) {
        outputs.put(instance.tier, (byte[][]) instance.invoke(instance.compressCorpus, codec));
      }
      byte[][] reference = outputs.get(8);
      for (Map.Entry<Integer, byte[][]> output : outputs.entrySet()) {
        for (int i = 0; i < reference.length; i++) {
          assertArrayEquals(reference[i], output.getValue()[i],
            codec + " output of tier " + output.getKey() + " differs from tier 8, input " + i);
        }
        for (TierInstance decoder : tiers) {
          decoder.invoke(decoder.decompressCorpus, codec, output.getValue());
        }
      }
    }
  }
}
