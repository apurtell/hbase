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
package org.apache.hadoop.hbase.io.compress.pure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.Random;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks that the aircompressor sources maintained in HBase, in
 * {@code org.apache.hadoop.hbase.io.compress.pure.lib}, behave the same as the upstream
 * aircompressor library they were derived from.
 * <p>
 * Every input is compressed by both implementations and each implementation decompresses the output
 * of the other. The decompressed data must equal the input. While the HBase copy of a compressor is
 * unchanged from upstream, the compressed bytes must also be identical; that is checked with
 * {@link #COMPRESSED_BYTES_IDENTICAL}. When later work changes how a compressor chooses its output,
 * the identity check for that algorithm is expected to be relaxed, and the cross decompression
 * checks continue to apply.
 * <p>
 * Inputs are generated deterministically from fixed seeds.
 * <p>
 * The upstream library runs only on little-endian platforms, so this comparison is skipped
 * elsewhere. The HBase copy has no such restriction, and its other tests run on every platform.
 */
@Tag(MediumTests.TAG)
public class TestAircompressorUpstreamEquivalence {

  /** Whether compressed output must be byte-for-byte identical to upstream. */
  private static final boolean COMPRESSED_BYTES_IDENTICAL = true;

  private static final long SEED = 0x48426173654c6962L;

  @BeforeAll
  public static void requireLittleEndian() {
    assumeTrue(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN,
      "The upstream aircompressor library requires a little-endian platform");
  }

  private static final int[] BLOCK_SIZES = { 0, 1, 2, 3, 4, 7, 8, 15, 16, 17, 31, 32, 33, 100, 1000,
    4095, 4096, 4097, 65535, 65536, 65537, 131072 + 7, 262144, (1 << 20) + 13 };

  private static final int[] STREAM_SIZES = { 0, 1, 17, 1000, 65537, 900_000, (1 << 20) + 13 };

  /** Offsets used to place input and output inside larger arrays. */
  private static final int INPUT_OFFSET = 3;
  private static final int OUTPUT_OFFSET = 5;

  enum DataKind {
    RANDOM,
    ZEROS,
    REPEATING,
    TEXT,
    RECORDS
  }

  private static final String[] WORDS = { "the", "quick", "brown", "fox", "jumps", "over", "lazy",
    "dog", "region", "server", "table", "family", "qualifier", "timestamp", "value", "row", "cell",
    "block", "index", "bloom", "compaction", "flush", "memstore", "write", "ahead", "log" };

  static byte[] generate(DataKind kind, int size, long seed) {
    Random rand = new Random(seed);
    byte[] data = new byte[size];
    switch (kind) {
      case RANDOM:
        rand.nextBytes(data);
        break;
      case ZEROS:
        break;
      case REPEATING: {
        byte[] pattern = new byte[1 + rand.nextInt(64)];
        rand.nextBytes(pattern);
        for (int i = 0; i < size; i++) {
          data[i] = pattern[i % pattern.length];
        }
        break;
      }
      case TEXT: {
        int pos = 0;
        while (pos < size) {
          byte[] word = (WORDS[rand.nextInt(WORDS.length)] + (rand.nextInt(8) == 0 ? ".\n" : " "))
            .getBytes(StandardCharsets.US_ASCII);
          int n = Math.min(word.length, size - pos);
          System.arraycopy(word, 0, data, pos, n);
          pos += n;
        }
        break;
      }
      case RECORDS: {
        // Loosely shaped like serialized cells: a growing row key with a shared prefix, a family,
        // a qualifier, a timestamp close to the previous one, and a short value.
        ByteBuffer buf = ByteBuffer.wrap(data);
        long ts = 1700000000000L;
        long row = 0;
        while (buf.hasRemaining()) {
          row += 1 + rand.nextInt(3);
          ts += rand.nextInt(1000);
          byte[] key = String.format("user%012d/cf:q%02d", row, rand.nextInt(20))
            .getBytes(StandardCharsets.US_ASCII);
          byte[] value = new byte[rand.nextInt(48)];
          for (int i = 0; i < value.length; i++) {
            value[i] = (byte) ('a' + rand.nextInt(6));
          }
          putSome(buf, ByteBuffer.allocate(4).putInt(key.length).array());
          putSome(buf, key);
          putSome(buf, ByteBuffer.allocate(8).putLong(ts).array());
          putSome(buf, ByteBuffer.allocate(4).putInt(value.length).array());
          putSome(buf, value);
        }
        break;
      }
      default:
        throw new AssertionError(kind);
    }
    return data;
  }

  private static void putSome(ByteBuffer buf, byte[] b) {
    buf.put(b, 0, Math.min(b.length, buf.remaining()));
  }

  /** A block codec seen through the methods common to the upstream and HBase interfaces. */
  interface BlockCodec {
    int maxCompressedLength(int uncompressedSize);

    int compress(byte[] in, int inOff, int inLen, byte[] out, int outOff, int maxOut);

    void compress(ByteBuffer in, ByteBuffer out);

    int decompress(byte[] in, int inOff, int inLen, byte[] out, int outOff, int maxOut)
      throws Exception;

    void decompress(ByteBuffer in, ByteBuffer out) throws Exception;
  }

  private static BlockCodec hbase(org.apache.hadoop.hbase.io.compress.pure.lib.Compressor c,
    org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor d) {
    return new BlockCodec() {
      @Override
      public int maxCompressedLength(int n) {
        return c.maxCompressedLength(n);
      }

      @Override
      public int compress(byte[] in, int inOff, int inLen, byte[] out, int outOff, int maxOut) {
        return c.compress(in, inOff, inLen, out, outOff, maxOut);
      }

      @Override
      public void compress(ByteBuffer in, ByteBuffer out) {
        c.compress(in, out);
      }

      @Override
      public int decompress(byte[] in, int inOff, int inLen, byte[] out, int outOff, int maxOut) {
        return d.decompress(in, inOff, inLen, out, outOff, maxOut);
      }

      @Override
      public void decompress(ByteBuffer in, ByteBuffer out) {
        d.decompress(in, out);
      }
    };
  }

  private static BlockCodec upstream(io.airlift.compress.Compressor c,
    io.airlift.compress.Decompressor d) {
    return new BlockCodec() {
      @Override
      public int maxCompressedLength(int n) {
        return c.maxCompressedLength(n);
      }

      @Override
      public int compress(byte[] in, int inOff, int inLen, byte[] out, int outOff, int maxOut) {
        return c.compress(in, inOff, inLen, out, outOff, maxOut);
      }

      @Override
      public void compress(ByteBuffer in, ByteBuffer out) {
        c.compress(in, out);
      }

      @Override
      public int decompress(byte[] in, int inOff, int inLen, byte[] out, int outOff, int maxOut) {
        return d.decompress(in, inOff, inLen, out, outOff, maxOut);
      }

      @Override
      public void decompress(ByteBuffer in, ByteBuffer out) {
        d.decompress(in, out);
      }
    };
  }

  /** The result of an operation: either output bytes or the exception it threw. */
  static final class Outcome {
    final byte[] bytes;
    final String failure;

    private Outcome(byte[] bytes, String failure) {
      this.bytes = bytes;
      this.failure = failure;
    }

    static Outcome of(byte[] bytes) {
      return new Outcome(bytes, null);
    }

    static Outcome of(Throwable t) {
      return new Outcome(null, t.getClass().getSimpleName() + ": " + t.getMessage());
    }

    boolean ok() {
      return failure == null;
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Outcome)) {
        return false;
      }
      Outcome other = (Outcome) o;
      return Arrays.equals(bytes, other.bytes) && Objects.equals(failure, other.failure);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(bytes) + Objects.hashCode(failure);
    }

    @Override
    public String toString() {
      return ok() ? "bytes[" + bytes.length + "]" : failure;
    }
  }

  interface Op {
    byte[] run() throws Exception;
  }

  static Outcome attempt(Op op) {
    try {
      return Outcome.of(op.run());
    } catch (Exception | AssertionError e) {
      return Outcome.of(e);
    }
  }

  static Outcome compressArray(BlockCodec codec, byte[] data) {
    return attempt(() -> {
      byte[] in = new byte[data.length + INPUT_OFFSET + 2];
      System.arraycopy(data, 0, in, INPUT_OFFSET, data.length);
      int max = codec.maxCompressedLength(data.length);
      byte[] out = new byte[max + OUTPUT_OFFSET + 2];
      int n = codec.compress(in, INPUT_OFFSET, data.length, out, OUTPUT_OFFSET, max);
      return Arrays.copyOfRange(out, OUTPUT_OFFSET, OUTPUT_OFFSET + n);
    });
  }

  static Outcome decompressArray(BlockCodec codec, byte[] compressed, int originalLength) {
    return attempt(() -> {
      byte[] in = new byte[compressed.length + INPUT_OFFSET + 2];
      System.arraycopy(compressed, 0, in, INPUT_OFFSET, compressed.length);
      byte[] out = new byte[originalLength + OUTPUT_OFFSET];
      int n =
        codec.decompress(in, INPUT_OFFSET, compressed.length, out, OUTPUT_OFFSET, originalLength);
      return Arrays.copyOfRange(out, OUTPUT_OFFSET, OUTPUT_OFFSET + n);
    });
  }

  static ByteBuffer allocate(int size, boolean direct) {
    return direct ? ByteBuffer.allocateDirect(size) : ByteBuffer.allocate(size);
  }

  static byte[] remaining(ByteBuffer buf) {
    byte[] b = new byte[buf.remaining()];
    buf.get(b);
    return b;
  }

  static Outcome compressBuffer(BlockCodec codec, byte[] data, boolean direct) {
    return attempt(() -> {
      ByteBuffer in = allocate(data.length + INPUT_OFFSET, direct);
      in.position(INPUT_OFFSET);
      in.put(data);
      in.position(INPUT_OFFSET);
      ByteBuffer out = allocate(codec.maxCompressedLength(data.length) + OUTPUT_OFFSET, direct);
      out.position(OUTPUT_OFFSET);
      codec.compress(in, out);
      assertEquals(in.limit(), in.position(), "input not fully consumed");
      out.limit(out.position());
      out.position(OUTPUT_OFFSET);
      return remaining(out);
    });
  }

  static Outcome decompressBuffer(BlockCodec codec, byte[] compressed, int originalLength,
    boolean direct) {
    return attempt(() -> {
      ByteBuffer in = allocate(compressed.length + INPUT_OFFSET, direct);
      in.position(INPUT_OFFSET);
      in.put(compressed);
      in.position(INPUT_OFFSET);
      ByteBuffer out = allocate(originalLength + OUTPUT_OFFSET, direct);
      out.position(OUTPUT_OFFSET);
      codec.decompress(in, out);
      out.limit(out.position());
      out.position(OUTPUT_OFFSET);
      return remaining(out);
    });
  }

  private void checkBlockCodec(String name, BlockCodec hbase, BlockCodec upstream) {
    int cases = 0;
    for (DataKind kind : DataKind.values()) {
      for (int size : BLOCK_SIZES) {
        byte[] data = generate(kind, size, SEED + 31L * size + kind.ordinal());
        String what = name + " " + kind + " size=" + size;
        assertEquals(upstream.maxCompressedLength(size), hbase.maxCompressedLength(size),
          what + " maxCompressedLength");

        // byte[] API
        Outcome h = compressArray(hbase, data);
        Outcome u = compressArray(upstream, data);
        checkCompressed(what + " array", data, h, u);
        if (h.ok() && u.ok()) {
          assertEquals(Outcome.of(data), decompressArray(upstream, h.bytes, size),
            what + " upstream decompressing HBase output");
          assertEquals(Outcome.of(data), decompressArray(hbase, u.bytes, size),
            what + " HBase decompressing upstream output");
          assertEquals(Outcome.of(data), decompressArray(hbase, h.bytes, size),
            what + " HBase round trip");
        }

        // ByteBuffer API, heap and direct
        for (boolean direct : new boolean[] { false, true }) {
          String bwhat = what + (direct ? " direct" : " heap") + " buffer";
          Outcome hb = compressBuffer(hbase, data, direct);
          Outcome ub = compressBuffer(upstream, data, direct);
          checkCompressed(bwhat, data, hb, ub);
          if (hb.ok() && ub.ok()) {
            assertEquals(Outcome.of(data), decompressBuffer(upstream, hb.bytes, size, direct),
              bwhat + " upstream decompressing HBase output");
            assertEquals(Outcome.of(data), decompressBuffer(hbase, ub.bytes, size, direct),
              bwhat + " HBase decompressing upstream output");
          }
        }
        cases++;
      }
    }
    assertEquals(DataKind.values().length * BLOCK_SIZES.length, cases);
  }

  private static void checkCompressed(String what, byte[] data, Outcome hbase, Outcome upstream) {
    if (COMPRESSED_BYTES_IDENTICAL || !hbase.ok() || !upstream.ok()) {
      assertEquals(upstream, hbase, what + " compressed output");
    }
  }

  @Test
  public void testLz4() {
    checkBlockCodec("lz4",
      hbase(new org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor(),
        new org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor()),
      upstream(new io.airlift.compress.lz4.Lz4Compressor(),
        new io.airlift.compress.lz4.Lz4Decompressor()));
  }

  @Test
  public void testLzo() {
    checkBlockCodec("lzo",
      hbase(new org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoCompressor(),
        new org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoDecompressor()),
      upstream(new io.airlift.compress.lzo.LzoCompressor(),
        new io.airlift.compress.lzo.LzoDecompressor()));
  }

  @Test
  public void testSnappy() {
    checkBlockCodec("snappy",
      hbase(new org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor(),
        new org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor()),
      upstream(new io.airlift.compress.snappy.SnappyCompressor(),
        new io.airlift.compress.snappy.SnappyDecompressor()));
  }

  @Test
  public void testZstd() {
    checkBlockCodec("zstd",
      hbase(new org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor(),
        new org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor()),
      upstream(new io.airlift.compress.zstd.ZstdCompressor(),
        new io.airlift.compress.zstd.ZstdDecompressor()));
  }

  /** Stream factories for one format, seen through plain java.io types. */
  interface StreamFactory {
    OutputStream output(OutputStream out) throws IOException;

    InputStream input(InputStream in) throws IOException;
  }

  /**
   * Writes data through a compressing stream in deterministic chunks of varying size, including
   * single byte writes.
   */
  static byte[] writeStream(StreamFactory factory, byte[] data, long seed) throws IOException {
    Random rand = new Random(seed);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (OutputStream out = factory.output(bytes)) {
      int pos = 0;
      while (pos < data.length) {
        if (rand.nextInt(16) == 0) {
          out.write(data[pos++]);
          continue;
        }
        int n = Math.min(data.length - pos, 1 + rand.nextInt(70000));
        out.write(data, pos, n);
        pos += n;
      }
    }
    return bytes.toByteArray();
  }

  /** Reads a decompressing stream to its end in deterministic chunks of varying size. */
  static byte[] readStream(StreamFactory factory, byte[] compressed, long seed) throws IOException {
    Random rand = new Random(seed);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (InputStream in = factory.input(new ByteArrayInputStream(compressed))) {
      byte[] buf = new byte[70000];
      while (true) {
        if (rand.nextInt(16) == 0) {
          int b = in.read();
          if (b < 0) {
            break;
          }
          bytes.write(b);
          continue;
        }
        int n = in.read(buf, 0, 1 + rand.nextInt(buf.length - 1));
        if (n < 0) {
          break;
        }
        bytes.write(buf, 0, n);
      }
    }
    return bytes.toByteArray();
  }

  private void checkStreams(String name, StreamFactory hbase, StreamFactory upstream) {
    for (DataKind kind : DataKind.values()) {
      for (int size : STREAM_SIZES) {
        long seed = SEED + 17L * size + kind.ordinal();
        byte[] data = generate(kind, size, seed);
        String what = name + " stream " + kind + " size=" + size;
        Outcome h = attempt(() -> writeStream(hbase, data, seed));
        Outcome u = attempt(() -> writeStream(upstream, data, seed));
        checkCompressed(what, data, h, u);
        if (!h.ok() || !u.ok()) {
          continue;
        }
        assertEquals(Outcome.of(data), attempt(() -> readStream(upstream, h.bytes, seed)),
          what + " upstream reading HBase output");
        assertEquals(Outcome.of(data), attempt(() -> readStream(hbase, u.bytes, seed)),
          what + " HBase reading upstream output");
        assertEquals(Outcome.of(data), attempt(() -> readStream(hbase, h.bytes, seed)),
          what + " HBase round trip");

        // Two complete compressed streams back to back: both implementations must read them
        // the same way.
        byte[] twice = new byte[h.bytes.length * 2];
        System.arraycopy(h.bytes, 0, twice, 0, h.bytes.length);
        System.arraycopy(h.bytes, 0, twice, h.bytes.length, h.bytes.length);
        assertEquals(attempt(() -> readStream(upstream, twice, seed)),
          attempt(() -> readStream(hbase, twice, seed)), what + " concatenated");
      }
    }
  }

  static StreamFactory
    hbaseStreams(org.apache.hadoop.hbase.io.compress.pure.lib.hadoop.HadoopStreams streams) {
    return new StreamFactory() {
      @Override
      public OutputStream output(OutputStream out) throws IOException {
        return streams.createOutputStream(out);
      }

      @Override
      public InputStream input(InputStream in) throws IOException {
        return streams.createInputStream(in);
      }
    };
  }

  static StreamFactory upstreamStreams(io.airlift.compress.hadoop.HadoopStreams streams) {
    return new StreamFactory() {
      @Override
      public OutputStream output(OutputStream out) throws IOException {
        return streams.createOutputStream(out);
      }

      @Override
      public InputStream input(InputStream in) throws IOException {
        return streams.createInputStream(in);
      }
    };
  }

  @Test
  public void testBzip2Streams() {
    checkStreams("bzip2",
      hbaseStreams(new org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2HadoopStreams()),
      upstreamStreams(new io.airlift.compress.bzip2.BZip2HadoopStreams()));
  }

  @Test
  public void testZstdHadoopStreams() {
    checkStreams("zstd-hadoop",
      hbaseStreams(new org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdHadoopStreams()),
      upstreamStreams(new io.airlift.compress.zstd.ZstdHadoopStreams()));
  }

  @Test
  public void testZstdStreams() {
    checkStreams("zstd", new StreamFactory() {
      @Override
      public OutputStream output(OutputStream out) throws IOException {
        return new org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdOutputStream(out);
      }

      @Override
      public InputStream input(InputStream in) {
        return new org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdInputStream(in);
      }
    }, new StreamFactory() {
      @Override
      public OutputStream output(OutputStream out) throws IOException {
        return new io.airlift.compress.zstd.ZstdOutputStream(out);
      }

      @Override
      public InputStream input(InputStream in) {
        return new io.airlift.compress.zstd.ZstdInputStream(in);
      }
    });
  }
}
