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

import com.aayushatharva.brotli4j.Brotli4jLoader;
import com.aayushatharva.brotli4j.decoder.Decoder;
import com.aayushatharva.brotli4j.decoder.DecoderJNI;
import com.aayushatharva.brotli4j.decoder.DirectDecompress;
import com.aayushatharva.brotli4j.encoder.Encoder;
import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdDecompressCtx;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.natives.lib.BlockKernel;
import org.apache.hadoop.hbase.io.compress.natives.lib.NativeCompressionLibrary;
import org.apache.hadoop.hbase.io.compress.natives.lz4.Lz4NativeCompressor;
import org.apache.hadoop.hbase.io.compress.natives.lz4.Lz4NativeDecompressor;
import org.apache.hadoop.hbase.io.compress.natives.snappy.SnappyNativeCompressor;
import org.apache.hadoop.hbase.io.compress.natives.snappy.SnappyNativeDecompressor;
import org.apache.hadoop.hbase.io.compress.natives.zstd.ZstdNativeCompressor;
import org.apache.hadoop.hbase.io.compress.natives.zstd.ZstdNativeDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliEncoder;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameOptions;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.util.ReflectionUtils;
import org.apache.yetus.audience.InterfaceAudience;
import org.xerial.snappy.Snappy;

/**
 * A compression kernel: one buffer in, one buffer out, called as directly as each implementation
 * allows. All implementations work on heap byte arrays, except {@link Impl#JAVA_DIRECT}, which the
 * benchmark calls through {@link DirectJavaKernel}'s direct buffer methods.
 */
@InterfaceAudience.Private
public abstract class KernelCodec {

  /** An upper bound of the compressed size of {@code length} bytes. */
  public abstract int maxCompressedLength(int length);

  /** Compresses src[0, srcLength) into dst and returns the compressed length. */
  public abstract int compress(byte[] src, int srcLength, byte[] dst) throws IOException;

  /** Decompresses src[0, srcLength) into dst[0, dstLength) and returns the decompressed length. */
  public abstract int decompress(byte[] src, int srcLength, byte[] dst, int dstLength)
    throws IOException;

  /** Whether this implementation can compress at the requested level. */
  public boolean canCompress() {
    return true;
  }

  /** What exactly is being measured, for the report. */
  public abstract String describe();

