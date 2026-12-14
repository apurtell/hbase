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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests the selection of the implementation tier of the Java codec library, and the packaging of
 * the tiers in its multi-release jar.
 */
@Tag(SmallTests.TAG)
public class TestAircompressorTier {

  private static final String LIB = "org/apache/hadoop/hbase/io/compress/pure/lib/";

  /** The class file major version of each Java release. */
  private static final int JAVA_8 = 52;
  private static final int JAVA_17 = 61;
  private static final int JAVA_21 = 65;

  @Test
  public void testSelect() {
    // the highest tier the runtime supports
    assertEquals(8, Tier.select(8, null));
    assertEquals(8, Tier.select(11, null));
    assertEquals(8, Tier.select(16, null));
    assertEquals(17, Tier.select(17, null));
    assertEquals(17, Tier.select(20, null));
    assertEquals(21, Tier.select(21, null));
    assertEquals(21, Tier.select(25, null));
    // a lower tier may be forced
    assertEquals(8, Tier.select(17, "8"));
    assertEquals(8, Tier.select(21, " 8 "));
    assertEquals(17, Tier.select(21, "17"));
    assertEquals(21, Tier.select(21, "21"));
    assertEquals(17, Tier.select(21, "017"));
    // a higher tier than the runtime supports, or anything not a tier, is ignored
    assertEquals(17, Tier.select(17, "21"));
    assertEquals(8, Tier.select(11, "17"));
    assertEquals(17, Tier.select(17, "11"));
    assertEquals(21, Tier.select(21, "9"));
    assertEquals(17, Tier.select(17, ""));
    assertEquals(21, Tier.select(21, " "));
    assertEquals(17, Tier.select(17, "tier8"));
  }

  @Test
  public void testRuntimeVersion() {
    assertEquals(Runtime.version().feature(), Tier.runtimeVersion());
  }

  /** The selected tier is the one forced by the system property, or else the highest supported. */
  @Test
  public void testSelectedTier() {
    // the builds only force tiers that the runtime supports; a blank value counts as unset
    int expected = Tier.select(Tier.runtimeVersion(), System.getProperty(Tier.PROPERTY));
    assertEquals(expected, Tier.selected());
    // every concern uses the selected tier, and the kernels' output is the same as every tier's
    KernelTierCheck.run(expected);
    assertEquals(KernelTierCheck.CONCERNS.length, Tier.loaded().size(), Tier.loaded().toString());
  }

  /**
   * A boolean property of the codec library is true or false in any case and with blanks around
   * it; unset, blank or anything else gives the default.
   */
  @Test
  public void testBooleanProperty() {
    String name = "hbase.io.compress.pure.test.booleanProperty";
    try {
      for (boolean defaultValue : new boolean[] { false, true }) {
        System.clearProperty(name);
        assertEquals(defaultValue, Tier.booleanProperty(name, defaultValue));
        for (String value : new String[] { "", "  ", "yes", "1", "truely" }) {
          System.setProperty(name, value);
          assertEquals(defaultValue, Tier.booleanProperty(name, defaultValue), "'" + value + "'");
        }
        for (String value : new String[] { "true", "TRUE", " True " }) {
          System.setProperty(name, value);
          assertTrue(Tier.booleanProperty(name, defaultValue), "'" + value + "'");
        }
        for (String value : new String[] { "false", "FALSE", " False " }) {
          System.setProperty(name, value);
          assertFalse(Tier.booleanProperty(name, defaultValue), "'" + value + "'");
        }
      }
    } finally {
      System.clearProperty(name);
    }
  }

  /**
   * A fallback to tier 8 that was not forced, as when the jar was repackaged without its
   * multi-release attribute, is warned about, with the remedy. Other fallbacks are not.
   */
  @Test
  public void testFallbackWarning() {
    for (int[] c : new int[][] { { 17, 17, 8 }, { 21, 21, 8 }, { 21, 17, 8 }, { 25, 21, 8 } }) {
      String warning = Tier.fallbackWarning(c[0], c[1], c[2]);
      assertNotNull(warning, Arrays.toString(c));
      assertTrue(warning.contains("Multi-Release: true"), warning);
      assertTrue(warning.contains("hbase-shaded"), warning);
    }
    // no fallback, a forced tier 8, or a fallback from tier 21 to tier 17
    for (int[] c : new int[][] { { 8, 8, 8 }, { 11, 8, 8 }, { 17, 8, 8 }, { 21, 8, 8 },
      { 17, 17, 17 }, { 21, 21, 21 }, { 21, 21, 17 } }) {
      assertNull(Tier.fallbackWarning(c[0], c[1], c[2]), Arrays.toString(c));
    }
  }

