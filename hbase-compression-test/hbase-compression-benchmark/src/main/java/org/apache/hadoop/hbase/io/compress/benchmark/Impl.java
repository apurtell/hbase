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

import org.apache.yetus.audience.InterfaceAudience;

/** The implementations compared for each algorithm. */
@InterfaceAudience.Private
public enum Impl {
  /** HBase's Java code, in hbase-compression-java. */
  JAVA,
  /** The library-backed codec: snappy-java, lz4-java, zstd-jni or Brotli4j. */
  JNI,
  /** Apache Hadoop's own codec for the algorithm. */
  HADOOP,
  /**
   * The library-backed codec with its ByteBuff decompression turned off, so that HFile blocks are
   * decompressed through the stream path. Only meaningful for the HBase path of codecs that have a
   * ByteBuff decompressor.
   */
  JNI_STREAM,
  /**
   * HBase's Java code through its ByteBuffer API with direct buffers on both sides. Kernel suite
   * only.
   */
  JAVA_DIRECT,
  /**
   * HBase's Java code through its byte array API, measured after the same code has also been run
   * through its ByteBuffer API with direct buffers in the same JVM, as a server that uses both
   * would. Kernel suite only.
   */
  JAVA_MIXED,
  /**
   * HBase's Java codec with its ByteBuff decompression turned off, so that HFile blocks are
   * decompressed through the stream path. HBase path only.
   */
  JAVA_STREAM,
  /**
   * HBase's Java Zstandard codec configured to write plain Zstandard frames, decompressing its own
   * output rather than the reference output, which uses the block framing. HBase path, ZSTD only.
   */
  JAVA_FRAMES,
  /** As {@link #JAVA_FRAMES}, with ByteBuff decompression turned off. HBase path, ZSTD only. */
  JAVA_FRAMES_STREAM,
  /**
   * HBase's Java Zstandard codec decompressing the output of Hadoop's ZStandardCodec, which needs
   * Hadoop's native library, rather than the reference output. HBase path, ZSTD only; decompression
   * only.
   */
  JAVA_FROM_HADOOP,
  /** As {@link #JAVA_FROM_HADOOP}, with ByteBuff decompression turned off. */
  JAVA_FROM_HADOOP_STREAM,
  /**
   * The native kernels of hbase-compression-native through JNI, behind HBase's adapters
   * ({@code Lz4NativeCodec}, {@code ZstdNativeCodec} and {@code SnappyNativeCodec} on the HBase
   * path), with the JNI binding's default array access: critical array access unless the JVM sets
   * the binding's array access property. LZ4, Zstandard, without the Java codec's Zstandard tuning,
   * and Snappy.
   */
  NATIVE,
  /** As {@link #NATIVE}, with the JNI binding copying array regions in native code. */
  NATIVE_REGION_COPY,
  /**
   * As {@link #NATIVE}, with the JNI binding copying arrays through per-thread direct buffers and
   * calling its direct buffer entry points.
   */
  NATIVE_DIRECT_COPY,
  /** The native kernels through their direct buffer methods, on direct buffers. Kernel only. */
  NATIVE_DIRECT;

  /** Whether this calls the native library of hbase-compression-native. */
  public boolean isNative() {
    return this == NATIVE || this == NATIVE_REGION_COPY || this == NATIVE_DIRECT_COPY
      || this == NATIVE_DIRECT;
  }

  /**
   * The JNI binding array access this implementation selects, as the value of the binding's system
   * property, or null for its default.
   */
  public String nativeArrayAccess() {
    switch (this) {
      case NATIVE_REGION_COPY:
        return "region_copy";
      case NATIVE_DIRECT_COPY:
        return "direct_copy";
      default:
        return null;
    }
  }

  /** Whether the kernel benchmark measures this through direct buffers. */
  public boolean isDirectKernel() {
    return this == JAVA_DIRECT || this == NATIVE_DIRECT;
  }

  /** Whether this exists only in the kernel suite. */
  public boolean isKernelOnly() {
    return this == JAVA_DIRECT || this == JAVA_MIXED || this == NATIVE_DIRECT;
  }

