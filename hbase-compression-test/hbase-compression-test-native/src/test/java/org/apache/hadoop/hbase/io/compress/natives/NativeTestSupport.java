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
package org.apache.hadoop.hbase.io.compress.natives;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary;

/**
 * Native library checks for the tests of the native codecs. Tests that need the library are skipped
 * when it is unavailable, unless the system property {@value #REQUIRED_PROPERTY} is true, when they
 * fail instead.
 */
final class NativeTestSupport {

  static final String REQUIRED_PROPERTY = "hbase.test.native.required";

  private NativeTestSupport() {
  }

  static boolean isRequired() {
    return Boolean.getBoolean(REQUIRED_PROPERTY);
  }

  /** Skips the test, or fails it when the library is required, if the library is unavailable. */
  static void assumeNative() {
    if (NativeCompressionLibrary.isAvailable()) {
      return;
    }
    String reason =
      "native compression library unavailable: " + NativeCompressionLibrary.getUnavailableReason();
    if (isRequired()) {
      fail(reason + " (" + REQUIRED_PROPERTY + "=true)");
    }
    assumeTrue(false, reason);
  }

  /** Sets the native codecs to fail rather than fall back to the Java kernels. */
  static Configuration requireNative(Configuration conf) {
    conf.setBoolean(NativeKernels.REQUIRED_KEY, true);
    return conf;
  }
}
