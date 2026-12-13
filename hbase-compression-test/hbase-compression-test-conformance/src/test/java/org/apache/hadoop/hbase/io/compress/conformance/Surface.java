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
package org.apache.hadoop.hbase.io.compress.conformance;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.ExtendedCell;
import org.apache.hadoop.hbase.ExtendedCellScanner;
import org.apache.hadoop.hbase.HConstants;
import org.apache.hadoop.hbase.KeyValue;
import org.apache.hadoop.hbase.PrivateCellUtil;
import org.apache.hadoop.hbase.codec.KeyValueCodec;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.encoding.DataBlockEncoding;
import org.apache.hadoop.hbase.io.encoding.HFileBlockDefaultDecodingContext;
import org.apache.hadoop.hbase.io.encoding.HFileBlockDefaultEncodingContext;
import org.apache.hadoop.hbase.io.hfile.HFileContext;
import org.apache.hadoop.hbase.io.hfile.HFileContextBuilder;
import org.apache.hadoop.hbase.ipc.CellBlockAccess;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.nio.MultiByteBuff;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.hadoop.hbase.regionserver.wal.WalValueCompressionAccess;
import org.apache.hadoop.hbase.util.Bytes;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;

/**
 * The ways HBase uses a codec, each implemented through the classes HBase itself uses. Every
 * surface compresses an item with a writer codec and decompresses the result with a reader codec.
 * <p>
 * The codec stream surfaces create compressors and decompressors directly from the codec. The other
 * surfaces go through {@link Compression.Algorithm} or the RPC cell block builder, which take them
 * from pools, so the algorithm is reloaded with the writer's or the reader's codec class before
 * each pass. That is only safe while nothing else in the JVM uses the algorithm, which holds in
 * these tests.
 */
public enum Surface {

  /** The codec's streams, as created by the codec, with one write of the whole item. */
  STREAM("codec stream, one write, default buffer", 0, 0, false, false) {
    @Override
    byte[][] compress(Pass pass, Corpus.Item item) throws IOException {
      return new byte[][] { streamCompress(pass, item.getData(), null) };
    }

    @Override
    byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException {
      return streamDecompress(pass, compressed[0], item.length(), null);
    }
  },

  /**
   * The codec's streams with writes and reads of 1 to 8191 bytes, which exercise how the block
   * stream gathers input and how the decompressor hands out output.
   */
  STREAM_PIECEWISE("codec stream, writes and reads of 1 to 8191 bytes", 0, 0, false, false) {
    @Override
    byte[][] compress(Pass pass, Corpus.Item item) throws IOException {
      return new byte[][] { streamCompress(pass, item.getData(), PIECES) };
    }

    @Override
    byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException {
      return streamDecompress(pass, compressed[0], item.length(), PIECES);
    }
  },

  /** The codec's streams with a non-default buffer size, 64 KiB, on both sides. */
  STREAM_BUFFER_64K("codec stream, buffer 64 KiB on both sides", Corpus.SMALL_BUFFER,
    Corpus.SMALL_BUFFER, false, false) {
    @Override
    byte[][] compress(Pass pass, Corpus.Item item) throws IOException {
      return STREAM.compress(pass, item);
    }

    @Override
    byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException {
      return STREAM.decompress(pass, item, compressed);
    }
  },

  /** Written with a 64 KiB buffer, read with the default buffer of 256 KiB. */
  STREAM_W64K_R256K("codec stream, writer buffer 64 KiB, reader buffer 256 KiB",
    Corpus.SMALL_BUFFER, Corpus.DEFAULT_BUFFER, false, false) {
    @Override
    byte[][] compress(Pass pass, Corpus.Item item) throws IOException {
      return STREAM.compress(pass, item);
    }

    @Override
    byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException {
      return STREAM.decompress(pass, item, compressed);
    }
  },

