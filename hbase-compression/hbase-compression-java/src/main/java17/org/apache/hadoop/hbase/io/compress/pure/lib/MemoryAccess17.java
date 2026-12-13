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
 * Memory access of tier 17, built on the byte array and byte buffer view VarHandles with
 * little-endian order, plain array or absolute buffer access for single bytes, and
 * {@code System.arraycopy} or the absolute bulk buffer methods for copies. Every access is bounds
 * checked by the JVM.
 */
@InterfaceAudience.Private
class MemoryAccess17 extends MemoryAccess {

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

  MemoryAccess17() {
  }

  @Override
  public byte getByte(Object base, long offset) {
    if (base instanceof byte[]) {
      return ((byte[]) base)[(int) offset];
    }
    return ((ByteBuffer) base).get((int) offset);
  }

  @Override
  public void putByte(Object base, long offset, byte value) {
    if (base instanceof byte[]) {
      ((byte[]) base)[(int) offset] = value;
    } else {
      ((ByteBuffer) base).put((int) offset, value);
    }
  }

  @Override
  public short getShort(Object base, long offset) {
    if (base instanceof byte[]) {
      return (short) BYTE_ARRAY_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((byte[]) base,
        (int) offset);
    }
    return (short) BYTE_BUFFER_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((ByteBuffer) base,
      (int) offset);
  }

  @Override
  public void putShort(Object base, long offset, short value) {
    if (base instanceof byte[]) {
      BYTE_ARRAY_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set((byte[]) base, (int) offset, value);
    } else {
      BYTE_BUFFER_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set((ByteBuffer) base, (int) offset, value);
    }
  }

  @Override
  public int getInt(Object base, long offset) {
    if (base instanceof byte[]) {
      return (int) BYTE_ARRAY_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((byte[]) base, (int) offset);
    }
    return (int) BYTE_BUFFER_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((ByteBuffer) base, (int) offset);
  }

  @Override
  public void putInt(Object base, long offset, int value) {
    if (base instanceof byte[]) {
      BYTE_ARRAY_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set((byte[]) base, (int) offset, value);
    } else {
      BYTE_BUFFER_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set((ByteBuffer) base, (int) offset, value);
    }
  }

  @Override
  public long getLong(Object base, long offset) {
    if (base instanceof byte[]) {
      return (long) BYTE_ARRAY_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((byte[]) base, (int) offset);
    }
    return (long) BYTE_BUFFER_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get((ByteBuffer) base,
      (int) offset);
  }

  @Override
  public void putLong(Object base, long offset, long value) {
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

  @Override
  public short getShort(byte[] base, int index) {
    return (short) BYTE_ARRAY_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get(base, index);
  }

  @Override
  public void putShort(byte[] base, int index, short value) {
    BYTE_ARRAY_SHORT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set(base, index, value);
  }

  @Override
  public int getInt(byte[] base, int index) {
    return (int) BYTE_ARRAY_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get(base, index);
  }

  @Override
  public void putInt(byte[] base, int index, int value) {
    BYTE_ARRAY_INT_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set(base, index, value);
  }

  @Override
  public long getLong(byte[] base, int index) {
    return (long) BYTE_ARRAY_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE.get(base, index);
  }

  @Override
  public void putLong(byte[] base, int index, long value) {
    BYTE_ARRAY_LONG_VIEW_LITTLE_ENDIAN_VAR_HANDLE.set(base, index, value);
  }

  @Override
  public void copyMemory(Object srcBase, long srcOffset, Object dstBase, long dstOffset,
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