  /** Each tier's memory access behaves exactly as tier 8's, including at the bounds. */
  @Test
  public void testMemoryAccessTiersAgree() {
    MemoryAccess reference = MemoryAccess.ofTier(8);
    assertTrue(ByteAccess.memoryAccess().getClass().getSimpleName().endsWith("" + Tier.selected()),
      ByteAccess.memoryAccess().getClass().getName());
    for (int tier : new int[] { 17, 21 }) {
      if (tier > Tier.select(Tier.runtimeVersion(), null)) {
        continue;
      }
      MemoryAccess access = MemoryAccess.ofTier(tier);
      Random random = new Random(tier);
      for (int round = 0; round < 2000; round++) {
        int size = random.nextInt(20);
        byte[] data = new byte[size];
        random.nextBytes(data);
        long value = random.nextLong();
        // indexes from before the start to past the end, so every access width meets the bounds
        int index = random.nextInt(size + 12) - 4;
        compareArrayAccess(reference, access, data, index, value);
        compareBufferAccess(reference, access, ByteBuffer.wrap(data.clone()), index, value);
        ByteBuffer direct = ByteBuffer.allocateDirect(size);
        direct.put(data).clear();
        compareBufferAccess(reference, access, direct, index, value);
      }
    }
  }

  private static void compareArrayAccess(MemoryAccess reference, MemoryAccess access, byte[] data,
    int index, long value) {
    byte[] a = data.clone();
    byte[] b = data.clone();
    same(() -> reference.getShort(a, index), () -> access.getShort(b, index));
    same(() -> reference.getInt(a, index), () -> access.getInt(b, index));
    same(() -> reference.getLong(a, index), () -> access.getLong(b, index));
    same(() -> {
      reference.putShort(a, index, (short) value);
      return ByteBuffer.wrap(a.clone());
    }, () -> {
      access.putShort(b, index, (short) value);
      return ByteBuffer.wrap(b.clone());
    });
    same(() -> {
      reference.putInt(a, index, (int) value);
      return ByteBuffer.wrap(a.clone());
    }, () -> {
      access.putInt(b, index, (int) value);
      return ByteBuffer.wrap(b.clone());
    });
    same(() -> {
      reference.putLong(a, index, value);
      return ByteBuffer.wrap(a.clone());
    }, () -> {
      access.putLong(b, index, value);
      return ByteBuffer.wrap(b.clone());
    });
  }

  private static void compareBufferAccess(MemoryAccess reference, MemoryAccess access,
    ByteBuffer buffer, int index, long value) {
    Object base = ByteAccess.base(buffer);
    long offset = ByteAccess.baseOffset(buffer) + index;
    same(() -> reference.getByte(base, offset), () -> access.getByte(base, offset));
    same(() -> reference.getShort(base, offset), () -> access.getShort(base, offset));
    same(() -> reference.getInt(base, offset), () -> access.getInt(base, offset));
    same(() -> reference.getLong(base, offset), () -> access.getLong(base, offset));
    // writes are compared by what they leave in the buffer
    ByteBuffer copy = copyOf(buffer);
    Object copyBase = ByteAccess.base(copy);
    same(() -> {
      reference.putLong(base, offset, value);
      reference.putInt(base, offset + 1, (int) value);
      return copyOf(buffer);
    }, () -> {
      access.putLong(copyBase, offset, value);
      access.putInt(copyBase, offset + 1, (int) value);
      return copyOf(copy);
    });
    int length = Math.max(0, buffer.capacity() - Math.max(0, index) - 2);
    same(() -> {
      reference.copyMemory(base, offset, base, offset + 2, length);
      return copyOf(buffer);
    }, () -> {
      access.copyMemory(copyBase, offset, copyBase, offset + 2, length);
      return copyOf(copy);
    });
  }

  private static ByteBuffer copyOf(ByteBuffer buffer) {
    ByteBuffer source = buffer.duplicate();
    source.clear();
    ByteBuffer copy = buffer.isDirect()
      ? ByteBuffer.allocateDirect(source.remaining())
      : ByteBuffer.allocate(source.remaining());
    copy.put(source).clear();
    return copy;
  }

  /** Both suppliers return equal values, or both throw the same kind of exception. */
  private static void same(Supplier<Object> expected, Supplier<Object> actual) {
    Object e;
    try {
      e = expected.get();
    } catch (IndexOutOfBoundsException ex) {
      try {
        Object a = actual.get();
        fail("expected IndexOutOfBoundsException, got " + a);
      } catch (IndexOutOfBoundsException ignored) {
        // the same
      }
      return;
    }
    assertEquals(e, actual.get());
  }

