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
import java.util.concurrent.TimeUnit;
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

  private KernelCodec codec;
  private byte[] data;
  private byte[] compressBuffer;
  private byte[] referenceCompressed;
  private byte[] decompressBuffer;

  private KernelCodec.DirectJavaKernel direct;
  private ByteBuffer directData;
  private ByteBuffer directCompressBuffer;
  private ByteBuffer directReferenceCompressed;
  private ByteBuffer directDecompressBuffer;

  /** How long JAVA_MIXED setup runs both APIs before measuring. */
  private static final long MIXED_SETUP_NANOS = TimeUnit.SECONDS.toNanos(3);

  @Setup(Level.Trial)
  public void setup() throws Exception {
    Tiers.force(tier);
    Algo algo = Algo.valueOf(algorithm);
    Impl theImpl = Impl.valueOf(impl);
    codec = KernelCodec.create(algo, theImpl);
    data = Inputs.get(InputClass.valueOf(input)).getData();
    referenceCompressed = referenceCompress(algo, data);
    decompressBuffer = new byte[data.length];
    int n = codec.decompress(referenceCompressed, referenceCompressed.length, decompressBuffer,
      decompressBuffer.length);
    check(n == data.length && Arrays.equals(data, decompressBuffer),
      "decompression of the reference output");
    if (codec.canCompress()) {
      compressBuffer = new byte[codec.maxCompressedLength(data.length)];
      int c = codec.compress(data, data.length, compressBuffer);
      KernelCodec reference = KernelCodec.create(algo, algo.getReferenceImpl());
      byte[] check = new byte[data.length];
      int m = reference.decompress(compressBuffer, c, check, check.length);
      check(m == data.length && Arrays.equals(data, check),
        "reference decompression of this output");
    }
    if (theImpl == Impl.JAVA_DIRECT) {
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

  /** Direct buffers with the same contents as the arrays, checked through the kernel. */
  private void setupDirect(KernelCodec.DirectJavaKernel kernel) throws IOException {
    directData = KernelCodec.DirectJavaKernel.direct(data, data.length);
    directReferenceCompressed =
      KernelCodec.DirectJavaKernel.direct(referenceCompressed, referenceCompressed.length);
    directDecompressBuffer = ByteBuffer.allocateDirect(data.length);
    int n = kernel.decompress(directReferenceCompressed, directDecompressBuffer);
    byte[] out = new byte[n];
    directDecompressBuffer.flip();
    directDecompressBuffer.get(out);
    check(Arrays.equals(data, out), "direct buffer decompression of the reference output");
    if (compressBuffer != null) {
      directCompressBuffer = ByteBuffer.allocateDirect(compressBuffer.length);
      int c = kernel.compress(directData, directCompressBuffer);
      byte[] compressed = new byte[c];
      directCompressBuffer.flip();
      directCompressBuffer.get(compressed);
      byte[] arrayCompressed =
        Arrays.copyOf(compressBuffer, codec.compress(data, data.length, compressBuffer));
      check(Arrays.equals(arrayCompressed, compressed),
        "direct buffer compression matches byte array compression");
    }
  }

  /** Compresses an input with the algorithm's reference implementation. */
  static byte[] referenceCompress(Algo algo, byte[] data) throws Exception {
    KernelCodec reference = KernelCodec.create(algo, algo.getReferenceImpl());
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
    if (direct != null) {
      return direct.compress(directData, directCompressBuffer);
    }
    return codec.compress(data, data.length, compressBuffer);
  }

  @Benchmark
  public int decompress() throws IOException {
    if (direct != null) {
      return direct.decompress(directReferenceCompressed, directDecompressBuffer);
    }
    return codec.decompress(referenceCompressed, referenceCompressed.length, decompressBuffer,
      decompressBuffer.length);
  }
}