  /** Written with the default buffer of 256 KiB, read with a 64 KiB buffer. */
  STREAM_W256K_R64K("codec stream, writer buffer 256 KiB, reader buffer 64 KiB",
    Corpus.DEFAULT_BUFFER, Corpus.SMALL_BUFFER, false, false) {
    @Override
    byte[][] compress(Pass pass, Corpus.Item item) throws IOException {
      return STREAM.compress(pass, item);
    }

    @Override
    byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException {
      return STREAM.decompress(pass, item, compressed);
    }
  },

  /**
   * HFile blocks, through the encoding and decoding contexts the HFile block writer and reader use,
   * with ByteBuff decompression turned off, so the reader decompresses through the algorithm's
   * decompression stream.
   */
  HFILE_BLOCK("HFile block contexts, stream decompression", 0, 0, true, false) {
    @Override
    byte[][] compress(Pass pass, Corpus.Item item) throws IOException {
      return new byte[][] { hfileCompress(pass, item.getData()) };
    }

    @Override
    byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException {
      ByteBuff in = new SingleByteBuff(ByteBuffer.wrap(compressed[0]));
      ByteBuff out = new SingleByteBuff(ByteBuffer.allocate(item.length()));
      if (pass.byteBuffPathTaken(out, in)) {
        throw new IllegalStateException("ByteBuff decompression is on for the stream surface");
      }
      return hfileDecompress(pass, item.length(), compressed[0].length, out, in);
    }
  },

  /**
   * HFile blocks read with the codec's ByteBuff decompression, in direct buffers, as the region
   * server reads blocks into its buffer pool.
   */
  HFILE_BLOCK_BYTEBUFF("HFile block contexts, ByteBuff decompression, direct buffers", 0, 0, true,
    true) {
    @Override
    byte[][] compress(Pass pass, Corpus.Item item) throws IOException {
      return HFILE_BLOCK.compress(pass, item);
    }

    @Override
    byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException {
      ByteBuffer bb = ByteBuffer.allocateDirect(compressed[0].length);
      bb.put(compressed[0]).flip();
      ByteBuff in = new SingleByteBuff(bb);
      ByteBuff out = new SingleByteBuff(ByteBuffer.allocateDirect(item.length()));
      return hfileDecompress(pass, item.length(), compressed[0].length, out, in);
    }

    @Override
    boolean appliesToReader(Pass pass, Corpus.Item probe) {
      ByteBuff in = new SingleByteBuff(ByteBuffer.allocateDirect(16));
      ByteBuff out = new SingleByteBuff(ByteBuffer.allocateDirect(16));
      return pass.byteBuffPathTaken(out, in);
    }
  },

  /**
   * HFile blocks read with the codec's ByteBuff decompression, with the compressed block and the
   * output each split over several direct buffers, as a block larger than one buffer of the region
   * server's pool is.
   */
  HFILE_BLOCK_BYTEBUFF_MULTI("HFile block contexts, ByteBuff decompression, split direct buffers",
    0, 0, true, true) {
    @Override
    byte[][] compress(Pass pass, Corpus.Item item) throws IOException {
      return HFILE_BLOCK.compress(pass, item);
    }

    @Override
    byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException {
      ByteBuff in = split(compressed[0], new int[] { 2, 4099, 65536 });
      ByteBuff out = split(new byte[item.length()], new int[] { 65536, 131072 + 3 });
      return hfileDecompress(pass, item.length(), compressed[0].length, out, in);
    }

    @Override
    boolean appliesToReader(Pass pass, Corpus.Item probe) {
      ByteBuff in = split(new byte[16], new int[] { 2 });
      ByteBuff out = split(new byte[16], new int[] { 8 });
      return pass.byteBuffPathTaken(out, in);
    }
  },

