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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.apache.hadoop.hbase.unsafe.HBasePlatformDependent;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Memory access of tier 8, for the Java 8 class library.
 * <p>
 * Java 8 has no VarHandles, and its heap buffers assemble multi-byte values a byte at a time, so
 * multi-byte values in byte arrays are read and written with the unaligned accessors of
 * {@code sun.misc.Unsafe}, reached through {@link HBasePlatformDependent}, as the rest of HBase
 * does on Java 8. Every such access is first checked against the bounds of the array and throws
 * {@link ArrayIndexOutOfBoundsException} when outside them, so the kernels see exactly the
 * behaviour of the VarHandle accessors of the later tiers. Where {@code Unsafe} or unaligned access
 * is not available the values are assembled from single bytes instead. Buffers are accessed through
 * their own absolute get and put methods, with the little-endian order that
 * {@link ByteAccess#base(ByteBuffer)} gives the duplicate it returns.
 */
@InterfaceAudience.Private
final class MemoryAccess8 extends MemoryAccess {

  private static final boolean UNSAFE =
    HBasePlatformDependent.isUnsafeAvailable() && HBasePlatformDependent.unaligned();
  private static final long BYTE_ARRAY_BASE_OFFSET =
    UNSAFE ? HBasePlatformDependent.arrayBaseOffset(byte[].class) : 0;
  private static final boolean BIG_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.BIG_ENDIAN;

  MemoryAccess8() {
  }

  private static void checkIndex(byte[] base, int index, int size) {
    if (index < 0 || index > base.length - size) {
      throw new ArrayIndexOutOfBoundsException("Index " + index + " out of bounds for an access of "
        + size + " bytes in an array of " + base.length + " bytes");
    }
  }

  private static ByteBuffer buffer(Object base) {
    return (ByteBuffer) base;
  }

  /**
   * Checks a range of a buffer returned by {@link ByteAccess#base(ByteBuffer)} against its
   * capacity, so that a copy outside it throws {@link IndexOutOfBoundsException}, as the absolute
   * bulk methods of later Java releases do, rather than what moving the position would throw.
   */
  private static void checkRange(ByteBuffer buffer, long offset, int length) {
    if (offset < 0 || length < 0 || offset > buffer.capacity() - length) {
      throw new IndexOutOfBoundsException("Range [" + offset + ", " + offset + " + " + length
        + ") out of bounds for a buffer of " + buffer.capacity() + " bytes");
    }
  }

  @Override
  public byte getByte(Object base, long offset) {
    if (base instanceof byte[]) {
      return ((byte[]) base)[(int) offset];
    }
    return buffer(base).get((int) offset);
  }

  @Override
  public void putByte(Object base, long offset, byte value) {
    if (base instanceof byte[]) {
      ((byte[]) base)[(int) offset] = value;
    } else {
      buffer(base).put((int) offset, value);
    }
  }

  @Override
  public short getShort(Object base, long offset) {
    if (base instanceof byte[]) {
      return getShort((byte[]) base, (int) offset);
    }
    return buffer(base).getShort((int) offset);
  }

  @Override
  public void putShort(Object base, long offset, short value) {
    if (base instanceof byte[]) {
      putShort((byte[]) base, (int) offset, value);
    } else {
      buffer(base).putShort((int) offset, value);
    }
  }

  @Override
  public int getInt(Object base, long offset) {
    if (base instanceof byte[]) {
      return getInt((byte[]) base, (int) offset);
    }
    return buffer(base).getInt((int) offset);
  }

  @Override
  public void putInt(Object base, long offset, int value) {
    if (base instanceof byte[]) {
      putInt((byte[]) base, (int) offset, value);
    } else {
      buffer(base).putInt((int) offset, value);
    }
  }

  @Override
  public long getLong(Object base, long offset) {
    if (base instanceof byte[]) {
      return getLong((byte[]) base, (int) offset);
    }
    return buffer(base).getLong((int) offset);
  }

  @Override
  public void putLong(Object base, long offset, long value) {
    if (base instanceof byte[]) {
      putLong((byte[]) base, (int) offset, value);
    } else {
      buffer(base).putLong((int) offset, value);
    }
  }

  @Override
  public short getShort(byte[] base, int index) {
    checkIndex(base, index, 2);
    if (UNSAFE) {
      short value = HBasePlatformDependent.getShort(base, BYTE_ARRAY_BASE_OFFSET + index);
      return BIG_ENDIAN ? Short.reverseBytes(value) : value;
    }
    return (short) ((base[index] & 0xFF) | (base[index + 1] << 8));
  }

  @Override
  public void putShort(byte[] base, int index, short value) {
    checkIndex(base, index, 2);
    if (UNSAFE) {
      HBasePlatformDependent.putShort(base, BYTE_ARRAY_BASE_OFFSET + index,
        BIG_ENDIAN ? Short.reverseBytes(value) : value);
    } else {
      base[index] = (byte) value;
      base[index + 1] = (byte) (value >>> 8);
    }
  }

  @Override
  public int getInt(byte[] base, int index) {
    checkIndex(base, index, 4);
    if (UNSAFE) {
      int value = HBasePlatformDependent.getInt(base, BYTE_ARRAY_BASE_OFFSET + index);
      return BIG_ENDIAN ? Integer.reverseBytes(value) : value;
    }
    return (base[index] & 0xFF) | (base[index + 1] & 0xFF) << 8 | (base[index + 2] & 0xFF) << 16
      | base[index + 3] << 24;
  }

  @Override
  public void putInt(byte[] base, int index, int value) {
    checkIndex(base, index, 4);
    if (UNSAFE) {
      HBasePlatformDependent.putInt(base, BYTE_ARRAY_BASE_OFFSET + index,
        BIG_ENDIAN ? Integer.reverseBytes(value) : value);
    } else {
      base[index] = (byte) value;
      base[index + 1] = (byte) (value >>> 8);
      base[index + 2] = (byte) (value >>> 16);
      base[index + 3] = (byte) (value >>> 24);
    }
  }

  @Override
  public long getLong(byte[] base, int index) {
    checkIndex(base, index, 8);
    if (UNSAFE) {
      long value = HBasePlatformDependent.getLong(base, BYTE_ARRAY_BASE_OFFSET + index);
      return BIG_ENDIAN ? Long.reverseBytes(value) : value;
    }
    return (getInt(base, index) & 0xFFFF_FFFFL) | ((long) getInt(base, index + 4) << 32);
  }

  @Override
  public void putLong(byte[] base, int index, long value) {
    checkIndex(base, index, 8);
    if (UNSAFE) {
      HBasePlatformDependent.putLong(base, BYTE_ARRAY_BASE_OFFSET + index,
        BIG_ENDIAN ? Long.reverseBytes(value) : value);
    } else {
      putInt(base, index, (int) value);
      putInt(base, index + 4, (int) (value >>> 32));
    }
  }

  @Override
  public void copyMemory(Object srcBase, long srcOffset, Object dstBase, long dstOffset,
    long length) {
    int len = (int) length;
    if (len != length) {
      throw new IndexOutOfBoundsException("Copy length out of range: " + length);
    }
    if (!(srcBase instanceof byte[])) {
      checkRange(buffer(srcBase), srcOffset, len);
    }
    if (!(dstBase instanceof byte[])) {
      checkRange(buffer(dstBase), dstOffset, len);
    }
    if (srcBase instanceof byte[]) {
      if (dstBase instanceof byte[]) {
        System.arraycopy((byte[]) srcBase, (int) srcOffset, (byte[]) dstBase, (int) dstOffset, len);
      } else {
        ByteBuffer dst = buffer(dstBase).duplicate();
        dst.position((int) dstOffset);
        dst.put((byte[]) srcBase, (int) srcOffset, len);
      }
    } else if (dstBase instanceof byte[]) {
      ByteBuffer src = buffer(srcBase).duplicate();
      src.position((int) srcOffset);
      src.get((byte[]) dstBase, (int) dstOffset, len);
    } else {
      ByteBuffer src = buffer(srcBase).duplicate();
      src.limit((int) srcOffset + len);
      src.position((int) srcOffset);
      ByteBuffer dst = buffer(dstBase).duplicate();
      dst.position((int) dstOffset);
      if (srcBase == dstBase) {
        // The ranges may overlap: copy through a temporary array
        byte[] temp = new byte[len];
        src.get(temp);
        dst.put(temp);
      } else {
        dst.put(src);
      }
    }
  }
}
