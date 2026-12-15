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
package org.apache.hadoop.hbase.io.compress.benchmark;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.yetus.audience.InterfaceAudience;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Raw kernel throughput: one input buffer compressed, or one compressed buffer decompressed, per
 * operation, calling each implementation directly.
 * <p>
 * Decompression always reads the output of the algorithm's reference implementation (see
 * {@link Algo#getReferenceImpl()}), so all decoders of an algorithm do the same work. Setup checks
 * that each implementation reproduces the input from that data, and that the reference
 * implementation reproduces the input from this implementation's compressed output.
 * <p>
 * {@link Impl#JAVA_DIRECT} is measured on direct buffers holding the same bytes. For
 * {@link Impl#JAVA_MIXED}, setup first runs the Java code alternately through its byte array API
 * and through its ByteBuffer API with direct buffers, so that the code measured afterwards on byte
 * arrays has been compiled for both kinds of memory.
 * <p>
 * With {@link #variants} above one, an operation compresses, or decompresses, each of that many
 * distinct inputs of the class in turn (see {@link Inputs#variants}), so that the branch predictor
 * cannot learn one input; throughput is then computed from their total size. With one, the default,
 * an operation handles the one input, as before the parameter existed.
 */
@InterfaceAudience.Private
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@SuppressWarnings("checkstyle:VisibilityModifier")
public class KernelBenchmark {

  @Param({ "SNAPPY" })
  public String algorithm;

  @Param({ "JAVA" })
  public String impl;

  @Param({ "BLOCK_KV" })
  public String input;

  /** The tier of the Java codecs, or {@link Tiers#DEFAULT}. */
  @Param({ Tiers.DEFAULT })
  public String tier;

  /**
   * How many distinct inputs of the class an operation goes through, see {@link Inputs#variants}.
   */
  @Param({ "1" })
  public int variants;

  private KernelCodec codec;
  private byte[] data;
  private byte[] compressBuffer;
  private byte[] referenceCompressed;
  private byte[] decompressBuffer;

  // Variants 1 and up, when there is more than one; variant 0 is in the fields above
  private byte[][] variantData;
  private byte[][] variantReferenceCompressed;
  private ByteBuffer[] variantDirectData;
  private ByteBuffer[] variantDirectReferenceCompressed;

  private KernelCodec.DirectJavaKernel direct;
  private ByteBuffer directData;
  private ByteBuffer directCompressBuffer;
  private ByteBuffer directReferenceCompressed;
  private ByteBuffer directDecompressBuffer;

  /**
   * System property: the number of background threads that allocate garbage while the benchmark
   * runs, for measuring how an implementation behaves under collector pressure (default 0). Each
   * keeps a ring of recent allocations live, so that some survive young collections. The rate they
   * achieve is printed when the trial ends.
   */
  public static final String ALLOC_THREADS_PROPERTY = "hbase.compress.benchmark.allocThreads";

  private Thread[] allocators = new Thread[0];
  private volatile boolean stopAllocators;
  private final AtomicLong allocatedBytes = new AtomicLong();
  private long allocatorStart;

  /** How long JAVA_MIXED setup runs both APIs before measuring. */
  private static final long MIXED_SETUP_NANOS = TimeUnit.SECONDS.toNanos(3);

  @Setup(Level.Trial)
  public void setup() throws Exception {
    Tiers.force(tier);
    Algo algo = Algo.valueOf(algorithm);
    Impl theImpl = Impl.valueOf(impl);
    codec = KernelCodec.create(algo, theImpl);
    List<Inputs.Input> inputs = Inputs.variants(InputClass.valueOf(input), variants);
    data = inputs.get(0).getData();
    referenceCompressed = referenceCompress(algo, data);
    variantData = new byte[variants][];
    variantReferenceCompressed = new byte[variants][];
    int maxLength = 0;
    for (int v = 0; v < variants; v++) {
      variantData[v] = v == 0 ? data : inputs.get(v).getData();
      variantReferenceCompressed[v] =
        v == 0 ? referenceCompressed : referenceCompress(algo, variantData[v]);
      maxLength = Math.max(maxLength, variantData[v].length);
    }
    decompressBuffer = new byte[maxLength];
    for (int v = 0; v < variants; v++) {
      byte[] d = variantData[v];
      byte[] rc = variantReferenceCompressed[v];
      int n = codec.decompress(rc, rc.length, decompressBuffer, d.length);
      check(n == d.length && Arrays.equals(d, 0, d.length, decompressBuffer, 0, n),
        "decompression of the reference output of variant " + v);
    }
    if (codec.canCompress()) {
      compressBuffer = new byte[codec.maxCompressedLength(maxLength)];
      KernelCodec reference = KernelCodec.create(algo, algo.getReferenceImpl());
      for (int v = 0; v < variants; v++) {
        byte[] d = variantData[v];
        int c = codec.compress(d, d.length, compressBuffer);
        byte[] check = new byte[d.length];
        int m = reference.decompress(compressBuffer, c, check, check.length);
        check(m == d.length && Arrays.equals(d, check),
          "reference decompression of this output of variant " + v);
      }
    }
    if (theImpl.isDirectKernel()) {
      direct = (KernelCodec.DirectJavaKernel) codec;
      setupDirect(direct);
    } else if (theImpl == Impl.JAVA_MIXED) {
      KernelCodec.DirectJavaKernel other =
        (KernelCodec.DirectJavaKernel) KernelCodec.create(algo, Impl.JAVA_DIRECT);
      setupDirect(other);
      long end = System.nanoTime() + MIXED_SETUP_NANOS;
      while (System.nanoTime() < end) {
        if (compressBuffer != null) {
          other.compress(directData, directCompressBuffer);
          compress();
        }
        other.decompress(directReferenceCompressed, directDecompressBuffer);
        decompress();
      }
    }
  }

  /** Starts the background allocators, after setup, so that they load only the measurement. */
  @Setup(Level.Trial)
  public void startAllocators() {
    int n = Integer.getInteger(ALLOC_THREADS_PROPERTY, 0);
    allocators = new Thread[n];
    stopAllocators = false;
    allocatorStart = System.nanoTime();
    for (int i = 0; i < n; i++) {
      final long seed = i;
      allocators[i] = new Thread(() -> allocate(seed), "allocator-" + i);
      allocators[i].setDaemon(true);
      allocators[i].start();
    }
  }

  private void allocate(long seed) {
    // About 64 MB live per thread: 2048 slots of 1 to 64 KiB
    Object[] ring = new Object[2048];
    SplittableRandom rnd = new SplittableRandom(seed);
    long local = 0;
    while (!stopAllocators) {
      int size = 1024 + rnd.nextInt(63 * 1024);
      byte[] b = new byte[size];
      b[size - 1] = 1;
      ring[rnd.nextInt(ring.length)] = b;
      local += size;
      if (local > (1 << 24)) {
        allocatedBytes.addAndGet(local);
        local = 0;
      }
    }
    allocatedBytes.addAndGet(local);
  }

  @TearDown(Level.Trial)
  public void stopAllocators() throws InterruptedException {
    if (allocators.length == 0) {
      return;
    }
    stopAllocators = true;
    for (Thread t : allocators) {
      t.join();
    }
    double secs = (System.nanoTime() - allocatorStart) / 1e9;
    System.out.printf(Locale.ROOT, "%n### background allocation: %d threads, %.1f MB/s%n",
      allocators.length, allocatedBytes.get() / 1e6 / secs);
  }

  /** Direct buffers with the same contents as the arrays, checked through the kernel. */
  private void setupDirect(KernelCodec.DirectJavaKernel kernel) throws IOException {
    variantDirectData = new ByteBuffer[variants];
    variantDirectReferenceCompressed = new ByteBuffer[variants];
    directDecompressBuffer = ByteBuffer.allocateDirect(decompressBuffer.length);
    if (compressBuffer != null) {
      directCompressBuffer = ByteBuffer.allocateDirect(compressBuffer.length);
    }
    for (int v = 0; v < variants; v++) {
      byte[] d = variantData[v];
      byte[] rc = variantReferenceCompressed[v];
      variantDirectData[v] = KernelCodec.DirectJavaKernel.direct(d, d.length);
      variantDirectReferenceCompressed[v] = KernelCodec.DirectJavaKernel.direct(rc, rc.length);
      int n = kernel.decompress(variantDirectReferenceCompressed[v], directDecompressBuffer);
      byte[] out = new byte[n];
      directDecompressBuffer.flip();
      directDecompressBuffer.get(out);
      check(Arrays.equals(d, out),
        "direct buffer decompression of the reference output of variant " + v);
      if (compressBuffer != null) {
        int c = kernel.compress(variantDirectData[v], directCompressBuffer);
        byte[] compressed = new byte[c];
        directCompressBuffer.flip();
        directCompressBuffer.get(compressed);
        byte[] arrayCompressed =
          Arrays.copyOf(compressBuffer, codec.compress(d, d.length, compressBuffer));
        check(Arrays.equals(arrayCompressed, compressed),
          "direct buffer compression matches byte array compression for variant " + v);
      }
    }
    directData = variantDirectData[0];
    directReferenceCompressed = variantDirectReferenceCompressed[0];
  }

  /**
   * Compresses an input with the algorithm's reference implementation, or the writer named by
   * {@link Algo#WRITER_PROPERTY}.
   */
  static byte[] referenceCompress(Algo algo, byte[] data) throws Exception {
    KernelCodec reference = KernelCodec.create(algo, algo.getWriterImpl());
    byte[] buf = new byte[reference.maxCompressedLength(data.length)];
    int c = reference.compress(data, data.length, buf);
    return Arrays.copyOf(buf, c);
  }

  private void check(boolean ok, String what) {
    if (!ok) {
      throw new IllegalStateException(
        "Check failed for " + algorithm + " " + impl + " " + input + ": " + what);
    }
  }

  @Benchmark
  public int compress() throws IOException {
    if (compressBuffer == null) {
      throw new UnsupportedOperationException(codec.describe());
    }
    if (variants > 1) {
      return compressVariants();
    }
    if (direct != null) {
      return direct.compress(directData, directCompressBuffer);
    }
    return codec.compress(data, data.length, compressBuffer);
  }

  private int compressVariants() throws IOException {
    int total = 0;
    for (int v = 0; v < variants; v++) {
      if (direct != null) {
        total += direct.compress(variantDirectData[v], directCompressBuffer);
      } else {
        byte[] d = variantData[v];
        total += codec.compress(d, d.length, compressBuffer);
      }
    }
    return total;
  }

  @Benchmark
  public int decompress() throws IOException {
    if (variants > 1) {
      return decompressVariants();
    }
    if (direct != null) {
      return direct.decompress(directReferenceCompressed, directDecompressBuffer);
    }
    return codec.decompress(referenceCompressed, referenceCompressed.length, decompressBuffer,
      decompressBuffer.length);
  }

  private int decompressVariants() throws IOException {
    int total = 0;
    for (int v = 0; v < variants; v++) {
      if (direct != null) {
        total += direct.decompress(variantDirectReferenceCompressed[v], directDecompressBuffer);
      } else {
        byte[] rc = variantReferenceCompressed[v];
        total += codec.decompress(rc, rc.length, decompressBuffer, variantData[v].length);
      }
    }
    return total;
  }
}