  /**
   * WAL value compression, through the value compressor of the WAL compression context: one long
   * lived compression stream flushed after every value, and one long lived decompression stream
   * given each value's compressed bytes in turn.
   */
  WAL_VALUE("WAL value compression", 0, 0, true, false) {
    @Override
    byte[][] compress(Pass pass, Corpus.Item item) throws IOException {
      return WalValueCompressionAccess.compress(pass.algorithm(), item.getData(),
        item.getRecords());
    }

    @Override
    byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException {
      return WalValueCompressionAccess.decompress(pass.algorithm(), compressed, item.getRecords());
    }
  },

  /**
   * RPC cell blocks, through the cell block builder, with KeyValueCodec. The item's records become
   * the values of the cells.
   */
  RPC_CELL_BLOCK("RPC cell block builder", 0, 0, true, false) {
    @Override
    byte[][] compress(Pass pass, Corpus.Item item) throws IOException {
      ByteBuffer bb = CellBlockAccess.build(pass.conf(), new KeyValueCodec(), pass.codec(),
        PrivateCellUtil.createExtendedCellScanner(cells(item).iterator()));
      byte[] b = new byte[bb.remaining()];
      bb.get(b);
      return new byte[][] { b };
    }

    @Override
    byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException {
      ExtendedCellScanner scanner =
        CellBlockAccess.read(pass.conf(), new KeyValueCodec(), pass.codec(), compressed[0]);
      List<ExtendedCell> expected = cells(item);
      ByteArrayOutputStream values = new ByteArrayOutputStream(item.length());
      int i = 0;
      while (scanner.advance()) {
        ExtendedCell cell = scanner.current();
        if (i >= expected.size()) {
          throw new IOException("More cells than were written");
        }
        ExtendedCell want = expected.get(i++);
        if (!PrivateCellUtil.equalsIgnoreMvccVersion(want, cell)) {
          throw new IOException("Cell " + (i - 1) + " differs in its key");
        }
        values.write(cell.getValueArray(), cell.getValueOffset(), cell.getValueLength());
      }
      if (i != expected.size()) {
        throw new IOException("Read " + i + " cells, " + expected.size() + " were written");
      }
      return values.toByteArray();
    }

    @Override
    boolean appliesToItem(Corpus.Item item) {
      // No cells, no cell block
      return item.length() > 0;
    }
  };

  /** Write and read sizes for the piecewise stream surface. */
  static final int[] PIECES = { 1, 7, 100, 4093, 8191, 3, 517, 2, 4096 };

  private final String description;
  private final int writerBufferSize;
  private final int readerBufferSize;
  private final boolean algorithmPath;
  private final boolean byteBuff;

  Surface(String description, int writerBufferSize, int readerBufferSize, boolean algorithmPath,
    boolean byteBuff) {
    this.description = description;
    this.writerBufferSize = writerBufferSize;
    this.readerBufferSize = readerBufferSize;
    this.algorithmPath = algorithmPath;
    this.byteBuff = byteBuff;
  }

  public String getDescription() {
    return description;
  }

  /** The writer's codec buffer size, or 0 for the default. */
  int getWriterBufferSize() {
    return writerBufferSize;
  }

  /** The reader's codec buffer size, or 0 for the default. */
  int getReaderBufferSize() {
    return readerBufferSize;
  }

  /**
   * Whether the surface takes compressors from the pools of {@code Compression.Algorithm} or the
   * cell block builder, rather than creating them from the codec.
   */
  boolean isAlgorithmPath() {
    return algorithmPath;
  }

  boolean allowsByteBuffDecompression() {
    return byteBuff;
  }

  /** Whether the surface applies to the algorithm. */
  boolean appliesTo(Algo algo) {
    if (writerBufferSize > 0 || readerBufferSize > 0 || byteBuff) {
      return algo.isBlockFramed();
    }
    return true;
  }

  /** Whether the surface applies to the item. */
  boolean appliesToItem(Corpus.Item item) {
    return true;
  }

  /**
   * Whether the surface applies to the reader of the pass, for surfaces that need a capability some
   * readers lack. The pass is open for reading.
   */
  boolean appliesToReader(Pass pass, Corpus.Item probe) {
    return true;
  }

