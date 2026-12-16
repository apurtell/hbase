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

import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary;
import org.apache.yetus.audience.InterfaceAudience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The settings and the library availability handling shared by every codec with native kernels. A
 * codec with native kernels is opted into by configuring its class as the codec of its algorithm;
 * these settings then apply to all such codecs alike, and each codec keeps reading the settings of
 * its Java codec (buffer size, level and so on). Settings:
 * <ul>
 * <li>{@value #COMPRESS_KEY} and {@value #DECOMPRESS_KEY} (default true): use the native kernel for
 * that direction; false uses the Java kernel.</li>
 * <li>{@value #REQUIRED_KEY} (default false): when the native library is unavailable, configuring a
 * codec with native kernels fails with an {@link IllegalStateException} instead of falling back to
 * the Java kernels. The fallback logs one warning per JVM.</li>
 * </ul>
 * A native kernel, where chosen, still leaves inputs below a fixed size to the Java kernel: every
 * call into the native library has a fixed cost, about 130 ns on Graviton, that the native kernel's
 * speed does not repay on a short input. The sizes are constants of this class, measured per
 * algorithm and direction.
 */
@InterfaceAudience.Private
public final class NativeKernels {

  private static final Logger LOG = LoggerFactory.getLogger(NativeKernels.class);

  /** The prefix of every setting of the codecs with native kernels. */
  public static final String KEY_PREFIX = "hbase.io.compress.native.";
  public static final String COMPRESS_KEY = KEY_PREFIX + "compress";
  public static final String DECOMPRESS_KEY = KEY_PREFIX + "decompress";
  public static final String REQUIRED_KEY = KEY_PREFIX + "required";

  /**
   * The input length from which LZ4 compressors with native kernels compress with the native
   * kernel; shorter inputs go to the Java kernel. Measured on Graviton for WAL values and RPC cell
   * blocks, the Java kernel is faster up to 48 to 96 bytes depending on the input and the JDK (17
   * or 21), and slower from 64 to 128 bytes.
   */
  public static final int LZ4_NATIVE_COMPRESS_MIN = 80;

  /**
   * The compressed input length from which LZ4 decompressors with native kernels decompress with
   * the native kernel; shorter inputs go to the Java kernel. The compressed length is used because
   * callers know it, while the output capacity is often a whole buffer. Measured on Graviton for
   * WAL values and RPC cell blocks, the Java kernel is faster up to about 215 compressed bytes (JDK
   * 21) or 260 (JDK 17), and slower from about 245 (JDK 21) or 300 (JDK 17).
   */
  public static final int LZ4_NATIVE_DECOMPRESS_MIN = 256;

  /**
   * The input length from which Snappy compressors with native kernels compress with the native
   * kernel; shorter inputs go to the Java kernel. Measured on Graviton for WAL values and RPC cell
   * blocks, JDK 17 and 21, the Java kernel is faster up to 96 bytes and slower from 112.
   */
  public static final int SNAPPY_NATIVE_COMPRESS_MIN = 112;

  /**
   * The compressed input length from which Snappy decompressors with native kernels decompress with
   * the native kernel; shorter inputs go to the Java kernel. Measured on Graviton, JDK 17 and 21,
   * the Java kernel is faster up to about 250 compressed bytes of RPC cell blocks and 370 of WAL
   * values, and slower from about 295 and 430.
   */
  public static final int SNAPPY_NATIVE_DECOMPRESS_MIN = 384;

  private static final AtomicBoolean WARNED = new AtomicBoolean();

  private final boolean compress;
  private final boolean decompress;

  private NativeKernels(boolean compress, boolean decompress) {
    this.compress = compress;
    this.decompress = decompress;
  }

  /**
   * Chooses the kernels for a codec from the configuration and the availability of the native
   * library.
   * @param conf      the codec's configuration
   * @param algorithm the algorithm's name, for messages
   * @throws IllegalStateException when a native kernel is wanted and required but the library is
   *                               unavailable
   */
  public static NativeKernels select(Configuration conf, String algorithm) {
    boolean compress = conf.getBoolean(COMPRESS_KEY, true);
    boolean decompress = conf.getBoolean(DECOMPRESS_KEY, true);
    if ((compress || decompress) && !NativeCompressionLibrary.isAvailable()) {
      String reason = NativeCompressionLibrary.getUnavailableReason();
      if (conf.getBoolean(REQUIRED_KEY, false)) {
        throw new IllegalStateException(
          "Native " + algorithm + " is required (" + REQUIRED_KEY
            + "=true) but the native compression library is unavailable: " + reason,
          NativeCompressionLibrary.getUnavailableCause());
      }
      if (WARNED.compareAndSet(false, true)) {
        LOG.warn("The native compression library is unavailable, codecs with native kernels"
          + " use the Java kernels: {}", reason);
      }
      return new NativeKernels(false, false);
    }
    return new NativeKernels(compress, decompress);
  }

  /** Whether compressors use the native kernel. */
  public boolean compress() {
    return compress;
  }

  /** Whether decompressors use the native kernel. */
  public boolean decompress() {
    return decompress;
  }
}
