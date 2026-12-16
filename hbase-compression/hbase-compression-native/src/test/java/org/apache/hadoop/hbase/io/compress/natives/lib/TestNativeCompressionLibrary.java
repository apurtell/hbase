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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.LibraryJni;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.ZstdJniKernel;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag(SmallTests.TAG)
public class TestNativeCompressionLibrary {

  @Test
  public void testBuildIdIsFiltered() {
    String id = NativeCompressionLibrary.getBuildId();
    assertNotNull(id);
    assertFalse(id.contains("${") || id.equals("unknown"), "build id not filtered: " + id);
  }

  @Test
  public void testStateIsConsistent() {
    // Holds with or without the library: never throws, and exactly one of reason or info is set.
    if (NativeCompressionLibrary.isAvailable()) {
      assertNull(NativeCompressionLibrary.getUnavailableReason());
      assertNotNull(NativeCompressionLibrary.getBuildInfo());
    } else {
      assertNotNull(NativeCompressionLibrary.getUnavailableReason());
      assertNull(NativeCompressionLibrary.getBuildInfo());
      try {
        NativeCompressionLibrary.lz4();
        fail("lz4() must throw when the library is unavailable");
      } catch (IllegalStateException expected) {
        assertTrue(expected.getMessage().contains("unavailable"));
      }
      try {
        NativeCompressionLibrary.zstd(3, false);
        fail("zstd() must throw when the library is unavailable");
      } catch (IllegalStateException expected) {
        assertTrue(expected.getMessage().contains("unavailable"));
      }
      try {
        NativeCompressionLibrary.snappy();
        fail("snappy() must throw when the library is unavailable");
      } catch (IllegalStateException expected) {
        assertTrue(expected.getMessage().contains("unavailable"));
      }
    }
  }

  @Test
  public void testLoadedLibrary() {
    NativeTestSupport.assumeNativeAvailable();
    String info = NativeCompressionLibrary.getBuildInfo();
    assertTrue(info.contains("build " + NativeCompressionLibrary.getBuildId()), info);
    assertTrue(info.contains("abi " + LibraryJni.ABI_VERSION), info);
    assertTrue(info.contains("lz4 1.11.1"), info);
    assertTrue(info.contains("zstd 1.6.0"), info);
    assertTrue(info.contains(NativeCompressionLibrary.NATIVE_RESOURCE_DIR)
      || System.getProperty(NativeCompressionLibrary.PATH_PROPERTY) != null, info);
    assertNotNull(NativeCompressionLibrary.getPlatform());
    // Kernels are shared, immutable instances.
    assertTrue(NativeCompressionLibrary.lz4() == NativeCompressionLibrary.lz4());
    assertEquals(16, NativeCompressionLibrary.lz4().maxCompressedLength(0));
    assertEquals(ZstdJniKernel.MAX_INPUT_SIZE + (ZstdJniKernel.MAX_INPUT_SIZE >>> 8),
      NativeCompressionLibrary.zstd(3, false).maxCompressedLength(ZstdJniKernel.MAX_INPUT_SIZE));
    assertTrue(NativeCompressionLibrary.snappy() == NativeCompressionLibrary.snappy());
    assertEquals(32, NativeCompressionLibrary.snappy().maxCompressedLength(0));
  }

  /**
   * The bundled library is extracted into a file of its own that only its owner can read or write,
   * the file the loader created under a new name.
   */
  @Test
  public void testExtractedLibraryIsPrivate(@TempDir Path dir) throws IOException {
    byte[] content = new byte[150_000];
    for (int i = 0; i < content.length; i++) {
      content[i] = (byte) (i * 31 + (i >>> 9));
    }
    Path file =
      NativeCompressionLibrary.extract(new ByteArrayInputStream(content), dir, "libtest-", ".so");
    try {
      assertEquals(dir, file.getParent());
      String name = file.getFileName().toString();
      assertTrue(name.startsWith("libtest-") && name.endsWith(".so"), name);
      assertArrayEquals(content, Files.readAllBytes(file));
      PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class);
      if (view != null) {
        assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
          view.readAttributes().permissions());
      }
    } finally {
      Files.deleteIfExists(file);
    }
  }

  @Test
  public void testPlatformMapping() {
    String os = System.getProperty("os.name");
    String platform = NativeCompressionLibrary.getPlatform();
    if (os.startsWith("Linux") || os.startsWith("Mac")) {
      assertNotNull(platform, "supported OS must map to a platform");
    }
  }
}
