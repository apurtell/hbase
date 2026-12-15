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

import java.nio.ByteBuffer;

/**
 * LZ4 JNI entry points. Each returns a non-negative result or a negative native status (see
 * {@link org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionException}). Callers
 * validate every argument first; see {@link Lz4JniKernel}. Each array is followed by its length and
 * each buffer by its capacity, which the native side checks every range against again, so it needs
 * no JNI call to read them.
 * <p>
 * Byte arrays are accessed with JNI critical array access for the duration of the call, or, in the
 * {@code *Copy} variants, through region copies. Direct buffers are accessed through their native
 * address, by absolute index.
 */
final class Lz4Jni {

  private Lz4Jni() {
  }

  static native int maxCompressedLength(int srcLen);

  static native int compressBytes(byte[] src, int srcSize, int srcOff, int srcLen, byte[] dst,
    int dstSize, int dstOff, int dstLen, int level);

  static native int compressDirect(ByteBuffer src, int srcCapacity, int srcPos, int srcLen,
    ByteBuffer dst, int dstCapacity, int dstPos, int dstLen, int level);

  static native int decompressBytes(byte[] src, int srcSize, int srcOff, int srcLen, byte[] dst,
    int dstSize, int dstOff, int dstLen);

  /** As compressBytes, through JNI region copies into native memory allocated for the call. */
  static native int compressBytesCopy(byte[] src, int srcSize, int srcOff, int srcLen, byte[] dst,
    int dstSize, int dstOff, int dstLen, int level);

  /** As decompressBytes, through JNI region copies into native memory allocated for the call. */
  static native int decompressBytesCopy(byte[] src, int srcSize, int srcOff, int srcLen, byte[] dst,
    int dstSize, int dstOff, int dstLen);

  static native int decompressDirect(ByteBuffer src, int srcCapacity, int srcPos, int srcLen,
    ByteBuffer dst, int dstCapacity, int dstPos, int dstLen);
}
