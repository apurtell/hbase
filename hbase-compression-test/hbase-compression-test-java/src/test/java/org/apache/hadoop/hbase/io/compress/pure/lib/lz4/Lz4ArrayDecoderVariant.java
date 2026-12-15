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
 * decodes matches of 19 to 40 bytes, whether it copies a fixed number of bytes whatever the
 * lengths, and its margins, both as the system properties
 * {@value Tier#LZ4_LONG_FAST_MATCHES_PROPERTY} and {@value Tier#LZ4_WIDE_FAST_COPIES_PROPERTY} and
 * the platform say they should be and as the decoder has them.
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
  /**
   * With both variants on, the input margin at which the decoder starts decoding two sequences per
   * iteration: the fast loop's input margin plus the most input one fast sequence takes (1 + 14 + 2
   * + 1).
   */
  public static final int PAIR_INPUT_MARGIN = FAST_INPUT_MARGIN + 18;
  /**
   * The same for the output: the fast loop's output margin plus the most output one fast sequence
   * writes (14 + 40).
   */
  public static final int PAIR_OUTPUT_MARGIN = FAST_OUTPUT_MARGIN_LONG + 54;

  private Lz4ArrayDecoderVariant() {
  }

  /**
   * Returns whether the selected decoder should decode matches of 19 to 40 bytes in its fast loop:
   * the system property if it is set, otherwise the platform default. Fails on a value that is
   * neither true nor false, which the decoder would ignore, so that a misconfigured test run is not
   * mistaken for one of the variants.
   */
  public static boolean expectedLongFastMatches() {
    return expected(Tier.LZ4_LONG_FAST_MATCHES_PROPERTY, true);
  }

  /**
   * Returns whether the selected decoder should copy a fixed number of bytes whatever the lengths
   * in its fast loop, in the same way as {@link #expectedLongFastMatches()}, except that at tier 8
   * the default is off on every platform.
   */
  public static boolean expectedWideFastCopies() {
    return expected(Tier.LZ4_WIDE_FAST_COPIES_PROPERTY, Tier.selected() != 8);
  }

  /**
   * Returns a variant property's value if set, otherwise the default: on aarch64 only, and there
   * only if the selected tier uses the variant by default.
   */
  private static boolean expected(String property, boolean tierDefault) {
    String value = System.getProperty(property);
    if (value == null || value.trim().isEmpty()) {
      return tierDefault && "aarch64".equals(System.getProperty("os.arch"));
    }
    if ("true".equalsIgnoreCase(value.trim())) {
      return true;
    }
    if ("false".equalsIgnoreCase(value.trim())) {
      return false;
    }
    throw new AssertionError("Test runs must set " + property + " to true or false: " + value);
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

  /** Returns whether the selected decoder copies a fixed number of bytes in its fast loop. */
  public static boolean wideFastCopies() {
    return (Boolean) staticField("WIDE_FAST_COPIES");
  }

  /** Returns the most input one fast sequence takes, in the selected decoder. */
  public static int pairInputStep() {
    return (Integer) staticField("PAIR_INPUT_STEP");
  }

  /** Returns the most output one fast sequence writes, in the selected decoder. */
  public static int pairOutputStep() {
    return (Integer) staticField("PAIR_OUTPUT_STEP");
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
      + longFastMatches() + ", wide fast copies " + wideFastCopies() + ", margins "
      + fastInputMargin() + " and " + fastOutputMargin() + ")";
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
