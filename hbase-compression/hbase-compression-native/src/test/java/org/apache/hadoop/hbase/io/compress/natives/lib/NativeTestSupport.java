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

import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Assumptions;

/** Test helper: skips a test when the native library is absent, unless it is required. */
public final class NativeTestSupport {

  /** Set by the native profile: the library must load, so tests fail instead of skipping. */
  static final String REQUIRED_PROPERTY = "hbase.test.native.required";

  private NativeTestSupport() {
  }

  public static void assumeNativeAvailable() {
    if (NativeCompressionLibrary.isAvailable()) {
      return;
    }
    String reason = NativeCompressionLibrary.getUnavailableReason();
    if (Boolean.getBoolean(REQUIRED_PROPERTY)) {
      Throwable cause = NativeCompressionLibrary.getUnavailableCause();
      if (cause != null) {
        cause.printStackTrace();
      }
      fail("native library required but unavailable: " + reason);
    }
    Assumptions
      .abort("Skipping: native library unavailable (build with -Pnative to test it): " + reason);
  }
}
