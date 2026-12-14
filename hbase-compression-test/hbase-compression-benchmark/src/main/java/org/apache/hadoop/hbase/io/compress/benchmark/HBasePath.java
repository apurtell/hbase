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
import org.apache.commons.io.IOUtils;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.HBaseConfiguration;
import org.apache.hadoop.hbase.HConstants;
import org.apache.hadoop.hbase.io.ByteBuffInputStream;
import org.apache.hadoop.hbase.io.ByteBufferOutputStream;
import org.apache.hadoop.hbase.io.compress.CodecPool;
import org.apache.hadoop.hbase.io.compress.Compression;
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
 */
@InterfaceAudience.Private
public abstract class HBasePath {

  /** The buffer size WAL value compression passes to its streams. */
  static final int WAL_IO_BUFFER_SIZE = 64 * 1024;

  protected final Compression.Algorithm algorithm;
  protected final Configuration conf;
  protected final CompressionCodec codec;
  protected final Inputs.Input input;
  protected final byte[] data;

  protected HBasePath(Compression.Algorithm algorithm, Configuration conf, CompressionCodec codec,
    Inputs.Input input) {
    this.algorithm = algorithm;
    this.conf = conf;
    this.codec = codec;
    this.input = input;
    this.data = input.getData();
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
      if (impl == Impl.JAVA_FRAMES || impl == Impl.JAVA_FRAMES_STREAM) {
        // The Java codec writes the block framing unless configured to write frames
        conf.set("hbase.io.compress.zstd.format", "frame");
      }
    }
    if (impl.isStream()) {
      for (String name : new String[] { "snappy", "lz4", "lzo", "zstd" }) {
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
      default:
        throw new IllegalArgumentException(algorithm.toString());
    }
  }

  /** Whether the implementation's codec compresses at the algorithm's level. */
  static boolean canCompress(Algo algo, Impl impl) {
    // Every implementation compresses at every level the benchmarks use
    return true;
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
    Inputs.Input input = Inputs.get(inputClass);
    Compression.Algorithm algorithm = algo.getAlgorithm();
    // Compress with the reference codec first, or with Hadoop's for an implementation reading its
    // output
    Configuration refConf =
      configure(algo, impl.readsHadoopOutput() ? Impl.HADOOP : algo.getReferenceImpl());
    HBasePath ref = create(algorithm, refConf, algorithm.reload(refConf), input);
    byte[][] refCompressed;
    try {
      refCompressed = ref.compressForDecompression();
    } finally {
      ref.close();
    }
    Configuration conf = configure(algo, impl);
    HBasePath path = create(algorithm, conf, algorithm.reload(conf), input);
    boolean ownFormat = writesOwnFormat(algo, impl);
    if (!ownFormat) {
      path.setCompressed(refCompressed);
      path.decompress();
      path.checkOutput("decompression of the reference output");
    }
    if (canCompress(algo, impl)) {
      path.setCompressed(path.compressForDecompression());
      path.decompress();
      path.checkOutput("decompression of this codec's output");
      if (!ownFormat) {
        path.setCompressed(refCompressed);
      }
    }
    return path;
  }

  private static HBasePath create(Compression.Algorithm algorithm, Configuration conf,
    CompressionCodec codec, Inputs.Input input) {
    switch (input.getInputClass().getPath()) {
      case HFILE_BLOCK:
        return new HFileBlockPath(algorithm, conf, codec, input);
      case WAL_VALUES:
        return new WalValuePath(algorithm, conf, codec, input);
      case CELL_BLOCK:
        return new CellBlockPath(algorithm, conf, codec, input);
      default:
        throw new IllegalArgumentException(input.getInputClass().toString());
    }
  }

  /** Compresses the input once and returns the total compressed size. The benchmarked operation. */
  public abstract int compress() throws IOException;

  /**
   * Decompresses the data given to {@link #setCompressed(byte[][])} and returns the decompressed
   * size. The benchmarked operation.
   */
  public abstract int decompress() throws IOException;

  /** Compresses the input once and returns it in the form {@link #setCompressed} takes. */
  abstract byte[][] compressForDecompression() throws IOException;

  /** Sets the compressed data {@link #decompress()} reads. */
  abstract void setCompressed(byte[][] compressed);

  /** The output of the last {@link #decompress()}. */
  abstract byte[] lastOutput();

  /** Returns pooled resources. */
  abstract void close();

  private void checkOutput(String what) {
    if (!Arrays.equals(data, lastOutput())) {
      throw new IllegalStateException("Check failed for " + algorithm + " "
        + codec.getClass().getName() + " " + input.getInputClass() + ": " + what);
    }
  }

  /** HFile data block compression and decompression. */
  static final class HFileBlockPath extends HBasePath {
    private static final int HEADER_SIZE = HConstants.HFILEBLOCK_HEADER_SIZE;
    private final byte[] withHeader;
    private final HFileBlockDefaultEncodingContext encodingContext;
    private final HFileBlockDefaultDecodingContext decodingContext;
    private final ByteBuff outBuff;
    private ByteBuff inBuff;
    private int compressedSize;