  /**
   * Creates the kernel for an algorithm and implementation.
   * @throws UnsupportedOperationException if there is no such implementation
   * @throws Exception                     if the implementation does not load in this JVM
   */
  public static KernelCodec create(Algo algo, Impl impl) throws Exception {
    if (algo == Algo.BZIP2 && (impl == Impl.JAVA || impl == Impl.HADOOP)) {
      return new StreamKernel((CompressionCodec) ReflectionUtils
        .newInstance(Class.forName(impl.codecClassName(algo)), new Configuration()));
    }
    switch (impl) {
      case JAVA:
      case JAVA_MIXED: {
        JavaKernel kernel = javaKernel(algo);
        if (kernel != null) {
          return kernel;
        }
        break;
      }
      case JAVA_DIRECT: {
        JavaKernel kernel = javaKernel(algo);
        if (kernel != null) {
          return new DirectJavaKernel(kernel);
        }
        break;
      }
      case JNI:
        switch (algo.getAlgorithm()) {
          case SNAPPY:
            return new SnappyJniKernel();
          case LZ4:
            return new Lz4JniKernel();
          case ZSTD:
            return new ZstdJniKernel(algo.getLevel());
          case BROTLI:
            return new Brotli4jKernel(algo.getLevel());
          default:
            break;
        }
        break;
      case NATIVE:
      case NATIVE_REGION_COPY:
      case NATIVE_DIRECT_COPY:
      case NATIVE_DIRECT:
        if (algo.getAlgorithm() == Compression.Algorithm.LZ4) {
          // The JNI kernel of hbase-compression-native, not the lz4-java kernel of this class
          NativeCompressionLibrary.lz4(); // loads the library, or fails with the reason
          BlockKernel k = org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel
            .fast(nativeArrayAccess(impl));
          JavaKernel kernel =
            new JavaKernel(new Lz4NativeCompressor(k), new Lz4NativeDecompressor(k), true);
          return impl == Impl.NATIVE_DIRECT ? new DirectJavaKernel(kernel) : kernel;
        }
        if (algo.getAlgorithm() == Compression.Algorithm.SNAPPY) {
          // The JNI kernel of hbase-compression-native, not the snappy-java kernel of this class
          NativeCompressionLibrary.snappy(); // loads the library, or fails with the reason
          BlockKernel k = org.apache.hadoop.hbase.io.compress.natives.lib.jni.SnappyJniKernel
            .get(nativeArrayAccess(impl));
          JavaKernel kernel =
            new JavaKernel(new SnappyNativeCompressor(k), new SnappyNativeDecompressor(k), true);
          return impl == Impl.NATIVE_DIRECT ? new DirectJavaKernel(kernel) : kernel;
        }
        if (algo.isZstd() && !algo.isTuned()) {
          NativeCompressionLibrary.zstd(algo.getLevel(), false); // loads the library, or fails
          BlockKernel k = org.apache.hadoop.hbase.io.compress.natives.lib.jni.ZstdJniKernel
            .of(algo.getLevel(), false, nativeArrayAccess(impl));
          JavaKernel kernel =
            new JavaKernel(new ZstdNativeCompressor(k), new ZstdNativeDecompressor(k), true);
          return impl == Impl.NATIVE_DIRECT ? new DirectJavaKernel(kernel) : kernel;
        }
        break;
      case HADOOP: {
        String className = impl.codecClassName(algo);
        if (className != null) {
          Configuration conf = new Configuration();
          if (algo.isZstd()) {
            conf.setInt("io.compression.codec.zstd.level", algo.getLevel());
          }
          // One buffer per call: give hadoop-lzo buffers that hold a whole input and its worst case
          conf.setInt("io.compression.codec.lzo.buffersize", 512 * 1024);
          return new HadoopKernel(
            (CompressionCodec) ReflectionUtils.newInstance(Class.forName(className), conf));
        }
        break;
      }
      default:
        break;
    }
    throw new UnsupportedOperationException("No " + impl + " kernel for " + algo);
  }

  /** The JNI binding array access of a native implementation. */
  private static org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel.ArrayAccess
    nativeArrayAccess(Impl impl) {
    // Named in full: Lz4JniKernel in this class is the lz4-java kernel
    return impl.nativeArrayAccess() == null
      ? org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel.defaultArrayAccess()
      : org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel.ArrayAccess
        .valueOf(impl.nativeArrayAccess().toUpperCase(Locale.ROOT));
  }

  private static JavaKernel javaKernel(Algo algo) {
    switch (algo.getAlgorithm()) {
      case SNAPPY:
        return new JavaKernel(new SnappyCompressor(), new SnappyDecompressor(), true);
      case LZ4:
        return new JavaKernel(new Lz4Compressor(), new Lz4Decompressor(), true);
      case LZO:
        return new JavaKernel(new LzoCompressor(), new LzoDecompressor(), true);
      case ZSTD:
        // the level compressor, as HBase's Java Zstandard codec uses at every level, with the
        // entry's settings, writing frames as the zstd-jni kernel does: no checksum, the content
        // size in the smallest field
        return new JavaKernel(new ZstdLevelCompressor(algo.getLevel(),
          ZstdFrameOptions.of(false, false), algo.getTuning()), new ZstdDecompressor(), true);
      case BROTLI:
        // The Java Brotli encoder compresses at qualities 5 and 6, with the window HBase's codecs
        // and Brotli4j use by default
        return HBasePath.javaBrotliCompresses(algo)
          ? new JavaKernel(new BrotliKernelCompressor(algo.getLevel()), new BrotliDecompressor(),
            true)
          : new JavaKernel(null, new BrotliDecompressor(), false);
      default:
        return null;
    }
  }

  /** The Java Brotli encoder, with a window of 22 bits, as the Java Brotli codec uses it. */
  static final class BrotliKernelCompressor implements Compressor {
    private final BrotliEncoder encoder;

    BrotliKernelCompressor(int quality) {
      this.encoder = new BrotliEncoder(quality, 22);
    }

    @Override
    public int maxCompressedLength(int uncompressedSize) {
      return BrotliEncoder.maxCompressedLength(uncompressedSize);
    }

