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
package org.apache.hadoop.hbase.io.compress.pure.lib;

import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Memory access for the codec kernels.
 * <p>
 * The kernels address memory as a base object and a long offset. The base is either a byte array,
 * in which case the offset is an index into the array, or a ByteBuffer returned by
 * {@link #base(ByteBuffer)}, in which case the offset is an absolute index into the buffer. Callers
 * get both from {@link #base(ByteBuffer)} and {@link #baseOffset(ByteBuffer)}, or use a byte array
 * and an array index directly, and otherwise treat the base as opaque. One kernel therefore serves
 * heap arrays, heap buffers and direct buffers, without copying data between them.
 * <p>
 * Multi-byte values are always read and written in little-endian byte order, the order the Snappy,
 * LZ4, LZO and Zstandard formats use, whatever the native byte order of the platform. Every access
 * is bounds checked against the whole array or buffer; an access outside it throws
 * {@link IndexOutOfBoundsException}.
 * <p>
 * The accessors delegate to the {@link MemoryAccess} implementation of the tier {@link Tier}
 * selects, which is held in a static final field, so the JIT compiler inlines it into the caller.
 * The kernels keep {@link #memoryAccess()} in a static final field of their own and call it
 * directly, which measured faster for the generic kernels on small direct buffers than calling
 * through the static methods here, which remain for other callers. Offsets are long so that the
 * kernels' own arithmetic needs no overflow handling; every offset that reaches an access has
 * passed the kernel's checks against limits that are themselves valid int indexes.
 */
@InterfaceAudience.Private
public final class ByteAccess {

  private static final MemoryAccess ACCESS = Tier.load(MethodHandles.lookup(), MemoryAccess.class);

  private ByteAccess() {
  }

  /** Returns the memory access implementation of the selected tier. */
  public static MemoryAccess memoryAccess() {
    return ACCESS;
  }

  /**
   * Returns the base through which the kernels address a buffer's memory: its backing array if it
   * has an accessible one, otherwise a little-endian duplicate of the buffer that spans its whole
   * capacity, so that offsets are absolute indexes into the buffer whatever its position and limit.
   */
  public static Object base(ByteBuffer buffer) {
    if (buffer.hasArray()) {
      return buffer.array();
    }
    ByteBuffer duplicate = buffer.duplicate();
    duplicate.clear();
    duplicate.order(ByteOrder.LITTLE_ENDIAN);
    return duplicate;
  }

  /**
   * Returns the offset, relative to {@link #base(ByteBuffer)}, of index zero of the buffer. Add the
   * buffer's position or limit to it to get the offset of that position or limit.
   */
  public static long baseOffset(ByteBuffer buffer) {
    return buffer.hasArray() ? buffer.arrayOffset() : 0;
  }

  public static byte getByte(Object base, long offset) {
    return ACCESS.getByte(base, offset);
  }

  public static void putByte(Object base, long offset, byte value) {
    ACCESS.putByte(base, offset, value);
  }

  public static short getShort(Object base, long offset) {
    return ACCESS.getShort(base, offset);
  }

  public static void putShort(Object base, long offset, short value) {
    ACCESS.putShort(base, offset, value);
  }

  public static int getInt(Object base, long offset) {
    return ACCESS.getInt(base, offset);
  }

  public static void putInt(Object base, long offset, int value) {
    ACCESS.putInt(base, offset, value);
  }

  public static long getLong(Object base, long offset) {
    return ACCESS.getLong(base, offset);
  }

  public static void putLong(Object base, long offset, long value) {
    ACCESS.putLong(base, offset, value);
  }

  public static short getShort(byte[] base, int index) {
    return ACCESS.getShort(base, index);
  }

  public static void putShort(byte[] base, int index, short value) {
    ACCESS.putShort(base, index, value);
  }

  public static int getInt(byte[] base, int index) {
    return ACCESS.getInt(base, index);
  }

  public static void putInt(byte[] base, int index, int value) {
    ACCESS.putInt(base, index, value);
  }

  public static long getLong(byte[] base, int index) {
    return ACCESS.getLong(base, index);
  }

  public static void putLong(byte[] base, int index, long value) {
    ACCESS.putLong(base, index, value);
  }

  /**
   * Copies {@code length} bytes. The source and destination may be the same base, and the ranges
   * may overlap; the result is then as if the source had first been copied to a temporary buffer.
   */
  public static void copyMemory(Object srcBase, long srcOffset, Object dstBase, long dstOffset,
    long length) {
    ACCESS.copyMemory(srcBase, srcOffset, dstBase, dstOffset, length);
  }
}
