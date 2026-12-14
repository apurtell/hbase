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
package org.apache.hadoop.hbase.io.compress.pure.lib.lz4;

import java.lang.reflect.Field;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;

/**
 * The variant of the LZ4 byte array decoder of the selected tier, for tests: whether its fast loop
 * decodes matches of 19 to 40 bytes, and its margins, both as the system property
 * {@value Tier#LZ4_LONG_FAST_MATCHES_PROPERTY} and the platform say they should be and as the
 * decoder has them.
 */
public final class Lz4ArrayDecoderVariant {

  /** The fast loop's input margin, the same in both variants. */
  public static final int FAST_INPUT_MARGIN = 23;
  /**
   * The fast loop's output margin: 14 literal bytes, a match of up to 40, then 12 bytes of room.
   */
  public static final int FAST_OUTPUT_MARGIN_LONG = 66;
  /**
   * The fast loop's output margin without matches of 19 to 40 bytes: the same, although 14 + 18 +
   * 12 = 44 would be enough there.
   */
  public static final int FAST_OUTPUT_MARGIN_SHORT = 66;

  private Lz4ArrayDecoderVariant() {
  }

  /**
   * Returns whether the selected decoder should decode matches of 19 to 40 bytes in its fast loop:
   * the system property if it is set, otherwise the platform default. Fails on a value that is
   * neither true nor false, which the decoder would ignore, so that a misconfigured test run is not
   * mistaken for one of the variants.
   */
  public static boolean expectedLongFastMatches() {
    String value = System.getProperty(Tier.LZ4_LONG_FAST_MATCHES_PROPERTY);
    if (value == null || value.trim().isEmpty()) {
      return "aarch64".equals(System.getProperty("os.arch"));
    }
    if ("true".equalsIgnoreCase(value.trim())) {
      return true;
    }
    if ("false".equalsIgnoreCase(value.trim())) {
      return false;
    }
    throw new AssertionError(
      "Test runs must set " + Tier.LZ4_LONG_FAST_MATCHES_PROPERTY + " to true or false: " + value);
  }

  /** Returns the output margin the selected decoder should have. */
  public static int expectedFastOutputMargin() {
    return expectedLongFastMatches() ? FAST_OUTPUT_MARGIN_LONG : FAST_OUTPUT_MARGIN_SHORT;
  }

  /** Returns the class of the selected decoder. */
  public static Class<?> decoderClass() {
    return Lz4RawArrayDecompressor.INSTANCE.getClass();
  }

  /** Returns whether the selected decoder decodes matches of 19 to 40 bytes in its fast loop. */
  public static boolean longFastMatches() {
    return (Boolean) staticField("LONG_FAST_MATCHES");
  }

  /** Returns the selected decoder's input margin. */
  public static int fastInputMargin() {
    return (Integer) staticField("FAST_INPUT_MARGIN");
  }

  /** Returns the selected decoder's output margin. */
  public static int fastOutputMargin() {
    return (Integer) staticField("FAST_OUTPUT_MARGIN");
  }

  /** Describes the selected decoder and its variant, for messages. */
  public static String describe() {
    return decoderClass().getSimpleName() + " (tier " + Tier.selected() + ", long fast matches "
      + longFastMatches() + ", margins " + fastInputMargin() + " and " + fastOutputMargin() + ")";
  }

  /** Reads a private static field of the selected decoder's class or its superclasses. */
  private static Object staticField(String name) {
    return staticField(decoderClass(), name);
  }

  /** Reads a private static field of a decoder class or its superclasses. */
  static Object staticField(Class<?> decoder, String name) {
    for (Class<?> c = decoder; c != null; c = c.getSuperclass()) {
      try {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
      } catch (NoSuchFieldException e) {
        // look in the superclass
      } catch (IllegalAccessException e) {
        throw new AssertionError("Cannot read " + name + " of " + c.getName(), e);
      }
    }
    throw new AssertionError(decoder.getName() + " has no field " + name);
  }
}
