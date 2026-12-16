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
import org.apache.hadoop.hbase.util.UnsafeAccess;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Direct scratch buffers for {@link Lz4JniKernel.ArrayAccess#DIRECT_COPY}, shared by the JNI
 * kernels. Each thread has one input and one output buffer, which every kernel class uses for one
 * call at a time: a call copies the source range into the input buffer, runs a direct buffer entry
 * point, and copies the output back. A thread keeps each buffer for its next call while it is at
 * most {@link #RETAINED_CAPACITY} bytes; a call that needs a larger one allocates it for that call
 * only and frees it when the call ends.
 * <p>
 * Use: {@code s = begin(...)}, then the native call on {@link #in()} and {@link #out()}, then
 * {@link #store}, with {@link #end()} in a {@code finally} block.
 */
@InterfaceAudience.Private
final class DirectScratch {

  /**
   * The largest scratch buffer a thread keeps from one call to the next, 1 MiB: four times the
   * codecs' default buffer size of 256 KiB, so that calls with default settings reuse the kept
   * buffers, while a thread never keeps more than 2 MiB however large the chunks it has handled.
   */
  static final int RETAINED_CAPACITY = 1 << 20;

  private static final ByteBuffer EMPTY = ByteBuffer.allocateDirect(0);

  private static final ThreadLocal<DirectScratch> SCRATCH =
    ThreadLocal.withInitial(DirectScratch::new);

  /** The buffers kept for the thread's next call. */
  private ByteBuffer keptIn = EMPTY;
  private ByteBuffer keptOut = EMPTY;
  /** The buffers of the call in progress: the kept ones, or buffers allocated for the call. */
  private ByteBuffer in;
  private ByteBuffer out;

  private DirectScratch() {
  }

  /**
   * Starts a call on this thread's scratch: provides an input buffer of at least srcLen bytes,
   * holding the source range at position 0, and an output buffer of at least dstLen bytes.
   */
  static DirectScratch begin(byte[] src, int srcOff, int srcLen, int dstLen) {
    DirectScratch s = SCRATCH.get();
    try {
      s.in = s.input(srcLen);
      s.out = s.output(dstLen);
      ByteBuffer b = s.in.duplicate();
      b.clear();
      b.put(src, srcOff, srcLen);
    } catch (RuntimeException | Error e) {
      s.end();
      throw e;
    }
    return s;
  }

  /** The input buffer of the call in progress. */
  ByteBuffer in() {
    return in;
  }

  /** The output buffer of the call in progress. */
  ByteBuffer out() {
    return out;
  }

  /** Copies n output bytes into dst at dstOff when n is positive. Returns n. */
  int store(int n, byte[] dst, int dstOff) {
    if (n > 0) {
      ByteBuffer b = out.duplicate();
      b.clear();
      b.get(dst, dstOff, n);
    }
    return n;
  }

  /** Ends the call in progress, freeing any buffer allocated for it alone. */
  void end() {
    if (in != keptIn) {
      free(in);
    }
    if (out != keptOut) {
      free(out);
    }
    in = null;
    out = null;
  }

  private ByteBuffer input(int len) {
    if (len <= keptIn.capacity()) {
      return keptIn;
    }
    if (len > RETAINED_CAPACITY) {
      return ByteBuffer.allocateDirect(len);
    }
    free(keptIn);
    keptIn = EMPTY;
    keptIn = ByteBuffer.allocateDirect(len);
    return keptIn;
  }

  private ByteBuffer output(int len) {
    if (len <= keptOut.capacity()) {
      return keptOut;
    }
    if (len > RETAINED_CAPACITY) {
      return ByteBuffer.allocateDirect(len);
    }
    free(keptOut);
    keptOut = EMPTY;
    keptOut = ByteBuffer.allocateDirect(len);
    return keptOut;
  }

  private static void free(ByteBuffer b) {
    if (b != null && b != EMPTY) {
      UnsafeAccess.freeDirectBuffer(b);
    }
  }

  /** Capacity of the input buffer this thread keeps; for tests. */
  static int keptInputCapacity() {
    return SCRATCH.get().keptIn.capacity();
  }

  /** Capacity of the output buffer this thread keeps; for tests. */
  static int keptOutputCapacity() {
    return SCRATCH.get().keptOut.capacity();
  }
}
