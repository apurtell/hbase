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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.apache.hadoop.hbase.io.compress.natives.lib.BlockKernel;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionException;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeTestSupport;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel.ArrayAccess;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests of the direct scratch buffers of {@link ArrayAccess#DIRECT_COPY}: what a thread keeps never
 * exceeds {@link DirectScratch#RETAINED_CAPACITY}, larger calls leave it unchanged, the kernels
 * share one pair of buffers, and results on both sides of the cap are those of
 * {@link ArrayAccess#CRITICAL}.
 */
@Tag(SmallTests.TAG)
public class TestDirectScratch {

  private static final int CAP = DirectScratch.RETAINED_CAPACITY;

  /** Half random bytes and half text, so large inputs also compress to more than the cap. */
  private static byte[] data(int n, long seed) {
    byte[] b = new byte[n];
    Random r = new Random(seed);
    String words = "row-key family:qualifier timestamp value hbase region ";
    for (int i = 0; i < n; i++) {
      b[i] = (i / 512) % 2 == 0 ? (byte) r.nextInt() : (byte) words.charAt(i % words.length());
    }
    return b;
  }

  /**
   * Compresses and decompresses in through the direct-copy kernel, checking the compressed bytes
   * against the critical-access kernel and the round trip against the input. Returns the compressed
   * bytes.
   */
  private static byte[] roundTrip(BlockKernel direct, BlockKernel reference, byte[] in) {
    int bound = direct.maxCompressedLength(in.length);
    byte[] c = new byte[bound + 3];
    int n = direct.compress(in, 0, in.length, c, 3, bound);
    byte[] ref = new byte[bound];
    int m = reference.compress(in, 0, in.length, ref, 0, bound);
    byte[] compressed = Arrays.copyOfRange(c, 3, 3 + n);
    assertArrayEquals(Arrays.copyOf(ref, m), compressed, direct + ": " + in.length + " bytes");
    byte[] out = new byte[in.length + 5];
    assertEquals(in.length, direct.decompress(compressed, 0, n, out, 5, in.length),
      direct + ": " + in.length + " bytes");
    assertArrayEquals(in, Arrays.copyOfRange(out, 5, out.length),
      direct + ": " + in.length + " bytes");
    return compressed;
  }

  private static void assertKept(int in, int out, String what) {
    assertEquals(in, DirectScratch.keptInputCapacity(), what + ": kept input");
    assertEquals(out, DirectScratch.keptOutputCapacity(), what + ": kept output");
  }

  private static void onNewThread(Runnable r) throws Throwable {
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try {
      ex.submit(r).get();
    } catch (ExecutionException e) {
      throw e.getCause();
    } finally {
      ex.shutdownNow();
    }
  }

  @Test
  public void testRetainedSizeIsCapped() throws Throwable {
    NativeTestSupport.assumeNativeAvailable();
    BlockKernel[][] pairs = {
      { Lz4JniKernel.fast(ArrayAccess.DIRECT_COPY), Lz4JniKernel.fast(ArrayAccess.CRITICAL) },
      { Lz4JniKernel.hc(9, ArrayAccess.DIRECT_COPY), Lz4JniKernel.hc(9, ArrayAccess.CRITICAL) },
      { ZstdJniKernel.of(3, false, ArrayAccess.DIRECT_COPY),
        ZstdJniKernel.of(3, false, ArrayAccess.CRITICAL) },
      { SnappyJniKernel.get(ArrayAccess.DIRECT_COPY), SnappyJniKernel.get(ArrayAccess.CRITICAL) } };
    // A new thread starts with nothing kept, whatever earlier tests did on the test thread.
    onNewThread(() -> {
      assertKept(0, 0, "new thread");
      for (int k = 0; k < pairs.length; k++) {
        BlockKernel direct = pairs[k][0];
        String name = direct.toString();
        if (k > 0) {
          // One pair for all kernel classes: what the previous kernel grew is already there.
          assertKept(CAP, CAP, name + " before its first call");
        }
        // Below the cap: the kept buffers grow to what the calls need.
        roundTrip(direct, pairs[k][1], data(64 * 1024, k));
        int keptIn = DirectScratch.keptInputCapacity();
        int keptOut = DirectScratch.keptOutputCapacity();
        assertTrue(keptIn >= 64 * 1024 && keptIn <= CAP, name + ": kept input " + keptIn);
        assertTrue(keptOut >= 64 * 1024 && keptOut <= CAP, name + ": kept output " + keptOut);

        // Above the cap, input, output and compressed lengths: buffers for the call only.
        byte[] large = data(3 * CAP, 10 + k);
        byte[] c = roundTrip(direct, pairs[k][1], large);
        assertTrue(c.length > CAP, name + ": compressed length " + c.length);
        assertKept(keptIn, keptOut, name + " after a large call");
        // A failing large call (the output is one byte short) frees its buffers too.
        assertThrows(NativeCompressionException.class,
          () -> direct.decompress(c, 0, c.length, new byte[large.length], 0, large.length - 1));
        assertKept(keptIn, keptOut, name + " after a failing large call");

        // At the cap the kept buffers reach it; one byte more is a call-only buffer again.
        roundTrip(direct, pairs[k][1], data(CAP, 20 + k));
        assertKept(CAP, CAP, name + " after a call at the cap");
        roundTrip(direct, pairs[k][1], data(CAP + 1, 30 + k));
        assertKept(CAP, CAP, name + " after a call one byte above the cap");
      }
    });
  }
}
