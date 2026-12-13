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
package org.apache.hadoop.hbase.io.compress.pure;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ReadOnlyBufferException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests the memory access layer of the Java codecs. Multi-byte values must be little-endian in
 * memory whatever the platform's native byte order and whatever byte order a ByteBuffer is set to,
 * and byte arrays, heap buffers and direct buffers must behave the same.
 */
@Tag(SmallTests.TAG)
public class TestByteAccess {

  private static final int SIZE = 64;

  /** A view of some memory through ByteAccess, with a way to read back what is in it. */
  private static final class Region {
    final String name;
    final Object base;
    final long offset;
    final ByteBuffer backing;
    final byte[] array;
    final int arrayOffset;

    Region(String name, byte[] array, int arrayOffset) {
      this.name = name;
      this.base = array;
      this.offset = arrayOffset;
      this.backing = null;
      this.array = array;
      this.arrayOffset = arrayOffset;
    }

    Region(String name, ByteBuffer buffer) {
      this.name = name;
      this.base = ByteAccess.base(buffer);
      this.offset = ByteAccess.baseOffset(buffer) + buffer.position();
      this.backing = buffer;
      this.array = null;
      this.arrayOffset = 0;
    }

    /** The byte at index i of the region, read without ByteAccess. */
    byte get(int i) {
      return array != null ? array[arrayOffset + i] : backing.get(backing.position() + i);
    }

    void set(int i, byte b) {
      if (array != null) {
        array[arrayOffset + i] = b;
      } else {
        backing.put(backing.position() + i, b);
      }
    }

    @Override
    public String toString() {
      return name;
    }
  }

  /** Regions of SIZE bytes in every supported kind of memory, buffers in both byte orders. */
  private static List<Region> regions() {
    List<Region> regions = new ArrayList<>();
    regions.add(new Region("array", new byte[SIZE], 0));
    regions.add(new Region("array at offset 3", new byte[SIZE + 10], 3));
    for (ByteOrder order : new ByteOrder[] { ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN }) {
      regions.add(new Region("heap buffer " + order, ByteBuffer.allocate(SIZE).order(order)));
      regions
        .add(new Region("direct buffer " + order, ByteBuffer.allocateDirect(SIZE).order(order)));
      ByteBuffer heap = ByteBuffer.allocate(SIZE + 20);
      heap.position(7);
      regions.add(new Region("heap buffer slice " + order, heap.slice().order(order)));
      ByteBuffer direct = ByteBuffer.allocateDirect(SIZE + 20);
      direct.position(9);
      regions.add(new Region("direct buffer slice " + order, direct.slice().order(order)));
      ByteBuffer positioned = ByteBuffer.allocateDirect(SIZE + 20).order(order);
      positioned.position(11);
      positioned.limit(11 + SIZE);
      regions.add(new Region("direct buffer at position 11 " + order, positioned));
    }
    return regions;
  }

  /** The value of {@code size} bytes at index i of the region, composed little-endian by hand. */
  private static long littleEndian(Region region, int i, int size) {
    long value = 0;
    for (int b = size - 1; b >= 0; b--) {
      value = (value << 8) | (region.get(i + b) & 0xFF);
    }
    return value;
  }

  @Test
  public void testReadsAreLittleEndian() {
    Random rand = new Random(1);
    for (Region region : regions()) {
      for (int i = 0; i < SIZE; i++) {
        region.set(i, (byte) rand.nextInt(256));
      }
      for (int i = 0; i <= SIZE - Long.BYTES; i++) {
        long at = region.offset + i;
        String what = region + " index " + i;
        assertEquals(region.get(i), ByteAccess.getByte(region.base, at), what);
        assertEquals((short) littleEndian(region, i, 2), ByteAccess.getShort(region.base, at),
          what);
        assertEquals((int) littleEndian(region, i, 4), ByteAccess.getInt(region.base, at), what);
        assertEquals(littleEndian(region, i, 8), ByteAccess.getLong(region.base, at), what);
      }
    }
  }

