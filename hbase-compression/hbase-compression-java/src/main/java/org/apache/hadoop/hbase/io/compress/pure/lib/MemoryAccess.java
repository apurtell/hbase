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
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Memory access of one implementation tier, see {@link Tier}.
 * <p>
 * The methods taking an {@code Object} base and a long offset address memory as {@link ByteAccess}
 * describes: the base is a byte array, with the offset an index into it, or a buffer returned by
 * {@link ByteAccess#base(java.nio.ByteBuffer)}, with the offset an absolute index into the buffer.
 * The methods taking a byte array and an int index serve the kernels specialized for byte arrays.
 * Multi-byte values are little-endian whatever the platform's byte order. Every access outside the
 * array or buffer throws {@link IndexOutOfBoundsException}.
 * <p>
 * Implementations are stateless. Code that uses one keeps it in a static final field, so that the
 * JIT compiler knows its exact class and compiles each call as a direct, inlined call.
 */
@InterfaceAudience.Private
public abstract class MemoryAccess {

  /** For subclasses, which are package-private and instantiated through {@link Tier}. */
  MemoryAccess() {
  }

  /**
   * Returns the memory access implementation of exactly the given tier, for tests and benchmarks
   * that compare tiers in one JVM. The codec library itself uses the implementation of the selected
   * tier, {@link ByteAccess#memoryAccess()}, everywhere. Throws {@link IllegalStateException} if
   * that tier is not available.
   */
  public static MemoryAccess ofTier(int tier) {
    MemoryAccess access = Tier.instantiate(MethodHandles.lookup(), MemoryAccess.class, tier);
    if (access == null) {
      throw new IllegalStateException("Memory access of tier " + tier + " is not available");
    }
    return access;
  }

  public abstract byte getByte(Object base, long offset);

  public abstract void putByte(Object base, long offset, byte value);

  public abstract short getShort(Object base, long offset);

  public abstract void putShort(Object base, long offset, short value);

  public abstract int getInt(Object base, long offset);

  public abstract void putInt(Object base, long offset, int value);

  public abstract long getLong(Object base, long offset);

  public abstract void putLong(Object base, long offset, long value);

  public abstract short getShort(byte[] base, int index);

  public abstract void putShort(byte[] base, int index, short value);

  public abstract int getInt(byte[] base, int index);

  public abstract void putInt(byte[] base, int index, int value);

  public abstract long getLong(byte[] base, int index);

  public abstract void putLong(byte[] base, int index, long value);

  /**
   * Copies {@code length} bytes. The source and destination may be the same base, and the ranges
   * may overlap; the result is then as if the source had first been copied to a temporary buffer. A
   * length outside the int range throws {@link IndexOutOfBoundsException}.
   */
  public abstract void copyMemory(Object srcBase, long srcOffset, Object dstBase, long dstOffset,
    long length);
}