  /** The codec jar is a well-formed multi-release jar holding each tier for its Java release. */
  @Test
  public void testMultiReleaseJar() throws IOException, URISyntaxException {
    File location =
      new File(Tier.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    if (location.isDirectory()) {
      fail("The codec classes were loaded from the directory " + location + ", not from their"
        + " multi-release jar, so only tier 8 is available. Run the tests with mvn verify or"
        + " mvn install, which test the packaged jar.");
    }
    try (JarFile jar = new JarFile(location)) {
      Manifest manifest = jar.getManifest();
      assertNotNull(manifest, "no manifest");
      assertEquals("true", manifest.getMainAttributes().getValue("Multi-Release"));
      // tier 21 is compiled only when the jar is built on JDK 21 or later
      String buildJdk = manifest.getMainAttributes().getValue("Build-Jdk-Spec");
      assertNotNull(buildJdk, "no Build-Jdk-Spec in the manifest");
      boolean expectTier21 = Integer.parseInt(buildJdk.replaceFirst("^1\\.", "")) >= 21;

      Set<String> base = new HashSet<>();
      List<String> versioned = new ArrayList<>();
      Enumeration<JarEntry> entries = jar.entries();
      while (entries.hasMoreElements()) {
        String name = entries.nextElement().getName();
        if (!name.endsWith(".class")) {
          continue;
        }
        if (name.startsWith("META-INF/versions/")) {
          versioned.add(name);
        } else {
          base.add(name);
          assertEquals(JAVA_8, classInfo(jar, name)[0], name + " is not compiled for Java 8");
        }
      }
      for (String name : versioned) {
        String[] parts = name.split("/", 4);
        int release = Integer.parseInt(parts[2]);
        String path = parts[3];
        assertTrue(release == 17 || release == 21, name + ": unexpected release " + release);
        assertTrue(path.startsWith(LIB), name + " is outside the codec library");
        String simple =
          path.substring(path.lastIndexOf('/') + 1, path.length() - ".class".length());
        int dollar = simple.indexOf('$');
        String outer = dollar < 0 ? simple : simple.substring(0, dollar);
        assertTrue(outer.endsWith(Integer.toString(release)),
          name + " is not a tier " + release + " implementation");
        assertFalse(base.contains(path), name + " shadows a class in the base of the jar");
        int[] info = classInfo(jar, name);
        assertEquals(release == 17 ? JAVA_17 : JAVA_21, info[0],
          name + " is not compiled for Java " + release);
        assertEquals(0, info[1] & 0x0001, name + " is public");
      }
      for (String concern : KernelTierCheck.CONCERNS) {
        String path = LIB + concern.substring("lib.".length()).replace('.', '/');
        assertTrue(base.contains(path + ".class"), path + " is missing");
        assertTrue(base.contains(path + "8.class"), path + "8 is missing");
        assertTrue(versioned.contains("META-INF/versions/17/" + path + "17.class"),
          path + "17 is missing");
        assertEquals(expectTier21, versioned.contains("META-INF/versions/21/" + path + "21.class"),
          path + "21 is "
            + (expectTier21 ? "missing" : "present, but the jar was built on JDK " + buildJdk));
      }
    }
  }

  /** Returns the major version and the access flags of a class in the jar. */
  private static int[] classInfo(JarFile jar, String name) throws IOException {
    try (InputStream in = jar.getInputStream(jar.getJarEntry(name));
      DataInputStream data = new DataInputStream(in)) {
      assertEquals(0xCAFEBABE, data.readInt(), name);
      data.readUnsignedShort(); // minor version
      int major = data.readUnsignedShort();
      int count = data.readUnsignedShort();
      for (int i = 1; i < count; i++) {
        int tag = data.readUnsignedByte();
        switch (tag) {
          case 1: // Utf8
            data.skipBytes(data.readUnsignedShort());
            break;
          case 7: // Class
          case 8: // String
          case 16: // MethodType
          case 19: // Module
          case 20: // Package
            data.skipBytes(2);
            break;
          case 15: // MethodHandle
            data.skipBytes(3);
            break;
          case 3: // Integer
          case 4: // Float
          case 9: // Fieldref
          case 10: // Methodref
          case 11: // InterfaceMethodref
          case 12: // NameAndType
          case 17: // Dynamic
          case 18: // InvokeDynamic
            data.skipBytes(4);
            break;
          case 5: // Long
          case 6: // Double
            data.skipBytes(8);
            i++;
            break;
          default:
            throw new IOException(name + ": unknown constant pool tag " + tag);
        }
      }
      int access = data.readUnsignedShort();
      return new int[] { major, access };
    }
  }
}
