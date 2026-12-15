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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.Field;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks which variant of each compressor kernel runs: the one its system property asks for, or the
 * platform default when the property is unset. The build runs the codec tests once with each
 * variant forced, and this test fails a run in which the variant is not the one forced, so that
 * neither variant goes untested. Tier 8 has no variants.
 */
@Tag(SmallTests.TAG)
public class TestCompressorVariants {

  private static final String LIB = "org.apache.hadoop.hbase.io.compress.pure.lib.";

  @Test
  public void testLz4IndexTable() throws Exception {
    check("lz4.Lz4RawArrayCompressor", "INDEX_TABLE", Tier.LZ4_INDEX_TABLE_PROPERTY, true);
  }

  @Test
  public void testLz4CarryWindow() throws Exception {
    check("lz4.Lz4RawArrayCompressor", "CARRY_WINDOW", Tier.LZ4_CARRY_WINDOW_PROPERTY,
      !Tier.isX86_64() || Tier.selected() >= 21);
  }

  @Test
  public void testLzoShortPaths() throws Exception {
    check("lzo.LzoRawArrayCompressor", "SHORT_PATHS", Tier.LZO_SHORT_PATHS_PROPERTY,
      Tier.isX86_64());
  }

  @Test
  public void testSnappyCopyStores() throws Exception {
    check("snappy.SnappyRawArrayCompressor", "COPY_STORES", Tier.SNAPPY_COPY_STORES_PROPERTY, true);
  }

  @Test
  public void testSnappyFastSearch() throws Exception {
    check("snappy.SnappyRawArrayCompressor", "FAST_SEARCH", Tier.SNAPPY_FAST_SEARCH_PROPERTY,
      Tier.isX86_64());
  }

  private static void check(String type, String field, String property, boolean defaultValue)
    throws Exception {
    Class<?> kernel = instance(LIB + type).getClass();
    if (Tier.selected() == 8) {
      assertFalse(hasField(kernel, field), kernel + " has no variants");
      return;
    }
    assertEquals(expected(property, defaultValue), staticField(kernel, field),
      kernel.getSimpleName() + "." + field + " at tier " + Tier.selected());
  }

  /**
   * The variant a run should get: the system property if it is set, otherwise the default for the
   * platform and tier. Fails on a value that is neither true nor false, which the kernel would
   * ignore, so that a misconfigured run is not mistaken for one of the variants.
   */
  static boolean expected(String property, boolean defaultValue) {
    String value = System.getProperty(property);
    if (value == null || value.trim().isEmpty()) {
      return defaultValue;
    }
    if ("true".equalsIgnoreCase(value.trim())) {
      return true;
    }
    if ("false".equalsIgnoreCase(value.trim())) {
      return false;
    }
    throw new AssertionError("Test runs must set " + property + " to true or false: " + value);
  }

  /** The selected implementation of a kernel type, from its INSTANCE field. */
  private static Object instance(String type) throws Exception {
    Field f = Class.forName(type).getDeclaredField("INSTANCE");
    f.setAccessible(true);
    return f.get(null);
  }

  private static boolean hasField(Class<?> kernel, String name) {
    for (Class<?> c = kernel; c != null; c = c.getSuperclass()) {
      for (Field f : c.getDeclaredFields()) {
        if (f.getName().equals(name)) {
          return true;
        }
      }
    }
    return false;
  }

  /** Reads a private static field of a kernel class or its superclasses. */
  private static Object staticField(Class<?> kernel, String name) throws Exception {
    for (Class<?> c = kernel; c != null; c = c.getSuperclass()) {
      try {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
      } catch (NoSuchFieldException e) {
        // look in the superclass
      }
    }
    throw new AssertionError(kernel + " has no field " + name);
  }
}
