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
import java.util.Locale;
import java.util.Objects;
import org.apache.hadoop.hbase.io.compress.natives.lib.BlockKernel;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionException;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * LZ4 block kernel over JNI: the raw LZ4 block format, compressed with the fast compressor or with
 * LZ4 HC at a fixed level, and decompressed with the bounded decoder.
 * <p>
 * Internal: obtain instances from
 * {@link org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary}, which loads the
 * library first. The validation, error and concurrency contract is that of {@link BlockKernel}:
 * instances are immutable and safe for concurrent use. The fast compressor keeps about 16 KiB of
 * state per thread, in native thread-local storage; the HC compressor allocates its state for each
 * call.
 * <p>
 * <b>Byte array access.</b> How the array overloads reach the arrays is chosen per kernel, see
 * {@link ArrayAccess}. The default is {@link ArrayAccess#CRITICAL}, or the value of the system
 * property {@value #ARRAY_ACCESS_PROPERTY} read when a kernel is obtained. The variants exist so
 * they can be measured; they produce identical results and differ only in cost and in how they
 * interact with the garbage collector. The direct buffer overloads always use the buffers' memory.
 */
@InterfaceAudience.Private
public final class Lz4JniKernel implements BlockKernel {

  /** Smallest accepted LZ4 HC level. */
  public static final int HC_LEVEL_MIN = 1;
  /** Largest accepted LZ4 HC level. */
  public static final int HC_LEVEL_MAX = 12;
  /** LZ4's largest accepted input, LZ4_MAX_INPUT_SIZE. */
  public static final int MAX_INPUT_SIZE = 0x7E000000;
  /**
   * System property selecting the default {@link ArrayAccess}: {@code critical},
   * {@code region_copy} or {@code direct_copy}, case insensitive.
   */
  public static final String ARRAY_ACCESS_PROPERTY =
    "org.apache.hadoop.hbase.io.compress.natives.jni.arrayAccess";

  /** How the byte array overloads give the native code access to the arrays. */
  public enum ArrayAccess {
    /**
     * JNI critical array access: the native code works on the arrays in place (or on a copy, if the
     * VM chooses). On collectors that implement critical regions with a GC locker, a collection can
     * be delayed for the duration of one call.
     */
    CRITICAL,
    /**
     * JNI region copies: the native side copies the source range into memory it allocates for the
     * call, works there, and copies the output back. Never holds a critical region.
     */
    REGION_COPY,
    /**
     * Direct buffers only: the Java side copies the source range into a direct scratch buffer held
     * per thread, calls the direct buffer entry point, and copies the output back. The scratch
     * buffers grow to the largest source and destination seen on the thread and are kept for the
     * life of the thread.
     */
    DIRECT_COPY
  }

  private static final Lz4JniKernel[] FAST = { new Lz4JniKernel(0, ArrayAccess.CRITICAL),
    new Lz4JniKernel(0, ArrayAccess.REGION_COPY), new Lz4JniKernel(0, ArrayAccess.DIRECT_COPY) };

  /** 0 selects the fast compressor; otherwise the LZ4 HC level. */
  private final int level;
  private final ArrayAccess access;

  private Lz4JniKernel(int level, ArrayAccess access) {
    this.level = level;
    this.access = access;
  }

  /**
   * Returns the kernel using the LZ4 fast compressor, with the default array access. The library
   * must already be loaded.
   * @throws IllegalArgumentException if {@value #ARRAY_ACCESS_PROPERTY} has an unknown value
   */
  public static Lz4JniKernel fast() {
    return fast(defaultArrayAccess());
  }

  /** Returns the kernel using the LZ4 fast compressor with the given array access. */
  public static Lz4JniKernel fast(ArrayAccess access) {
    return FAST[Objects.requireNonNull(access, "access").ordinal()];
  }

  /**
   * Returns a kernel using LZ4 HC at {@code level}, within [{@link #HC_LEVEL_MIN},
   * {@link #HC_LEVEL_MAX}], with the default array access. The library must already be loaded.
   * @throws IllegalArgumentException if the level is out of range, or
   *                                  {@value #ARRAY_ACCESS_PROPERTY} has an unknown value
   */
  public static Lz4JniKernel hc(int level) {
    return hc(level, defaultArrayAccess());
  }

  /** As {@link #hc(int)}, with the given array access. */
  public static Lz4JniKernel hc(int level, ArrayAccess access) {
    if (level < HC_LEVEL_MIN || level > HC_LEVEL_MAX) {
      throw new IllegalArgumentException(
        "LZ4 HC level " + level + " is outside [" + HC_LEVEL_MIN + ", " + HC_LEVEL_MAX + "]");
    }
    return new Lz4JniKernel(level, Objects.requireNonNull(access, "access"));
  }

  /** Returns the array access named by {@value #ARRAY_ACCESS_PROPERTY}, or CRITICAL if unset. */
  public static ArrayAccess defaultArrayAccess() {
    String v = System.getProperty(ARRAY_ACCESS_PROPERTY);
    if (v == null || v.isEmpty()) {
      return ArrayAccess.CRITICAL;
    }
    try {
      return ArrayAccess.valueOf(v.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
        ARRAY_ACCESS_PROPERTY + "=" + v + " is not one of critical, region_copy, direct_copy", e);
    }
  }

  /** Returns the HC level, or 0 for the fast compressor. */
  public int getLevel() {
    return level;
  }

  /** Returns how the array overloads reach the arrays. */
  public ArrayAccess getArrayAccess() {
    return access;
  }

  @Override
  public int maxCompressedLength(int srcLen) {
    checkInputLength(srcLen);
    return check(Lz4Jni.maxCompressedLength(srcLen), "LZ4 maxCompressedLength");
  }

  @Override
  public int compress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap) {
    Ranges.checkArrays(src, srcOff, srcLen, dst, dstOff, dstCap);
    checkInputLength(srcLen);
    int n;
    switch (access) {
      case REGION_COPY:
        n = Lz4Jni.compressBytesCopy(src, src.length, srcOff, srcLen, dst, dst.length, dstOff,
          dstCap, level);
        break;
      case DIRECT_COPY:
        n = DirectScratch.compress(src, srcOff, srcLen, dst, dstOff, dstCap, level);
        break;
      default:
        n = Lz4Jni.compressBytes(src, src.length, srcOff, srcLen, dst, dst.length, dstOff, dstCap,
          level);
        break;
    }
    return check(n, "LZ4 compress");
  }

  @Override
  public int compress(ByteBuffer src, int srcPos, int srcLen, ByteBuffer dst, int dstPos,
    int dstCap) {
    Ranges.checkDirectBuffers(src, srcPos, srcLen, dst, dstPos, dstCap);
    checkInputLength(srcLen);
    return check(Lz4Jni.compressDirect(src, src.capacity(), srcPos, srcLen, dst, dst.capacity(),
      dstPos, dstCap, level), "LZ4 compress");
  }

  @Override
  public int decompress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap) {
    Ranges.checkArrays(src, srcOff, srcLen, dst, dstOff, dstCap);
    int n;
    switch (access) {
      case REGION_COPY:
        n = Lz4Jni.decompressBytesCopy(src, src.length, srcOff, srcLen, dst, dst.length, dstOff,
          dstCap);
        break;
      case DIRECT_COPY:
        n = DirectScratch.decompress(src, srcOff, srcLen, dst, dstOff, dstCap);
        break;
      default:
        n =
          Lz4Jni.decompressBytes(src, src.length, srcOff, srcLen, dst, dst.length, dstOff, dstCap);
        break;
    }
    return check(n, "LZ4 decompress");
  }

  @Override
  public int decompress(ByteBuffer src, int srcPos, int srcLen, ByteBuffer dst, int dstPos,
    int dstCap) {
    Ranges.checkDirectBuffers(src, srcPos, srcLen, dst, dstPos, dstCap);
    return check(Lz4Jni.decompressDirect(src, src.capacity(), srcPos, srcLen, dst, dst.capacity(),
      dstPos, dstCap), "LZ4 decompress");
  }

  @Override
  public String toString() {
    return (level == 0 ? "Lz4JniKernel[fast, " : "Lz4JniKernel[hc level " + level + ", ")
      + access.name().toLowerCase(Locale.ROOT) + "]";
  }

  private static void checkInputLength(int srcLen) {
    if (srcLen < 0 || srcLen > MAX_INPUT_SIZE) {
      throw new IllegalArgumentException(
        "LZ4 input length " + srcLen + " is outside [0, " + MAX_INPUT_SIZE + "]");
    }
  }

  private static int check(int result, String op) {
    if (result < 0) {
      throw new NativeCompressionException(result, op);
    }
    return result;
  }

  /**
   * Per-thread direct scratch buffers for {@link ArrayAccess#DIRECT_COPY}. Each thread has its own
   * pair, so calls on different threads never share memory, and a thread uses its pair for one call
   * at a time.
   */
  static final class DirectScratch {

    private static final ThreadLocal<DirectScratch> SCRATCH =
      ThreadLocal.withInitial(DirectScratch::new);

    private ByteBuffer in = ByteBuffer.allocateDirect(0);
    private ByteBuffer out = ByteBuffer.allocateDirect(0);

    private DirectScratch() {
    }

    /** Returns the scratch of this thread, with room for srcLen input and dstLen output bytes. */
    private static DirectScratch get(int srcLen, int dstLen) {
      DirectScratch s = SCRATCH.get();
      if (s.in.capacity() < srcLen) {
        s.in = ByteBuffer.allocateDirect(srcLen);
      }
      if (s.out.capacity() < dstLen) {
        s.out = ByteBuffer.allocateDirect(dstLen);
      }
      return s;
    }

    private void load(byte[] src, int srcOff, int srcLen) {
      ByteBuffer b = in.duplicate();
      b.clear();
      b.put(src, srcOff, srcLen);
    }

    private void store(int n, byte[] dst, int dstOff) {
      ByteBuffer b = out.duplicate();
      b.clear();
      b.get(dst, dstOff, n);
    }

    static int compress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap,
      int level) {
      DirectScratch s = get(srcLen, dstCap);
      s.load(src, srcOff, srcLen);
      int n = Lz4Jni.compressDirect(s.in, s.in.capacity(), 0, srcLen, s.out, s.out.capacity(), 0,
        dstCap, level);
      if (n > 0) {
        s.store(n, dst, dstOff);
      }
      return n;
    }

    static int decompress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap) {
      DirectScratch s = get(srcLen, dstCap);
      s.load(src, srcOff, srcLen);
      int n = Lz4Jni.decompressDirect(s.in, s.in.capacity(), 0, srcLen, s.out, s.out.capacity(), 0,
        dstCap);
      if (n > 0) {
        s.store(n, dst, dstOff);
      }
      return n;
    }
  }

  /** Argument validation shared by the JNI kernels. Package-private. */
  static final class Ranges {

    private Ranges() {
    }

    static void checkArrays(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff,
      int dstLen) {
      Objects.requireNonNull(src, "src");
      Objects.requireNonNull(dst, "dst");
      checkRange("src", src.length, srcOff, srcLen);
      checkRange("dst", dst.length, dstOff, dstLen);
      if (src == dst && overlap(srcOff, srcLen, dstOff, dstLen)) {
        throw new IllegalArgumentException("src and dst ranges overlap");
      }
    }

    static void checkDirectBuffers(ByteBuffer src, int srcPos, int srcLen, ByteBuffer dst,
      int dstPos, int dstLen) {
      Objects.requireNonNull(src, "src");
      Objects.requireNonNull(dst, "dst");
      if (!src.isDirect() || !dst.isDirect()) {
        throw new IllegalArgumentException(
          "buffer overloads take direct buffers; pass heap buffers through the array overloads");
      }
      if (dst.isReadOnly()) {
        throw new IllegalArgumentException("dst is read-only");
      }
      checkRange("src", src.limit(), srcPos, srcLen);
      checkRange("dst", dst.limit(), dstPos, dstLen);
      // Distinct buffer objects can share memory (duplicates, slices). The native side compares
      // addresses and rejects overlap; here only the same object is checked.
      if (src == dst && overlap(srcPos, srcLen, dstPos, dstLen)) {
        throw new IllegalArgumentException("src and dst ranges overlap");
      }
    }

    static void checkRange(String name, int size, int off, int len) {
      if (off < 0 || len < 0 || off > size - len) {
        throw new IndexOutOfBoundsException(
          name + " range [" + off + ", " + off + " + " + len + ") is outside [0, " + size + ")");
      }
    }

    private static boolean overlap(int aOff, int aLen, int bOff, int bLen) {
      return aLen > 0 && bLen > 0 && aOff < bOff + bLen && bOff < aOff + aLen;
    }
  }
}
