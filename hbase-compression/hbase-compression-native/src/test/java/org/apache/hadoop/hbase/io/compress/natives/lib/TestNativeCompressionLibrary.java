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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.apache.hadoop.hbase.io.compress.natives.lib.jni.LibraryJni;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
    }
  }

  @Test
  public void testLoadedLibrary() {
    NativeTestSupport.assumeNativeAvailable();
    String info = NativeCompressionLibrary.getBuildInfo();
    assertTrue(info.contains("build " + NativeCompressionLibrary.getBuildId()), info);
    assertTrue(info.contains("abi " + LibraryJni.ABI_VERSION), info);
    assertTrue(info.contains("lz4 1.11.1"), info);
    assertTrue(info.contains(NativeCompressionLibrary.NATIVE_RESOURCE_DIR)
      || System.getProperty(NativeCompressionLibrary.PATH_PROPERTY) != null, info);
    assertNotNull(NativeCompressionLibrary.getPlatform());
    // Kernels are shared, immutable instances.
    assertTrue(NativeCompressionLibrary.lz4() == NativeCompressionLibrary.lz4());
    assertEquals(16, NativeCompressionLibrary.lz4().maxCompressedLength(0));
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
