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
import java.lang.invoke.VarHandle;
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
 * is bounds checked by the JVM against the whole array or buffer; an access outside it throws
 * {@link IndexOutOfBoundsException}.
 * <p>
 * The generic kernels touch memory only through this class (the dedicated byte array kernels and
 * the Zstandard compressor keep their own array accessors), so that a runtime that offers faster
 * access can be given an alternative implementation of this one class (for example in a
 * multi-release jar) without any change to the kernels. Offsets are long so that the kernels' own
 * arithmetic needs no overflow handling; every offset that reaches an access has passed the
 * kernel's checks against limits that are themselves valid int indexes.
 */
@InterfaceAudience.Private
public final class ByteAccess {

  /*
   * The VarHandles below must be used directly, not via non-static aliases. Non-static usage of a
   * VarHandle is much slower than static usage. The call sites below pass exactly the coordinate
   * types the handles expect (byte[] or ByteBuffer, and int), so that each invocation links
   * directly without an adaptation.
   */
  private static final VarHandle BYTE_ARRAY_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE =
    MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle BYTE_ARRAY_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE =
    MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle BYTE_ARRAY_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE =
    MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle BYTE_BUFFER_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE =
    MethodHandles.byteBufferViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle BYTE_BUFFER_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE =
    MethodHandles.byteBufferViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle BYTE_BUFFER_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE =
    MethodHandles.byteBufferViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

  private ByteAccess() {
  }

  /**
   * Returns the base through which the kernels address a buffer's memory: its backing array if it
   * has an accessible one, otherwise a duplicate of the buffer that spans its whole capacity, so
   * that offsets are absolute indexes into the buffer whatever its position and limit.
   */
  public static Object base(ByteBuffer buffer) {
    if (buffer.hasArray()) {
      return buffer.array();
    }
    return buffer.duplicate().clear();
  }

  /**
   * Returns the offset, relative to {@link #base(ByteBuffer)}, of index zero of the buffer. Add the
   * buffer's position or limit to it to get the offset of that position or limit.
   */
  public static long baseOffset(ByteBuffer buffer) {
    return buffer.hasArray() ? buffer.arrayOffset() : 0;
  }

  public static byte getByte(Object base, long offset) {
    if (base instanceof byte[]) {
      return ((byte[]) base)[(int) offset];
    }
    return ((ByteBuffer) base).get((int) offset);
  }

  public static void putByte(Object base, long offset, byte value) {
    if (base instanceof byte[]) {
      ((byte[]) base)[(int) offset] = value;
    } else {
      ((ByteBuffer) base).put((int) offset, value);
    }
  }

  public static short getShort(Object base, long offset) {
    if (base instanceof byte[]) {
      return (short) BYTE_ARRAY_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((byte[]) base,
        (int) offset);
    }
    return (short) BYTE_BUFFER_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((ByteBuffer) base,
      (int) offset);
  }

  public static void putShort(Object base, long offset, short value) {
    if (base instanceof byte[]) {
      BYTE_ARRAY_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set((byte[]) base, (int) offset, value);
    } else {
      BYTE_BUFFER_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set((ByteBuffer) base, (int) offset, value);
    }
  }

  public static int getInt(Object base, long offset) {
    if (base instanceof byte[]) {
      return (int) BYTE_ARRAY_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((byte[]) base, (int) offset);
    }
    return (int) BYTE_BUFFER_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((ByteBuffer) base, (int) offset);
  }

  public static void putInt(Object base, long offset, int value) {
    if (base instanceof byte[]) {
      BYTE_ARRAY_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set((byte[]) base, (int) offset, value);
    } else {
      BYTE_BUFFER_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set((ByteBuffer) base, (int) offset, value);
    }
  }

  public static long getLong(Object base, long offset) {
    if (base instanceof byte[]) {
      return (long) BYTE_ARRAY_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((byte[]) base, (int) offset);
    }
    return (long) BYTE_BUFFER_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((ByteBuffer) base,
      (int) offset);
  }

  public static void putLong(Object base, long offset, long value) {
    if (base instanceof byte[]) {
      BYTE_ARRAY_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set((byte[]) base, (int) offset, value);
    } else {
      BYTE_BUFFER_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set((ByteBuffer) base, (int) offset, value);
    }
  }

  /*
   * Accessors for kernels specialized for byte arrays. They take the array and an int index
   * directly, so there is no dispatch on the kind of base, and the JIT sees plain array view
   * accesses whose range checks it can combine. The byte order is little-endian, as above.
   */

  public static short getShort(byte[] base, int index) {
    return (short) BYTE_ARRAY_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get(base, index);
  }

  public static void putShort(byte[] base, int index, short value) {
    BYTE_ARRAY_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set(base, index, value);
  }

  public static int getInt(byte[] base, int index) {
    return (int) BYTE_ARRAY_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get(base, index);
  }

  public static void putInt(byte[] base, int index, int value) {
    BYTE_ARRAY_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set(base, index, value);
  }

  public static long getLong(byte[] base, int index) {
    return (long) BYTE_ARRAY_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get(base, index);
  }

  public static void putLong(byte[] base, int index, long value) {
    BYTE_ARRAY_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set(base, index, value);
  }

  /**
   * Copies {@code length} bytes. The source and destination may be the same base, and the ranges
   * may overlap; the result is then as if the source had first been copied to a temporary buffer.
   */
  public static void copyMemory(Object srcBase, long srcOffset, Object dstBase, long dstOffset,
    long length) {
    int len = (int) length;
    if (len != length) {
      throw new IndexOutOfBoundsException("Copy length out of range: " + length);
    }
    if (srcBase instanceof byte[]) {
      if (dstBase instanceof byte[]) {
        System.arraycopy((byte[]) srcBase, (int) srcOffset, (byte[]) dstBase, (int) dstOffset, len);
      } else {
        ((ByteBuffer) dstBase).put((int) dstOffset, (byte[]) srcBase, (int) srcOffset, len);
      }
    } else if (dstBase instanceof byte[]) {
      ((ByteBuffer) srcBase).get((int) srcOffset, (byte[]) dstBase, (int) dstOffset, len);
    } else {
      ((ByteBuffer) dstBase).put((int) dstOffset, (ByteBuffer) srcBase, (int) srcOffset, len);
    }
  }
}
