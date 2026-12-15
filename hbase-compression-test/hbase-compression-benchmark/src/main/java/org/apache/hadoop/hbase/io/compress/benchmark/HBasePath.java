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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import org.apache.commons.io.IOUtils;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.HBaseConfiguration;
import org.apache.hadoop.hbase.HConstants;
import org.apache.hadoop.hbase.io.ByteBuffInputStream;
import org.apache.hadoop.hbase.io.ByteBufferOutputStream;
import org.apache.hadoop.hbase.io.compress.CodecPool;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.natives.NativeKernels;
import org.apache.hadoop.hbase.io.compress.natives.lib.jni.Lz4JniKernel;
import org.apache.hadoop.hbase.io.compress.pure.ZstdCodec;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliEncoder;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdTuning;
import org.apache.hadoop.hbase.io.encoding.DataBlockEncoding;
import org.apache.hadoop.hbase.io.encoding.HFileBlockDefaultDecodingContext;
import org.apache.hadoop.hbase.io.encoding.HFileBlockDefaultEncodingContext;
import org.apache.hadoop.hbase.io.hfile.HFileContext;
import org.apache.hadoop.hbase.io.hfile.HFileContextBuilder;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.hadoop.hbase.util.Bytes;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Compression and decompression through the code HBase runs in production, with a given codec class
 * configured for the algorithm. There is one implementation for each {@link InputClass.Path}:
 * <ul>
 * <li>HFile blocks go through {@link HFileBlockDefaultEncodingContext} and
 * {@link HFileBlockDefaultDecodingContext}, the classes the HFile block writer and reader use. On
 * read the decoding context takes the ByteBuff decompression path when the codec offers one. Block
 * buffers on the read side are direct, as they are when the region server's buffer pool is on.</li>
 * <li>WAL values go through a long-lived compression stream that is flushed after every value, and
 * a long-lived decompression stream that is fed one value's bytes at a time, as WAL value
 * compression does.</li>
 * <li>RPC cell blocks go through a codec stream created for each block, with pooled compressors and
 * decompressors, as the RPC cell block builder does.</li>
 * </ul>
 * A path may hold several variants of its input class (see {@link Inputs#variants}): each operation
 * then compresses, or decompresses, every variant in turn, through the same contexts, streams and
 * output buffers, as successive blocks, values or cell blocks would go.
 */
@InterfaceAudience.Private
public abstract class HBasePath {

  /** The buffer size WAL value compression passes to its streams. */
  static final int WAL_IO_BUFFER_SIZE = 64 * 1024;

  protected final Compression.Algorithm algorithm;
  protected final Configuration conf;
  protected final CompressionCodec codec;
  protected final List<Inputs.Input> inputs;
  protected final int variants;
  /** The largest uncompressed size of the variants. */
  protected final int maxLength;

  protected HBasePath(Compression.Algorithm algorithm, Configuration conf, CompressionCodec codec,
    List<Inputs.Input> inputs) {
    this.algorithm = algorithm;
    this.conf = conf;
    this.codec = codec;
    this.inputs = inputs;
    this.variants = inputs.size();
    int max = 0;
    for (Inputs.Input in : inputs) {
      max = Math.max(max, in.getData().length);
    }
    this.maxLength = max;
  }

  /** The uncompressed data of a variant. */
  protected byte[] data(int variant) {
    return inputs.get(variant).getData();
  }

  /**
   * Configures the algorithm to use the implementation's codec class and returns the configuration.
   * This reloads the codec of a global {@link Compression.Algorithm}, which is only safe while
   * nothing else in the JVM is using the algorithm.
   */
  static Configuration configure(Algo algo, Impl impl) {
    String className = impl.codecClassName(algo);
    if (className == null) {
      throw new UnsupportedOperationException("No " + impl + " codec for " + algo);
    }
    Configuration conf = HBaseConfiguration.create();
    conf.set(codecClassKey(algo.getAlgorithm()), className);
    if (algo.isZstd()) {
      conf.setInt("hbase.io.compress.zstd.level", algo.getLevel());
      conf.setInt("io.compression.codec.zstd.level", algo.getLevel());
      ZstdTuning tuning = algo.getTuning();
      conf.setInt(ZstdCodec.ZSTD_MIN_MATCH_KEY, tuning.getMinMatch());
      conf.setInt(ZstdCodec.ZSTD_TARGET_LENGTH_KEY, tuning.getTargetLength());
      conf.setInt(ZstdCodec.ZSTD_LITERALS_MIN_GAIN_KEY, tuning.getLiteralsMinGain());
      conf.setBoolean(ZstdCodec.ZSTD_PREDEFINED_SEQUENCES_KEY, tuning.isPredefinedSequences());
      conf.set(ZstdCodec.ZSTD_TUNING_KEY,
        algo.isThroughput() ? ZstdCodec.ZSTD_TUNING_THROUGHPUT : ZstdCodec.ZSTD_TUNING_REFERENCE);
      if (impl == Impl.JAVA_FRAMES || impl == Impl.JAVA_FRAMES_STREAM) {
        // The Java codec writes the block framing unless configured to write frames
        conf.set("hbase.io.compress.zstd.format", "frame");
      }
    }
    if (algo.isBrotli()) {
      conf.setInt("hbase.io.compress.brotli.level", algo.getLevel());
    }
    if (impl.isNative()) {
      // Never measure the Java fallback of a native codec
      conf.setBoolean(NativeKernels.REQUIRED_KEY, true);
      // The codec takes the JNI binding's array access from this property when it creates kernels
      String access = impl.nativeArrayAccess();
      if (access == null) {
        System.clearProperty(Lz4JniKernel.ARRAY_ACCESS_PROPERTY);
      } else {
        System.setProperty(Lz4JniKernel.ARRAY_ACCESS_PROPERTY, access);
      }
    }
    if (impl.isStream()) {
      for (String name : new String[] { "snappy", "lz4", "lzo", "zstd", "brotli" }) {
        conf.setBoolean("hbase.io.compress." + name + ".allowByteBuffDecompression", false);
      }
    }
    return conf;
  }

  static String codecClassKey(Compression.Algorithm algorithm) {
    switch (algorithm) {
      case SNAPPY:
        return Compression.SNAPPY_CODEC_CLASS_KEY;
      case LZ4:
        return Compression.LZ4_CODEC_CLASS_KEY;
      case LZO:
        return Compression.LZO_CODEC_CLASS_KEY;
      case ZSTD:
        return Compression.ZSTD_CODEC_CLASS_KEY;
      case BZIP2:
        return Compression.BZIP2_CODEC_CLASS_KEY;
      case BROTLI:
        return Compression.BROTLI_CODEC_CLASS_KEY;
      default:
        throw new IllegalArgumentException(algorithm.toString());
    }
  }

  /** Whether the implementation's codec compresses at the algorithm's level. */
  static boolean canCompress(Algo algo, Impl impl) {
    // Every implementation compresses at every level the benchmarks use, except the Java Brotli
    // codec, which compresses at qualities 5 and 6 only
    return !(algo.isBrotli() && impl.isJava() && !javaBrotliCompresses(algo));
  }

  /** Whether the Java Brotli encoder compresses at the algorithm's quality. */
  static boolean javaBrotliCompresses(Algo algo) {
    return algo.getLevel() >= BrotliEncoder.MIN_QUALITY
      && algo.getLevel() <= BrotliEncoder.MAX_QUALITY;
  }

  /**
   * Whether the implementation decompresses its own output instead of the reference output: the
   * Zstandard implementations that write plain Zstandard frames, Hadoop's ZStandardCodec, which
   * reads that format, and the Java codec configured to write frames, so that its decompression
   * benchmarks measure the decoding of frames.
   */
  static boolean writesOwnFormat(Algo algo, Impl impl) {
    return (impl == Impl.HADOOP || impl == Impl.JAVA_FRAMES || impl == Impl.JAVA_FRAMES_STREAM)
      && algo.isZstd();
  }

  /**
   * Opens the path for an implementation. Decompression will read data compressed by the
   * algorithm's reference implementation through the same path. Checks that both directions
   * reproduce the input.
   */
  static HBasePath open(Algo algo, Impl impl, InputClass inputClass) throws Exception {
    return open(algo, impl, inputClass, 1);
  }

  /** As {@link #open(Algo, Impl, InputClass)}, with the first {@code variants} of the class. */
  static HBasePath open(Algo algo, Impl impl, InputClass inputClass, int variants)
    throws Exception {
    List<Inputs.Input> input = Inputs.variants(inputClass, variants);
    Compression.Algorithm algorithm = algo.getAlgorithm();
    // Compress with the reference codec first, or with Hadoop's for an implementation reading its
    // output
    Configuration refConf =
      configure(algo, impl.readsHadoopOutput() ? Impl.HADOOP : algo.getWriterImpl());
    HBasePath ref = create(algorithm, refConf, algorithm.reload(refConf), input, true);
    byte[][][] refCompressed;
    try {
      refCompressed = ref.compressForDecompression();
    } finally {
      ref.close();
    }
    Configuration conf = configure(algo, impl);
    HBasePath path =
      create(algorithm, conf, algorithm.reload(conf), input, canCompress(algo, impl));
    boolean ownFormat = writesOwnFormat(algo, impl);
    if (!ownFormat) {
      path.setCompressed(refCompressed);
      path.checkOutput("decompression of the reference output");
    }
    if (canCompress(algo, impl)) {
      path.setCompressed(path.compressForDecompression());
      path.checkOutput("decompression of this codec's output");
      if (!ownFormat) {
        path.setCompressed(refCompressed);
      }
    }
    return path;
  }

  /**
   * Creates the path. A path that does not compress, for a codec that only decompresses, takes no
   * compressor, since HBase's block encoding context and WAL compression take one when created.
   */
  private static HBasePath create(Compression.Algorithm algorithm, Configuration conf,
    CompressionCodec codec, List<Inputs.Input> input, boolean compresses) {
    switch (input.get(0).getInputClass().getPath()) {
      case HFILE_BLOCK:
        return new HFileBlockPath(algorithm, conf, codec, input, compresses);
      case WAL_VALUES:
        return new WalValuePath(algorithm, conf, codec, input, compresses);
      case CELL_BLOCK:
        return new CellBlockPath(algorithm, conf, codec, input);
      default:
        throw new IllegalArgumentException(input.get(0).getInputClass().toString());
    }
  }

  /**
   * Compresses each variant once and returns the total compressed size. The benchmarked operation.
   */
  public int compress() throws IOException {
    if (variants == 1) {
      return compress(0);
    }
    int total = 0;
    for (int v = 0; v < variants; v++) {
      total += compress(v);
    }
    return total;
  }

  /**
   * Decompresses each variant's data given to {@link #setCompressed(byte[][][])} and returns the
   * total decompressed size. The benchmarked operation.
   */
  public int decompress() throws IOException {
    if (variants == 1) {
      return decompress(0);
    }
    int total = 0;
    for (int v = 0; v < variants; v++) {
      total += decompress(v);
    }
    return total;
  }

  /** Compresses a variant once and returns its compressed size. */
  abstract int compress(int variant) throws IOException;

  /** Decompresses a variant's compressed data and returns its decompressed size. */
  abstract int decompress(int variant) throws IOException;

  /**
   * Compresses each variant once and returns, for each, its compressed data in the form
   * {@link #setCompressed} takes.
   */
  byte[][][] compressForDecompression() throws IOException {
    byte[][][] result = new byte[variants][][];
    for (int v = 0; v < variants; v++) {
      result[v] = compressForDecompression(v);
    }
    return result;
  }

  /** Compresses a variant once and returns its compressed data, in one or more segments. */
  abstract byte[][] compressForDecompression(int variant) throws IOException;

  /** Sets the compressed data of every variant, which {@link #decompress()} reads. */
  abstract void setCompressed(byte[][][] compressed);

  /** The output of the last {@link #decompress(int)}. */
  abstract byte[] lastOutput();

  /** Returns pooled resources. */
  abstract void close();

  /** Decompresses each variant in turn and checks its output. */
  private void checkOutput(String what) throws IOException {
    for (int v = 0; v < variants; v++) {
      decompress(v);
      if (!Arrays.equals(data(v), lastOutput())) {
        throw new IllegalStateException(
          "Check failed for " + algorithm + " " + codec.getClass().getName() + " "
            + inputs.get(0).getInputClass() + " variant " + v + ": " + what);
      }
    }
  }

  /** HFile data block compression and decompression. */
  static final class HFileBlockPath extends HBasePath {
    private static final int HEADER_SIZE = HConstants.HFILEBLOCK_HEADER_SIZE;
    private final byte[][] withHeader;
    private final HFileBlockDefaultEncodingContext encodingContext;
    private final HFileBlockDefaultDecodingContext decodingContext;
    private final ByteBuff outBuff;
    private ByteBuff[] inBuff;
    private int[] compressedSize;
    private int lastVariant;

    HFileBlockPath(Compression.Algorithm algorithm, Configuration conf, CompressionCodec codec,
      List<Inputs.Input> input, boolean compresses) {
      super(algorithm, conf, codec, input);
      // The block writer passes the block with room for the header in front of it
      withHeader = new byte[variants][];
      for (int v = 0; v < variants; v++) {
        byte[] data = data(v);
        withHeader[v] = new byte[HEADER_SIZE + data.length];
        System.arraycopy(data, 0, withHeader[v], HEADER_SIZE, data.length);
      }
      HFileContext context =
        new HFileContextBuilder(Inputs.blockLayoutContext()).withCompression(algorithm)
          .withDecompressionContext(algorithm.getHFileDecompressionContextForConfiguration(conf))
          .build();
      encodingContext = compresses
        ? new HFileBlockDefaultEncodingContext(conf, DataBlockEncoding.NONE,
          HConstants.HFILEBLOCK_DUMMY_HEADER, context)
        : null;
      decodingContext = new HFileBlockDefaultDecodingContext(conf, context);
      outBuff = new SingleByteBuff(ByteBuffer.allocateDirect(maxLength));
    }

    @Override
    int compress(int variant) throws IOException {
      if (encodingContext == null) {
        throw new UnsupportedOperationException(codec.getClass().getName());
      }
      byte[] w = withHeader[variant];
      return encodingContext.compressAndEncrypt(w, 0, w.length).getLength() - HEADER_SIZE;
    }

    @Override
    byte[][] compressForDecompression(int variant) throws IOException {
      byte[] w = withHeader[variant];
      Bytes b = encodingContext.compressAndEncrypt(w, 0, w.length);
      return new byte[][] {
        Arrays.copyOfRange(b.get(), b.getOffset() + HEADER_SIZE, b.getOffset() + b.getLength()) };
    }

    @Override
    void setCompressed(byte[][][] compressed) {
      inBuff = new ByteBuff[variants];
      compressedSize = new int[variants];
      for (int v = 0; v < variants; v++) {
        byte[] c = compressed[v][0];
        ByteBuffer bb = ByteBuffer.allocateDirect(c.length);
        bb.put(c);
        bb.flip();
        inBuff[v] = new SingleByteBuff(bb);
        compressedSize[v] = c.length;
      }
    }

    @Override
    int decompress(int variant) throws IOException {
      int length = withHeader[variant].length - HEADER_SIZE;
      ByteBuff in = inBuff[variant];
      in.position(0).limit(compressedSize[variant]);
      outBuff.position(0).limit(length);
      decodingContext.prepareDecoding(compressedSize[variant], length, outBuff, in);
      lastVariant = variant;
      return length;
    }

    @Override
    byte[] lastOutput() {
      int length = withHeader[lastVariant].length - HEADER_SIZE;
      byte[] out = new byte[length];
      ByteBuffer bb = outBuff.nioByteBuffers()[0].duplicate();
      bb.position(0).limit(length);
      bb.get(out);
      return out;
    }

    @Override
    void close() {
      if (encodingContext != null) {
        encodingContext.close();
      }
    }
  }

  /** WAL value compression: one stream for many values, flushed after each value. */
  static final class WalValuePath extends HBasePath {
    private final int[][] bounds;
    private final Compressor compressor;
    private final ByteArrayOutputStream lowerOut = new ByteArrayOutputStream();
    private final OutputStream compressedOut;
    private final Decompressor decompressor;
    private final SegmentInputStream lowerIn = new SegmentInputStream();
    private InputStream compressedIn;
    private final byte[] output;
    private byte[][][] segments;
    private int lastVariant;

    WalValuePath(Compression.Algorithm algorithm, Configuration conf, CompressionCodec codec,
      List<Inputs.Input> input, boolean compresses) {
      super(algorithm, conf, codec, input);
      bounds = new int[variants][];
      for (int v = 0; v < variants; v++) {
        bounds[v] = input.get(v).getBoundaries();
      }
      output = new byte[maxLength];
      try {
        compressor = compresses ? algorithm.getCompressor() : null;
        compressedOut = compresses
          ? algorithm.createCompressionStream(lowerOut, compressor, WAL_IO_BUFFER_SIZE)
          : null;
        decompressor = algorithm.getDecompressor();
        compressedIn =
          algorithm.createDecompressionStream(lowerIn, decompressor, WAL_IO_BUFFER_SIZE);
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    int compress(int variant) throws IOException {
      if (compressedOut == null) {
        throw new UnsupportedOperationException(codec.getClass().getName());
      }
      byte[] data = data(variant);
      int[] bounds = this.bounds[variant];
      int total = 0;
      for (int i = 0; i < bounds.length - 1; i++) {
        compressedOut.write(data, bounds[i], bounds[i + 1] - bounds[i]);
        compressedOut.flush();
        // The WAL copies out each value's compressed bytes
        byte[] compressed = lowerOut.toByteArray();
        lowerOut.reset();
        total += compressed.length;
      }
      return total;
    }

    @Override
    byte[][] compressForDecompression(int variant) throws IOException {
      // The variants continue the same stream, as further values of the same WAL
      byte[] data = data(variant);
      int[] bounds = this.bounds[variant];
      byte[][] result = new byte[bounds.length - 1][];
      for (int i = 0; i < result.length; i++) {
        compressedOut.write(data, bounds[i], bounds[i + 1] - bounds[i]);
        compressedOut.flush();
        result[i] = lowerOut.toByteArray();
        lowerOut.reset();
      }
      return result;
    }

    @Override
    void setCompressed(byte[][][] compressed) {
      if (segments != null && segments != compressed) {
        // Values from another writer are another WAL file, which the WAL reads with a new stream.
        // A codec may detect the format of the data once per stream, so the stream is not reused.
        try {
          compressedIn =
            algorithm.createDecompressionStream(lowerIn, decompressor, WAL_IO_BUFFER_SIZE);
        } catch (IOException e) {
          throw new IllegalStateException(e);
        }
      }
      segments = compressed;
    }

    @Override
    int decompress(int variant) throws IOException {
      byte[][] segments = this.segments[variant];
      int[] bounds = this.bounds[variant];
      for (int i = 0; i < segments.length; i++) {
        lowerIn.reset(segments[i]);
        IOUtils.readFully(compressedIn, output, bounds[i], bounds[i + 1] - bounds[i]);
        // A value larger than the codec's buffer leaves a 4 byte zero length behind
        if (lowerIn.available() == 4) {
          IOUtils.skipFully(lowerIn, 4);
        }
      }
      lastVariant = variant;
      return bounds[bounds.length - 1];
    }

    @Override
    byte[] lastOutput() {
      return Arrays.copyOf(output, data(lastVariant).length);
    }

    @Override
    void close() {
      if (compressor != null) {
        algorithm.returnCompressor(compressor);
      }
      algorithm.returnDecompressor(decompressor);
    }
  }

  /**
   * Gives the decompression stream one value's compressed bytes at a time, as the WAL reader does:
   * reads stop at the end of the current value, and available() reports what is left of it.
   */
  static final class SegmentInputStream extends InputStream {
    private byte[] buf = new byte[0];
    private int pos;

    void reset(byte[] segment) {
      buf = segment;
      pos = 0;
    }

    @Override
    public int read() {
      return pos < buf.length ? buf[pos++] & 0xff : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (pos >= buf.length) {
        return -1;
      }
      int toRead = Math.min(len, buf.length - pos);
      System.arraycopy(buf, pos, b, off, toRead);
      pos += toRead;
      return toRead;
    }

    @Override
    public long skip(long n) {
      int k = (int) Math.min(n, buf.length - pos);
      pos += k;
      return k;
    }

    @Override
    public int available() {
      return buf.length - pos;
    }
  }

  /** RPC cell block compression: a codec stream per block, pooled compressors. */
  static final class CellBlockPath extends HBasePath {
    private final int[][] bounds;
    private final ByteArrayOutputStream blockOut;
    private byte[][] compressed;
    private byte[] output;

    CellBlockPath(Compression.Algorithm algorithm, Configuration conf, CompressionCodec codec,
      List<Inputs.Input> input) {
      super(algorithm, conf, codec, input);
      bounds = new int[variants][];
      for (int v = 0; v < variants; v++) {
        bounds[v] = input.get(v).getBoundaries();
      }
      blockOut = new ByteArrayOutputStream(maxLength * 2);
    }

    @Override
    int compress(int variant) throws IOException {
      byte[] data = data(variant);
      int[] bounds = this.bounds[variant];
      if (codec instanceof Configurable) {
        ((Configurable) codec).setConf(conf);
      }
      Compressor poolCompressor = CodecPool.getCompressor(codec);
      blockOut.reset();
      OutputStream os = codec.createOutputStream(blockOut, poolCompressor);
      try {
        for (int i = 0; i < bounds.length - 1; i++) {
          // KeyValueCodec writes the length prefix a byte at a time, then the cell
          int off = bounds[i];
          os.write(data[off]);
          os.write(data[off + 1]);
          os.write(data[off + 2]);
          os.write(data[off + 3]);
          os.write(data, off + 4, bounds[i + 1] - off - 4);
        }
        os.flush();
      } finally {
        os.close();
        CodecPool.returnCompressor(poolCompressor);
      }
      return blockOut.size();
    }

    @Override
    byte[][] compressForDecompression(int variant) throws IOException {
      compress(variant);
      return new byte[][] { blockOut.toByteArray() };
    }

    @Override
    void setCompressed(byte[][][] c) {
      compressed = new byte[variants][];
      for (int v = 0; v < variants; v++) {
        compressed[v] = c[v][0];
      }
    }

    @Override
    int decompress(int variant) throws IOException {
      byte[] compressed = this.compressed[variant];
      if (codec instanceof Configurable) {
        ((Configurable) codec).setConf(conf);
      }
      Decompressor poolDecompressor = CodecPool.getDecompressor(codec);
      CompressionInputStream cis = codec.createInputStream(
        new ByteBuffInputStream(new SingleByteBuff(ByteBuffer.wrap(compressed))), poolDecompressor);
      try {
        // The cell block builder guesses the decompressed size as three times the compressed size
        ByteBufferOutputStream bbos = new ByteBufferOutputStream(compressed.length * 3);
        IOUtils.copy(cis, bbos);
        bbos.close();
        ByteBuffer result = bbos.getByteBuffer();
        if (output == null) {
          output = new byte[result.remaining()];
          result.duplicate().get(output);
        }
        return result.remaining();
      } finally {
        CodecPool.returnDecompressor(poolDecompressor);
      }
    }

    @Override
    byte[] lastOutput() {
      byte[] out = output;
      output = null;
      return out;
    }

    @Override
    void close() {
    }
  }
}
