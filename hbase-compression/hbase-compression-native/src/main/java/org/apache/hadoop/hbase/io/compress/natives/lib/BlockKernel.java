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

import java.nio.ByteBuffer;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * A one-shot block compression kernel: each call compresses or decompresses one complete block from
 * a source range into a destination range.
 * <p>
 * Ranges are explicit. A byte array range is {@code [off, off + len)} of the array. A buffer range
 * is {@code [pos, pos + len)} of a direct buffer, by absolute index; the buffer's position and
 * limit are neither used as defaults nor changed, but the range must lie within the limit. Every
 * argument is validated before any native code runs: a null array or buffer throws
 * {@link NullPointerException}, a range outside its array or buffer limit throws
 * {@link IndexOutOfBoundsException}, a heap buffer, a read-only destination buffer or overlapping
 * source and destination ranges throw {@link IllegalArgumentException}. Heap buffers are passed
 * through the array overloads, using {@link ByteBuffer#array()} and
 * {@link ByteBuffer#arrayOffset()}. The native library checks every range again and never reads or
 * writes outside the given ranges.
 * <p>
 * Failures reported by the native code, such as malformed input or a destination that is too small,
 * throw {@link NativeCompressionException}. After a failure the destination range may hold partial
 * output; nothing outside it has been written.
 * <p>
 * <b>Concurrency.</b> Implementations are immutable and hold no per-call state, so one instance may
 * be used by any number of threads at once. The caller must not modify the source range, or read or
 * modify the destination range, from another thread while a call is running; the result of such a
 * race is unspecified, but it cannot cause access outside the ranges.
 */
@InterfaceAudience.Private
public interface BlockKernel {

  /**
   * Returns the largest compressed size {@link #compress} can produce for {@code srcLen} input
   * bytes. A destination of at least this size never fails for lack of space.
   * @throws IllegalArgumentException if {@code srcLen} is negative or above the codec's limit
   */
  int maxCompressedLength(int srcLen);

  /**
   * Compresses {@code src[srcOff, srcOff + srcLen)} into {@code dst[dstOff, dstOff + dstCap)}.
   * Returns the number of compressed bytes written at {@code dstOff}.
   */
  int compress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap);

  /**
   * Compresses the source range of a direct buffer into the destination range of a direct buffer.
   * Returns the number of compressed bytes written at {@code dstPos}.
   */
  int compress(ByteBuffer src, int srcPos, int srcLen, ByteBuffer dst, int dstPos, int dstCap);

  /**
   * Decompresses one complete block from {@code src[srcOff, srcOff + srcLen)} into
   * {@code dst[dstOff, dstOff + dstCap)}. Returns the number of decompressed bytes written at
   * {@code dstOff}.
   */
  int decompress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap);

  /**
   * Decompresses one complete block from the source range of a direct buffer into the destination
   * range of a direct buffer. Returns the number of decompressed bytes written at {@code dstPos}.
   */
  int decompress(ByteBuffer src, int srcPos, int srcLen, ByteBuffer dst, int dstPos, int dstCap);
}