    @Override
    public int compress(byte[] input, int inputOffset, int inputLength, byte[] output,
      int outputOffset, int maxOutputLength) {
      return encoder.compress(input, inputOffset, inputLength, output, outputOffset,
        maxOutputLength);
    }

    @Override
    public void compress(ByteBuffer input, ByteBuffer output) {
      encoder.compress(input, output);
    }

    @Override
    public String toString() {
      return "BrotliEncoder quality " + encoder.quality();
    }
  }

  /** HBase's Java code, through its byte array API. */
  static final class JavaKernel extends KernelCodec {
    private final Compressor compressor;
    private final Decompressor decompressor;
    private final boolean canCompress;

    JavaKernel(Compressor compressor, Decompressor decompressor, boolean canCompress) {
      this.compressor = compressor;
      this.decompressor = decompressor;
      this.canCompress = canCompress;
    }

    @Override
    public int maxCompressedLength(int length) {
      return compressor == null ? length : compressor.maxCompressedLength(length);
    }

    @Override
    public int compress(byte[] src, int srcLength, byte[] dst) {
      if (compressor == null) {
        throw new UnsupportedOperationException(describe());
      }
      return compressor.compress(src, 0, srcLength, dst, 0, dst.length);
    }

    @Override
    public int decompress(byte[] src, int srcLength, byte[] dst, int dstLength) {
      return decompressor.decompress(src, 0, srcLength, dst, 0, dstLength);
    }

    @Override
    public boolean canCompress() {
      return canCompress;
    }

    @Override
    public String describe() {
      if (compressor == null) {
        return decompressor.getClass().getSimpleName() + " (decompression only)";
      }
      String name = compressor.getClass().getSimpleName();
      if (compressor instanceof ZstdLevelCompressor) {
        name += " level " + ((ZstdLevelCompressor) compressor).getLevel();
      }
      if (compressor instanceof BrotliKernelCompressor) {
        name = compressor.toString();
      }
      if (
        compressor instanceof Lz4NativeCompressor || compressor instanceof ZstdNativeCompressor
          || compressor instanceof SnappyNativeCompressor
      ) {
        // The native adapters name their kernel and its array access
        return compressor.toString();
      }
      return name + "/" + decompressor.getClass().getSimpleName()
        + (canCompress ? "" : " (decompression only at this level)");
    }
  }

  /**
   * HBase's Java code, through its ByteBuffer API with direct buffers. The byte array methods copy
   * through direct buffers and are only for checks; the benchmark calls the ByteBuffer methods.
   */
  static final class DirectJavaKernel extends KernelCodec {
    private final JavaKernel kernel;

    DirectJavaKernel(JavaKernel kernel) {
      this.kernel = kernel;
    }

    /** A direct buffer holding a copy of {@code src[0, length)}, positioned at zero. */
    static ByteBuffer direct(byte[] src, int length) {
      ByteBuffer buffer = ByteBuffer.allocateDirect(length);
      buffer.put(src, 0, length).flip();
      return buffer;
    }

    /** Compresses src (from zero to its limit) into dst, and returns the compressed length. */
    public int compress(ByteBuffer src, ByteBuffer dst) {
      src.rewind();
      dst.clear();
      kernel.compressor.compress(src, dst);
      return dst.position();
    }

    /** Decompresses src (from zero to its limit) into dst, and returns the length written. */
    public int decompress(ByteBuffer src, ByteBuffer dst) {
      src.rewind();
      dst.clear();
      kernel.decompressor.decompress(src, dst);
      return dst.position();
    }

    @Override
    public int maxCompressedLength(int length) {
      return kernel.maxCompressedLength(length);
    }

    @Override
    public int compress(byte[] src, int srcLength, byte[] dst) {
      ByteBuffer out = ByteBuffer.allocateDirect(dst.length);
      int n = compress(direct(src, srcLength), out);
      out.flip();
      out.get(dst, 0, n);
      return n;
    }

    @Override
    public int decompress(byte[] src, int srcLength, byte[] dst, int dstLength) {
      ByteBuffer out = ByteBuffer.allocateDirect(dstLength);
      int n = decompress(direct(src, srcLength), out);
      out.flip();
      out.get(dst, 0, n);
      return n;
    }

    @Override
    public boolean canCompress() {
      return kernel.canCompress();
    }

