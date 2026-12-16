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
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel.ArrayAccess;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel.Ranges;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Snappy kernel over JNI, with the HBase-owned block encoder and decoder of the native library.
 * Compression writes one raw Snappy block per call, which every Snappy decoder reads, into a
 * destination range of at least {@link #maxCompressedLength(int)} bytes; a smaller range fails with
 * {@link NativeCompressionException#ERR_DST_TOO_SMALL} before anything is written. The output
 * depends only on the input. Decompression reads one block: a block declaring more bytes than the
 * destination range holds fails with {@link NativeCompressionException#ERR_DST_TOO_SMALL} before
 * anything is written, and corrupt or truncated input as malformed.
 * <p>
 * Internal: obtain instances from
 * {@link org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary}, which loads the
 * library first. The validation, error and concurrency contract is that of {@link BlockKernel}:
 * instances are immutable and safe for concurrent use. The library keeps the encoder's hash table
 * per thread.
 * <p>
 * <b>Byte array access</b> is that of the LZ4 kernel, the same modes chosen by the same system
 * property, {@value Lz4JniKernel#ARRAY_ACCESS_PROPERTY}; see {@link ArrayAccess}. The direct buffer
 * overloads always use the buffers' memory.
 */
@InterfaceAudience.Private
public final class SnappyJniKernel implements BlockKernel {

  /** The largest accepted compression input. */
  public static final int MAX_INPUT_SIZE = SnappyJni.MAX_INPUT_SIZE;

  private static final SnappyJniKernel[] KERNELS = { new SnappyJniKernel(ArrayAccess.CRITICAL),
    new SnappyJniKernel(ArrayAccess.REGION_COPY), new SnappyJniKernel(ArrayAccess.DIRECT_COPY) };

  private final ArrayAccess access;

  private SnappyJniKernel(ArrayAccess access) {
    this.access = access;
  }

  /**
   * Returns the kernel with the default array access. The library must already be loaded.
   * @throws IllegalArgumentException if {@value Lz4JniKernel#ARRAY_ACCESS_PROPERTY} has an unknown
   *                                  value
   */
  public static SnappyJniKernel get() {
    return get(Lz4JniKernel.defaultArrayAccess());
  }

  /** As {@link #get()}, with the given array access. */
  public static SnappyJniKernel get(ArrayAccess access) {
    return KERNELS[Objects.requireNonNull(access, "access").ordinal()];
  }

  /** Returns how the array overloads reach the arrays. */
  public ArrayAccess getArrayAccess() {
    return access;
  }

  @Override
  public int maxCompressedLength(int srcLen) {
    checkInputLength(srcLen);
    return check(SnappyJni.maxCompressedLength(srcLen), "Snappy maxCompressedLength");
  }

  @Override
  public int compress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap) {
    Ranges.checkArrays(src, srcOff, srcLen, dst, dstOff, dstCap);
    checkInputLength(srcLen);
    int n;
    switch (access) {
      case REGION_COPY:
        n = SnappyJni.compressBytesCopy(src, src.length, srcOff, srcLen, dst, dst.length, dstOff,
          dstCap);
        break;
      case DIRECT_COPY:
        n = DirectScratch.compress(src, srcOff, srcLen, dst, dstOff, dstCap);
        break;
      default:
        n =
          SnappyJni.compressBytes(src, src.length, srcOff, srcLen, dst, dst.length, dstOff, dstCap);
        break;
    }
    return check(n, "Snappy compress");
  }

  @Override
  public int compress(ByteBuffer src, int srcPos, int srcLen, ByteBuffer dst, int dstPos,
    int dstCap) {
    Ranges.checkDirectBuffers(src, srcPos, srcLen, dst, dstPos, dstCap);
    checkInputLength(srcLen);
    return check(SnappyJni.compressDirect(src, src.capacity(), srcPos, srcLen, dst, dst.capacity(),
      dstPos, dstCap), "Snappy compress");
  }

  @Override
  public int decompress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap) {
    Ranges.checkArrays(src, srcOff, srcLen, dst, dstOff, dstCap);
    int n;
    switch (access) {
      case REGION_COPY:
        n = SnappyJni.decompressBytesCopy(src, src.length, srcOff, srcLen, dst, dst.length, dstOff,
          dstCap);
        break;
      case DIRECT_COPY:
        n = DirectScratch.decompress(src, srcOff, srcLen, dst, dstOff, dstCap);
        break;
      default:
        n = SnappyJni.decompressBytes(src, src.length, srcOff, srcLen, dst, dst.length, dstOff,
          dstCap);
        break;
    }
    return check(n, "Snappy decompress");
  }

  @Override
  public int decompress(ByteBuffer src, int srcPos, int srcLen, ByteBuffer dst, int dstPos,
    int dstCap) {
    Ranges.checkDirectBuffers(src, srcPos, srcLen, dst, dstPos, dstCap);
    return check(SnappyJni.decompressDirect(src, src.capacity(), srcPos, srcLen, dst,
      dst.capacity(), dstPos, dstCap), "Snappy decompress");
  }

  @Override
  public String toString() {
    return "SnappyJniKernel[" + access.name().toLowerCase(Locale.ROOT) + "]";
  }

  private static void checkInputLength(int srcLen) {
    if (srcLen < 0 || srcLen > MAX_INPUT_SIZE) {
      throw new IllegalArgumentException(
        "Snappy input length " + srcLen + " is outside [0, " + MAX_INPUT_SIZE + "]");
    }
  }

  private static int check(int result, String op) {
    if (result < 0) {
      throw new NativeCompressionException(result, op);
    }
    return result;
  }

  /**
   * Per-thread direct scratch buffers for {@link ArrayAccess#DIRECT_COPY}, as the LZ4 kernel keeps
   * them, separately from it.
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

    static int compress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap) {
      DirectScratch s = get(srcLen, dstCap);
      s.load(src, srcOff, srcLen);
      int n = SnappyJni.compressDirect(s.in, s.in.capacity(), 0, srcLen, s.out, s.out.capacity(), 0,
        dstCap);
      if (n > 0) {
        s.store(n, dst, dstOff);
      }
      return n;
    }

    static int decompress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap) {
      DirectScratch s = get(srcLen, dstCap);
      s.load(src, srcOff, srcLen);
      int n = SnappyJni.decompressDirect(s.in, s.in.capacity(), 0, srcLen, s.out, s.out.capacity(),
        0, dstCap);
      if (n > 0) {
        s.store(n, dst, dstOff);
      }
      return n;
    }
  }
}