    HFileBlockPath(Compression.Algorithm algorithm, Configuration conf, CompressionCodec codec,
      Inputs.Input input) {
      super(algorithm, conf, codec, input);
      // The block writer passes the block with room for the header in front of it
      withHeader = new byte[HEADER_SIZE + data.length];
      System.arraycopy(data, 0, withHeader, HEADER_SIZE, data.length);
      HFileContext context =
        new HFileContextBuilder(Inputs.blockLayoutContext()).withCompression(algorithm)
          .withDecompressionContext(algorithm.getHFileDecompressionContextForConfiguration(conf))
          .build();
      encodingContext = new HFileBlockDefaultEncodingContext(conf, DataBlockEncoding.NONE,
        HConstants.HFILEBLOCK_DUMMY_HEADER, context);
      decodingContext = new HFileBlockDefaultDecodingContext(conf, context);
      outBuff = new SingleByteBuff(ByteBuffer.allocateDirect(data.length));
    }

    @Override
    public int compress() throws IOException {
      return encodingContext.compressAndEncrypt(withHeader, 0, withHeader.length).getLength()
        - HEADER_SIZE;
    }

    @Override
    byte[][] compressForDecompression() throws IOException {
      Bytes b = encodingContext.compressAndEncrypt(withHeader, 0, withHeader.length);
      return new byte[][] {
        Arrays.copyOfRange(b.get(), b.getOffset() + HEADER_SIZE, b.getOffset() + b.getLength()) };
    }

    @Override
    void setCompressed(byte[][] compressed) {
      byte[] c = compressed[0];
      ByteBuffer bb = ByteBuffer.allocateDirect(c.length);
      bb.put(c);
      bb.flip();
      inBuff = new SingleByteBuff(bb);
      compressedSize = c.length;
    }

    @Override
    public int decompress() throws IOException {
      inBuff.position(0).limit(compressedSize);
      outBuff.position(0).limit(data.length);
      decodingContext.prepareDecoding(compressedSize, data.length, outBuff, inBuff);
      return data.length;
    }

    @Override
    byte[] lastOutput() {
      byte[] out = new byte[data.length];
      ByteBuffer bb = outBuff.nioByteBuffers()[0].duplicate();
      bb.position(0).limit(data.length);
      bb.get(out);
      return out;
    }

    @Override
    void close() {
      encodingContext.close();
    }
  }

  /** WAL value compression: one stream for many values, flushed after each value. */
  static final class WalValuePath extends HBasePath {
    private final int[] bounds;
    private final Compressor compressor;
    private final ByteArrayOutputStream lowerOut = new ByteArrayOutputStream();
    private final OutputStream compressedOut;
    private final Decompressor decompressor;
    private final SegmentInputStream lowerIn = new SegmentInputStream();
    private InputStream compressedIn;
    private final byte[] output;
    private byte[][] segments;

    WalValuePath(Compression.Algorithm algorithm, Configuration conf, CompressionCodec codec,
      Inputs.Input input) {
      super(algorithm, conf, codec, input);
      bounds = input.getBoundaries();
      output = new byte[data.length];
      try {
        compressor = algorithm.getCompressor();
        compressedOut = algorithm.createCompressionStream(lowerOut, compressor, WAL_IO_BUFFER_SIZE);
        decompressor = algorithm.getDecompressor();
        compressedIn =
          algorithm.createDecompressionStream(lowerIn, decompressor, WAL_IO_BUFFER_SIZE);
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public int compress() throws IOException {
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
    byte[][] compressForDecompression() throws IOException {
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
    void setCompressed(byte[][] compressed) {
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
    public int decompress() throws IOException {
      for (int i = 0; i < segments.length; i++) {
        lowerIn.reset(segments[i]);
        IOUtils.readFully(compressedIn, output, bounds[i], bounds[i + 1] - bounds[i]);
        // A value larger than the codec's buffer leaves a 4 byte zero length behind
        if (lowerIn.available() == 4) {
          IOUtils.skipFully(lowerIn, 4);
        }
      }
      return data.length;
    }

    @Override
    byte[] lastOutput() {
      return output;
    }

    @Override
    void close() {
      algorithm.returnCompressor(compressor);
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
    private final int[] bounds;
    private final ByteArrayOutputStream blockOut;
    private byte[] compressed;
    private byte[] output;

    CellBlockPath(Compression.Algorithm algorithm, Configuration conf, CompressionCodec codec,
      Inputs.Input input) {
      super(algorithm, conf, codec, input);
      bounds = input.getBoundaries();
      blockOut = new ByteArrayOutputStream(data.length * 2);
    }

    @Override
    public int compress() throws IOException {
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
    byte[][] compressForDecompression() throws IOException {
      compress();
      return new byte[][] { blockOut.toByteArray() };
    }

    @Override
    void setCompressed(byte[][] c) {
      compressed = c[0];
    }

    @Override
    public int decompress() throws IOException {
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