    @Override
    public String describe() {
      return kernel.describe() + " (direct ByteBuffers)";
    }
  }

  /** snappy-java through its byte array API. */
  static final class SnappyJniKernel extends KernelCodec {
    SnappyJniKernel() throws IOException {
      // Fail here, not in the benchmark, if the native library cannot load
      Snappy.getNativeLibraryVersion();
    }

    @Override
    public int maxCompressedLength(int length) {
      return Snappy.maxCompressedLength(length);
    }

    @Override
    public int compress(byte[] src, int srcLength, byte[] dst) throws IOException {
      return Snappy.compress(src, 0, srcLength, dst, 0);
    }

    @Override
    public int decompress(byte[] src, int srcLength, byte[] dst, int dstLength) throws IOException {
      return Snappy.uncompress(src, 0, srcLength, dst, 0);
    }

    @Override
    public String describe() {
      return "snappy-java " + Snappy.getNativeLibraryVersion();
    }
  }

  /** lz4-java, with the instances HBase's lz4 codec uses. */
  static final class Lz4JniKernel extends KernelCodec {
    private final LZ4Factory factory = LZ4Factory.fastestInstance();
    private final LZ4Compressor compressor = factory.fastCompressor();
    private final LZ4SafeDecompressor decompressor = factory.safeDecompressor();

    @Override
    public int maxCompressedLength(int length) {
      return compressor.maxCompressedLength(length);
    }

    @Override
    public int compress(byte[] src, int srcLength, byte[] dst) {
      return compressor.compress(src, 0, srcLength, dst, 0, dst.length);
    }

    @Override
    public int decompress(byte[] src, int srcLength, byte[] dst, int dstLength) {
      return decompressor.decompress(src, 0, srcLength, dst, 0, dstLength);
    }

    @Override
    public String describe() {
      return "lz4-java " + factory + " fastCompressor/safeDecompressor";
    }
  }

  /** zstd-jni, through the context API HBase's zstd codec uses. */
  static final class ZstdJniKernel extends KernelCodec {
    private final int level;
    private final ZstdCompressCtx cctx = new ZstdCompressCtx();
    private final ZstdDecompressCtx dctx = new ZstdDecompressCtx();

    ZstdJniKernel(int level) {
      this.level = level;
      cctx.setLevel(level);
    }

    @Override
    public int maxCompressedLength(int length) {
      return (int) Zstd.compressBound(length);
    }

    @Override
    public int compress(byte[] src, int srcLength, byte[] dst) {
      return cctx.compressByteArray(dst, 0, dst.length, src, 0, srcLength);
    }

    @Override
    public int decompress(byte[] src, int srcLength, byte[] dst, int dstLength) {
      return dctx.decompressByteArray(dst, 0, dstLength, src, 0, srcLength);
    }

    @Override
    public String describe() {
      return "zstd-jni level " + level;
    }
  }

  /**
   * Brotli4j, through the byte array calls HBase's Brotli4j codec makes: one encoder call per
   * buffer, at the quality and with Brotli4j's default window, and one decoder call per buffer.
   * Both return a new array, which is copied into the destination, as the codec copies them.
   */
  static final class Brotli4jKernel extends KernelCodec {
    private final int quality;
    private final Encoder.Parameters params;

    Brotli4jKernel(int quality) {
      // Fail here, not in the benchmark, if the native library cannot load
      Brotli4jLoader.ensureAvailability();
      this.quality = quality;
      this.params = new Encoder.Parameters().setQuality(quality);
    }

    @Override
    public int maxCompressedLength(int length) {
      return length + (length >> 2) + 1024;
    }

    @Override
    public int compress(byte[] src, int srcLength, byte[] dst) throws IOException {
      byte[] out = Encoder.compress(src, 0, srcLength, params);
      if (out.length > dst.length) {
        throw new IOException("Output buffer too small: " + out.length + " > " + dst.length);
      }
      System.arraycopy(out, 0, dst, 0, out.length);
      return out.length;
    }