  @Test
  public void testWritesAreLittleEndian() {
    for (Region region : regions()) {
      long at = region.offset;
      ByteAccess.putLong(region.base, at, 0x0102030405060708L);
      assertArrayEquals(new byte[] { 8, 7, 6, 5, 4, 3, 2, 1 }, bytes(region, 0, 8), region.name);
      ByteAccess.putInt(region.base, at + 8, 0x0A0B0C0D);
      assertArrayEquals(new byte[] { 0x0D, 0x0C, 0x0B, 0x0A }, bytes(region, 8, 4), region.name);
      ByteAccess.putShort(region.base, at + 12, (short) 0x1E1F);
      assertArrayEquals(new byte[] { 0x1F, 0x1E }, bytes(region, 12, 2), region.name);
      ByteAccess.putByte(region.base, at + 14, (byte) 0x99);
      assertEquals((byte) 0x99, region.get(14), region.name);
      // Unaligned
      ByteAccess.putLong(region.base, at + 17, -2L);
      assertEquals(-2L, ByteAccess.getLong(region.base, at + 17), region.name);
      assertEquals((byte) 0xFE, region.get(17), region.name);
      assertEquals((byte) 0xFF, region.get(24), region.name);
    }
  }

  private static byte[] bytes(Region region, int from, int length) {
    byte[] b = new byte[length];
    for (int i = 0; i < length; i++) {
      b[i] = region.get(from + i);
    }
    return b;
  }

  @Test
  public void testCopyBetweenAllKinds() {
    Random rand = new Random(2);
    for (Region src : regions()) {
      for (Region dst : regions()) {
        byte[] expected = new byte[SIZE];
        rand.nextBytes(expected);
        for (int i = 0; i < SIZE; i++) {
          src.set(i, expected[i]);
          dst.set(i, (byte) 0);
        }
        ByteAccess.copyMemory(src.base, src.offset + 5, dst.base, dst.offset + 9, 40);
        for (int i = 0; i < SIZE; i++) {
          byte want = i >= 9 && i < 49 ? expected[i - 4] : 0;
          assertEquals(want, dst.get(i), src + " to " + dst + " index " + i);
        }
      }
    }
  }

  @Test
  public void testOverlappingCopy() {
    for (Region region : regions()) {
      for (int shift : new int[] { -7, -1, 1, 3, 8 }) {
        byte[] expected = new byte[SIZE];
        for (int i = 0; i < SIZE; i++) {
          region.set(i, (byte) i);
          expected[i] = (byte) i;
        }
        System.arraycopy(expected.clone(), 20, expected, 20 + shift, 30);
        ByteAccess.copyMemory(region.base, region.offset + 20, region.base,
          region.offset + 20 + shift, 30);
        assertArrayEquals(expected, bytes(region, 0, SIZE), region + " shift " + shift);
      }
    }
  }

  @Test
  public void testBaseOfBuffers() {
    byte[] array = new byte[16];
    ByteBuffer wrapped = ByteBuffer.wrap(array, 4, 8);
    assertSame(array, ByteAccess.base(wrapped));
    assertEquals(0, ByteAccess.baseOffset(wrapped));
    ByteBuffer slice = wrapped.slice();
    assertSame(array, ByteAccess.base(slice));
    assertEquals(4, ByteAccess.baseOffset(slice));

    // A read-only heap buffer has no accessible array; it is read through the buffer
    ByteBuffer readOnly =
      ByteBuffer.wrap(new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9 }).asReadOnlyBuffer();
    readOnly.position(1);
    Object base = ByteAccess.base(readOnly);
    long offset = ByteAccess.baseOffset(readOnly) + readOnly.position();
    assertEquals(0x0908070605040302L, ByteAccess.getLong(base, offset));
    assertThrows(ReadOnlyBufferException.class, () -> ByteAccess.putByte(base, offset, (byte) 0));
    // Its position and limit are unchanged
    assertEquals(1, readOnly.position());
    assertEquals(9, readOnly.limit());
  }

  @Test
  public void testAccessOutsideMemoryFails() {
    for (Region region : regions()) {
      Object base = region.base;
      long end = region.array != null
        ? region.array.length
        : ByteAccess.baseOffset(region.backing) + region.backing.capacity();
      assertThrows(IndexOutOfBoundsException.class, () -> ByteAccess.getByte(base, end),
        region.name);
      assertThrows(IndexOutOfBoundsException.class, () -> ByteAccess.getLong(base, end - 7),
        region.name);
      assertThrows(IndexOutOfBoundsException.class, () -> ByteAccess.putInt(base, end - 3, 0),
        region.name);
      assertThrows(IndexOutOfBoundsException.class, () -> ByteAccess.getShort(base, -1),
        region.name);
      assertThrows(IndexOutOfBoundsException.class,
        () -> ByteAccess.copyMemory(base, end - 4, base, 0, 5), region.name);
      assertThrows(IndexOutOfBoundsException.class,
        () -> ByteAccess.copyMemory(base, 0, base, end - 4, 5), region.name);
      // The last valid positions work
      ByteAccess.putLong(base, end - 8, 1L);
      assertEquals(1L, ByteAccess.getLong(base, end - 8), region.name);
    }
  }
}