  /** Compresses the item with the codec of the pass, which is open for writing. */
  abstract byte[][] compress(Pass pass, Corpus.Item item) throws IOException;

  /** Decompresses an item with the codec of the pass, which is open for reading. */
  abstract byte[] decompress(Pass pass, Corpus.Item item, byte[][] compressed) throws IOException;

  /**
   * One codec, configured for one surface and one side, writing or reading. For the surfaces that
   * go through {@code Compression.Algorithm}, opening the pass reloads the algorithm with the
   * codec.
   */
  static final class Pass implements AutoCloseable {
    private final Algo algo;
    private final Configuration conf;
    private final CompressionCodec codec;

    Pass(CodecSpec spec, Surface surface, boolean writing) {
      this.algo = spec.getAlgo();
      this.conf = spec.conf(surface, writing);
      if (surface.isAlgorithmPath()) {
        this.codec = algo.getAlgorithm().reload(conf);
        if (!codec.getClass().getName().equals(spec.getClassName())) {
          throw new IllegalStateException(
            "Reloaded " + codec.getClass().getName() + " for " + spec.getClassName());
        }
      } else {
        this.codec = spec.newCodec(conf);
      }
    }

    Compression.Algorithm algorithm() {
      return algo.getAlgorithm();
    }

    Configuration conf() {
      return conf;
    }

    CompressionCodec codec() {
      return codec;
    }

    /** Whether HFile block decoding would take the ByteBuff path for these buffers. */
    boolean byteBuffPathTaken(ByteBuff out, ByteBuff in) {
      Compression.Algorithm a = algorithm();
      if (!a.supportsByteBuffDecompression()) {
        return false;
      }
      ByteBuffDecompressor d = a.getByteBuffDecompressor();
      try {
        d.reinit(a.getHFileDecompressionContextForConfiguration(conf));
        return d.canDecompress(out, in);
      } finally {
        a.returnByteBuffDecompressor(d);
      }
    }

    @Override
    public void close() {
    }
  }

  // Helpers

  static byte[] streamCompress(Pass pass, byte[] data, int[] pieces) throws IOException {
    CompressionCodec codec = pass.codec();
    Compressor compressor = codec.createCompressor();
    ByteArrayOutputStream baos = new ByteArrayOutputStream(data.length / 2 + 64);
    try {
      try (CompressionOutputStream out = codec.createOutputStream(baos, compressor)) {
        if (pieces == null) {
          out.write(data, 0, data.length);
        } else {
          int off = 0;
          for (int i = 0; off < data.length; i++) {
            int n = Math.min(pieces[i % pieces.length], data.length - off);
            if (n == 1) {
              out.write(data[off] & 0xff);
            } else {
              out.write(data, off, n);
            }
            off += n;
          }
        }
      }
    } finally {
      end(compressor);
    }
    return baos.toByteArray();
  }