    @Override
    public int decompress(byte[] src, int srcLength, byte[] dst, int dstLength) throws IOException {
      DirectDecompress result =
        Decoder.decompress(srcLength == src.length ? src : Arrays.copyOf(src, srcLength));
      if (result.getResultStatus() != DecoderJNI.Status.DONE) {
        throw new IOException("Brotli4j: " + result.getResultStatus());
      }
      byte[] out = result.getDecompressedData();
      if (out.length > dstLength) {
        throw new IOException("Output buffer too small: " + out.length + " > " + dstLength);
      }
      System.arraycopy(out, 0, dst, 0, out.length);
      return out.length;
    }

    @Override
    public String describe() {
      return "Brotli4j quality " + quality + " Encoder.compress/Decoder.decompress (byte arrays)";
    }
  }

  /**
   * Hadoop's codec, through its Compressor and Decompressor, one buffer per call. This is the work
   * BlockCompressorStream and BlockDecompressorStream ask of them for one block, without the
   * framing.
   */
  static final class HadoopKernel extends KernelCodec {
    private final CompressionCodec codec;
    private final org.apache.hadoop.io.compress.Compressor compressor;
    private final org.apache.hadoop.io.compress.Decompressor decompressor;

    HadoopKernel(CompressionCodec codec) {
      this.codec = codec;
      this.compressor = codec.createCompressor();
      this.decompressor = codec.createDecompressor();
    }

    @Override
    public int maxCompressedLength(int length) {
      return length + length / 2 + 1024;
    }

    @Override
    public int compress(byte[] src, int srcLength, byte[] dst) throws IOException {
      compressor.reset();
      compressor.setInput(src, 0, srcLength);
      compressor.finish();
      int n = 0;
      while (!compressor.finished() && n < dst.length) {
        n += compressor.compress(dst, n, dst.length - n);
      }
      return n;
    }

    @Override
    public int decompress(byte[] src, int srcLength, byte[] dst, int dstLength) throws IOException {
      decompressor.reset();
      decompressor.setInput(src, 0, srcLength);
      int n = 0;
      int idle = 0;
      while (n < dstLength && !decompressor.finished()) {
        int r = decompressor.decompress(dst, n, dstLength - n);
        if (r == 0 && decompressor.needsInput()) {
          // A decompressor that drains an internal buffer in steps (Hadoop's native bzip2) can
          // report no progress once while it still holds output, so stop on the second time
          if (++idle > 1) {
            break;
          }
        } else {
          idle = 0;
        }
        n += r;
      }
      return n;
    }

    @Override
    public String describe() {
      return codec.getClass().getName() + " " + compressor.getClass().getSimpleName() + "/"
        + decompressor.getClass().getSimpleName();
    }
  }

  /**
   * A codec through the streams it creates, one stream per buffer, for stream formats such as
   * bzip2, where the codec's streams do the work. This is what HBase asks of the codec for one
   * HFile block.
   */
  static final class StreamKernel extends KernelCodec {
    private final CompressionCodec codec;
    private final ArraySink sink = new ArraySink();

    StreamKernel(CompressionCodec codec) {
      this.codec = codec;
    }

    @Override
    public int maxCompressedLength(int length) {
      return length + length / 100 + 1024;
    }

    @Override
    public int compress(byte[] src, int srcLength, byte[] dst) throws IOException {
      sink.reset(dst);
      try (CompressionOutputStream out = codec.createOutputStream(sink)) {
        out.write(src, 0, srcLength);
        out.finish();
      }
      return sink.count;
    }

    @Override
    public int decompress(byte[] src, int srcLength, byte[] dst, int dstLength) throws IOException {
      try (InputStream in = codec.createInputStream(new ByteArrayInputStream(src, 0, srcLength))) {
        IOUtils.readFully(in, dst, 0, dstLength);
      }
      return dstLength;
    }

    @Override
    public String describe() {
      return codec.getClass().getName() + " streams";
    }
  }

  /** Writes into a given array. */
  static final class ArraySink extends OutputStream {
    private byte[] buf;
    private int count;

    void reset(byte[] buf) {
      this.buf = buf;
      this.count = 0;
    }

    @Override
    public void write(int b) throws IOException {
      if (count >= buf.length) {
        throw new IOException("Output buffer full");
      }
      buf[count++] = (byte) b;
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      if (len > buf.length - count) {
        throw new IOException("Output buffer full");
      }
      System.arraycopy(b, off, buf, count, len);
      count += len;
    }
  }
}
