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
package org.apache.hadoop.hbase.io.compress.natives.lib.jni;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * JNI entry points that describe the loaded library. Internal: used by
 * {@link org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary} after loading,
 * and only callable once the library is loaded.
 */
@InterfaceAudience.Private
public final class LibraryJni {

  /**
   * Version of the contract between the Java binding and the library: the native methods, their
   * arguments and their status codes. Change it with any such change. This is the only definition:
   * javac generates the header the JNI layer is compiled with, so the library returns the value the
   * classes it was built with had.
   */
  public static final int ABI_VERSION = 3;

  private LibraryJni() {
  }

  /** Returns the binding ABI version the library was built for. */
  public static native int abiVersion();

  /** Returns the build id the library was built with. */
  public static native String buildId();

  /** Returns a description of the library build. */
  public static native String buildInfo();
}