  static byte[] streamDecompress(Pass pass, byte[] compressed, int length, int[] pieces)
    throws IOException {
    CompressionCodec codec = pass.codec();
    Decompressor decompressor = codec.createDecompressor();
    byte[] out = new byte[length];
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(compressed), decompressor)) {
      int off = 0;
      for (int i = 0; off < length; i++) {
        int want =
          pieces == null ? length - off : Math.min(pieces[i % pieces.length], length - off);
        int n;
        if (want == 1 && pieces != null) {
          int b = in.read();
          n = b < 0 ? -1 : 1;
          if (b >= 0) {
            out[off] = (byte) b;
          }
        } else {
          n = in.read(out, off, want);
        }
        if (n < 0) {
          throw new IOException("Stream ended after " + off + " of " + length + " bytes");
        }
        off += n;
      }
      int extra = in.read();
      if (extra >= 0) {
        throw new IOException("Stream continues after " + length + " bytes");
      }
    } finally {
      end(decompressor);
    }
    return out;
  }

  /**
   * Releases a compressor or decompressor created for one pass. In pure Java mode Hadoop's bzip2
   * codec hands out placeholder compressors and decompressors that support no operation, end()
   * included, and are not used by its streams; they hold nothing to release.
   */
  private static void end(Object c) {
    try {
      if (c instanceof Compressor) {
        ((Compressor) c).end();
      } else if (c instanceof Decompressor) {
        ((Decompressor) c).end();
      }
    } catch (UnsupportedOperationException e) {
      // A placeholder, see above
    }
  }

  private static HFileContext hfileContext(Pass pass) {
    return new HFileContextBuilder().withCompression(pass.algorithm()).withDecompressionContext(
      pass.algorithm().getHFileDecompressionContextForConfiguration(pass.conf())).build();
  }

  static byte[] hfileCompress(Pass pass, byte[] data) throws IOException {
    // The block writer passes the block with room for the header in front of it
    int header = HConstants.HFILEBLOCK_HEADER_SIZE;
    byte[] withHeader = new byte[header + data.length];
    System.arraycopy(data, 0, withHeader, header, data.length);
    HFileBlockDefaultEncodingContext context = new HFileBlockDefaultEncodingContext(pass.conf(),
      DataBlockEncoding.NONE, HConstants.HFILEBLOCK_DUMMY_HEADER, hfileContext(pass));
    try {
      Bytes b = context.compressAndEncrypt(withHeader, 0, withHeader.length);
      return Arrays.copyOfRange(b.get(), b.getOffset() + header, b.getOffset() + b.getLength());
    } finally {
      context.close();
    }
  }

  static byte[] hfileDecompress(Pass pass, int length, int compressedLength, ByteBuff out,
    ByteBuff in) throws IOException {
    HFileBlockDefaultDecodingContext context =
      new HFileBlockDefaultDecodingContext(pass.conf(), hfileContext(pass));
    in.position(0).limit(compressedLength);
    out.position(0).limit(length);
    context.prepareDecoding(compressedLength, length, out, in);
    byte[] result = new byte[length];
    out.position(0).limit(length);
    out.get(result, 0, length);
    return result;
  }

  /**
   * The bytes split over direct buffers at the given offsets, where they fall inside, or in two
   * halves if none does.
   */
  static ByteBuff split(byte[] data, int[] cuts) {
    List<Integer> at = new ArrayList<>();
    for (int cut : cuts) {
      if (cut > 0 && cut < data.length) {
        at.add(cut);
      }
    }
    if (at.isEmpty() && data.length >= 2) {
      at.add(data.length / 2);
    }
    List<ByteBuffer> parts = new ArrayList<>();
    int start = 0;
    for (int cut : at) {
      parts.add(direct(data, start, cut));
      start = cut;
    }
    parts.add(direct(data, start, data.length));
    return new MultiByteBuff(parts.toArray(new ByteBuffer[0]));
  }

  private static ByteBuffer direct(byte[] data, int from, int to) {
    ByteBuffer bb = ByteBuffer.allocateDirect(to - from);
    bb.put(data, from, to - from).flip();
    return bb;
  }

  /** The cells an item becomes on the RPC surface: one per record, the record as the value. */
  static List<ExtendedCell> cells(Corpus.Item item) {
    int[] r = item.getRecords();
    byte[] data = item.getData();
    List<ExtendedCell> cells = new ArrayList<>(r.length - 1);
    byte[] family = Bytes.toBytes("f");
    byte[] qualifier = Bytes.toBytes("q");
    for (int i = 0; i < r.length - 1; i++) {
      byte[] row = Bytes.toBytes(String.format(java.util.Locale.ROOT, "row%08d", i));
      cells.add(new KeyValue(row, family, qualifier, 1_765_500_000_000L, KeyValue.Type.Put,
        Arrays.copyOfRange(data, r[i], r[i + 1])));
    }
    return cells;
  }

  /** Reads all of a stream. */
  static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[65536];
    int n;
    while ((n = in.read(buf)) >= 0) {
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }
}
