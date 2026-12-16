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
 * Zstandard kernel over JNI. Compression writes one Zstandard frame per call, at a fixed level,
 * recording its content size, with no dictionary id, and with a content checksum if the kernel was
 * created with one; the level's parameters are those of the reference implementation. Decompression
 * reads one or more whole frames, skipping skippable frames and verifying the checksums of frames
 * that have one, into at most the destination range: input that would decompress to more fails as
 * malformed, as do frames that need a dictionary.
 * <p>
 * Internal: obtain instances from
 * {@link org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary}, which loads the
 * library first. The validation, error and concurrency contract is that of {@link BlockKernel}:
 * instances are immutable and safe for concurrent use. The library keeps one compression and one
 * decompression context per thread, created on the thread's first call and freed when the thread
 * exits, and starts every frame from a reset context, so the output for an input never depends on
 * earlier calls. A compression context keeps the working memory of the largest level and input it
 * has compressed on its thread.
 * <p>
 * <b>Byte array access</b> is that of the LZ4 kernel, the same modes chosen by the same system
 * property, {@value Lz4JniKernel#ARRAY_ACCESS_PROPERTY}; see {@link ArrayAccess}. With
 * {@link ArrayAccess#CRITICAL}, the default, a call at a high level on a large input holds its
 * critical region for as long as it compresses. The direct buffer overloads always use the buffers'
 * memory.
 */
@InterfaceAudience.Private
public final class ZstdJniKernel implements BlockKernel {

  /** Smallest accepted level, the fastest of the negative levels. */
  public static final int LEVEL_MIN = ZstdJni.LEVEL_MIN;
  /** Largest accepted level. */
  public static final int LEVEL_MAX = ZstdJni.LEVEL_MAX;
  /** The default level, which level 0 selects. */
  public static final int LEVEL_DEFAULT = 3;
  /** The largest accepted compression input. */
  public static final int MAX_INPUT_SIZE = ZstdJni.MAX_INPUT_SIZE;

  private final int level;
  private final boolean checksum;
  private final ArrayAccess access;
  private final int flags;

  private ZstdJniKernel(int level, boolean checksum, ArrayAccess access) {
    this.level = level;
    this.checksum = checksum;
    this.access = access;
    this.flags = checksum ? ZstdJni.FLAG_CHECKSUM : 0;
  }

  /**
   * Returns a kernel compressing at the given level, with the default array access. Levels are
   * taken as the reference implementation takes them: 0 selects the default level, 3; levels above
   * {@link #LEVEL_MAX} compress as {@link #LEVEL_MAX}, and levels below {@link #LEVEL_MIN} as
   * {@link #LEVEL_MIN}. The library must already be loaded.
   * @param level    the compression level
   * @param checksum whether frames carry a content checksum
   * @throws IllegalArgumentException if {@value Lz4JniKernel#ARRAY_ACCESS_PROPERTY} has an unknown
   *                                  value
   */
  public static ZstdJniKernel of(int level, boolean checksum) {
    return of(level, checksum, Lz4JniKernel.defaultArrayAccess());
  }

  /** As {@link #of(int, boolean)}, with the given array access. */
  public static ZstdJniKernel of(int level, boolean checksum, ArrayAccess access) {
    return new ZstdJniKernel(effectiveLevel(level), checksum,
      Objects.requireNonNull(access, "access"));
  }

  /** The level a requested level compresses at, as {@link #of(int, boolean)} describes. */
  public static int effectiveLevel(int level) {
    return level == 0 ? LEVEL_DEFAULT : Math.max(LEVEL_MIN, Math.min(LEVEL_MAX, level));
  }

  /** Returns the level this kernel compresses at. */
  public int getLevel() {
    return level;
  }

  /** Returns whether the frames this kernel writes carry a content checksum. */
  public boolean isChecksum() {
    return checksum;
  }

  /** Returns how the array overloads reach the arrays. */
  public ArrayAccess getArrayAccess() {
    return access;
  }

  @Override
  public int maxCompressedLength(int srcLen) {
    checkInputLength(srcLen);
    return check(ZstdJni.maxCompressedLength(srcLen), "Zstandard maxCompressedLength");
  }

  @Override
  public int compress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap) {
    Ranges.checkArrays(src, srcOff, srcLen, dst, dstOff, dstCap);
    checkInputLength(srcLen);
    int n;
    switch (access) {
      case REGION_COPY:
        n = ZstdJni.compressBytesCopy(src, src.length, srcOff, srcLen, dst, dst.length, dstOff,
          dstCap, level, flags);
        break;
      case DIRECT_COPY:
        n = DirectScratch.compress(src, srcOff, srcLen, dst, dstOff, dstCap, level, flags);
        break;
      default:
        n = ZstdJni.compressBytes(src, src.length, srcOff, srcLen, dst, dst.length, dstOff, dstCap,
          level, flags);
        break;
    }
    return check(n, "Zstandard compress");
  }

  @Override
  public int compress(ByteBuffer src, int srcPos, int srcLen, ByteBuffer dst, int dstPos,
    int dstCap) {
    Ranges.checkDirectBuffers(src, srcPos, srcLen, dst, dstPos, dstCap);
    checkInputLength(srcLen);
    return check(ZstdJni.compressDirect(src, src.capacity(), srcPos, srcLen, dst, dst.capacity(),
      dstPos, dstCap, level, flags), "Zstandard compress");
  }

  @Override
  public int decompress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap) {
    Ranges.checkArrays(src, srcOff, srcLen, dst, dstOff, dstCap);
    int n;
    switch (access) {
      case REGION_COPY:
        n = ZstdJni.decompressBytesCopy(src, src.length, srcOff, srcLen, dst, dst.length, dstOff,
          dstCap);
        break;
      case DIRECT_COPY:
        n = DirectScratch.decompress(src, srcOff, srcLen, dst, dstOff, dstCap);
        break;
      default:
        n =
          ZstdJni.decompressBytes(src, src.length, srcOff, srcLen, dst, dst.length, dstOff, dstCap);
        break;
    }
    return check(n, "Zstandard decompress");
  }

  @Override
  public int decompress(ByteBuffer src, int srcPos, int srcLen, ByteBuffer dst, int dstPos,
    int dstCap) {
    Ranges.checkDirectBuffers(src, srcPos, srcLen, dst, dstPos, dstCap);
    return check(ZstdJni.decompressDirect(src, src.capacity(), srcPos, srcLen, dst, dst.capacity(),
      dstPos, dstCap), "Zstandard decompress");
  }

  @Override
  public String toString() {
    return "ZstdJniKernel[level " + level + (checksum ? ", checksum, " : ", ")
      + access.name().toLowerCase(Locale.ROOT) + "]";
  }

  private static void checkInputLength(int srcLen) {
    if (srcLen < 0 || srcLen > MAX_INPUT_SIZE) {
      throw new IllegalArgumentException(
        "Zstandard input length " + srcLen + " is outside [0, " + MAX_INPUT_SIZE + "]");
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

    static int compress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap,
      int level, int flags) {
      DirectScratch s = get(srcLen, dstCap);
      s.load(src, srcOff, srcLen);
      int n = ZstdJni.compressDirect(s.in, s.in.capacity(), 0, srcLen, s.out, s.out.capacity(), 0,
        dstCap, level, flags);
      if (n > 0) {
        s.store(n, dst, dstOff);
      }
      return n;
    }

    static int decompress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int dstCap) {
      DirectScratch s = get(srcLen, dstCap);
      s.load(src, srcOff, srcLen);
      int n = ZstdJni.decompressDirect(s.in, s.in.capacity(), 0, srcLen, s.out, s.out.capacity(), 0,
        dstCap);
      if (n > 0) {
        s.store(n, dst, dstOff);
      }
      return n;
    }
  }
}