  /** Whether this is one of the ways of calling HBase's Java code. */
  public boolean isJava() {
    return this == JAVA || this == JAVA_DIRECT || this == JAVA_MIXED || this == JAVA_STREAM
      || this == JAVA_FRAMES || this == JAVA_FRAMES_STREAM || this == JAVA_FROM_HADOOP
      || this == JAVA_FROM_HADOOP_STREAM;
  }

  /** Whether this decompresses the output of Hadoop's codec instead of the reference output. */
  public boolean readsHadoopOutput() {
    return this == JAVA_FROM_HADOOP || this == JAVA_FROM_HADOOP_STREAM;
  }

  /** Whether this is a codec with its ByteBuff decompression turned off. */
  public boolean isStream() {
    return this == JNI_STREAM || this == JAVA_STREAM || this == JAVA_FRAMES_STREAM
      || this == JAVA_FROM_HADOOP_STREAM;
  }

  /** The codec class configured for an algorithm when measuring through Compression.Algorithm. */
  public String codecClassName(Algo algo) {
    switch (this) {
      case JAVA:
      case JAVA_STREAM:
      case JAVA_FRAMES:
      case JAVA_FRAMES_STREAM:
      case JAVA_FROM_HADOOP:
      case JAVA_FROM_HADOOP_STREAM:
        switch (algo.getAlgorithm()) {
          case SNAPPY:
            return "org.apache.hadoop.hbase.io.compress.pure.SnappyCodec";
          case LZ4:
            return "org.apache.hadoop.hbase.io.compress.pure.Lz4Codec";
          case LZO:
            return "org.apache.hadoop.hbase.io.compress.pure.LzoCodec";
          case ZSTD:
            return "org.apache.hadoop.hbase.io.compress.pure.ZstdCodec";
          case BZIP2:
            return "org.apache.hadoop.hbase.io.compress.pure.BZip2Codec";
          case BROTLI:
            return "org.apache.hadoop.hbase.io.compress.pure.BrotliCodec";
          default:
            break;
        }
        break;
      case JNI:
      case JNI_STREAM:
        switch (algo.getAlgorithm()) {
          case SNAPPY:
            return "org.apache.hadoop.hbase.io.compress.xerial.SnappyCodec";
          case LZ4:
            return "org.apache.hadoop.hbase.io.compress.lz4.Lz4Codec";
          case ZSTD:
            return "org.apache.hadoop.hbase.io.compress.zstd.ZstdCodec";
          case BROTLI:
            return "org.apache.hadoop.hbase.io.compress.brotli.BrotliCodec";
          default:
            break;
        }
        break;
      case NATIVE:
      case NATIVE_REGION_COPY:
      case NATIVE_DIRECT_COPY:
      case NATIVE_DIRECT:
        switch (algo.getAlgorithm()) {
          case LZ4:
            return "org.apache.hadoop.hbase.io.compress.natives.Lz4NativeCodec";
          case ZSTD:
            return "org.apache.hadoop.hbase.io.compress.natives.ZstdNativeCodec";
          case SNAPPY:
            return "org.apache.hadoop.hbase.io.compress.natives.SnappyNativeCodec";
          default:
            break;
        }
        break;
      case HADOOP:
        switch (algo.getAlgorithm()) {
          case SNAPPY:
            return "org.apache.hadoop.io.compress.SnappyCodec";
          case LZ4:
            return "org.apache.hadoop.io.compress.Lz4Codec";
          case LZO:
            // Not part of Hadoop; the GPL hadoop-lzo project provides it.
            return "com.hadoop.compression.lzo.LzoCodec";
          case ZSTD:
            return "org.apache.hadoop.io.compress.ZStandardCodec";
          case BZIP2:
            // Pure Java unless Hadoop's native library with bzip2 support is loaded
            return "org.apache.hadoop.io.compress.BZip2Codec";
          default:
            break;
        }
        break;
      default:
        break;
    }
    return null;
  }
}
