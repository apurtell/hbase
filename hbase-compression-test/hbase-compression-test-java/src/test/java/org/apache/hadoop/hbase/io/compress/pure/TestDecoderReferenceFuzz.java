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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import net.jpountz.lz4.LZ4Factory;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdInputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdStreamDecoder;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decodes compressed data, most of it damaged, with the LZ4, Snappy and Zstandard decoders and with
 * the reference decoders (lz4-java, snappy-java and zstd-jni), and compares what they do.
 * <p>
 * Each case compresses generated data with the reference compressor or with the compressor of this
 * library and then, most of the time, damages it: bits flipped, bytes changed, runs overwritten,
 * ranges removed, inserted or copied from elsewhere, or the end cut off. It is decoded into an
 * output of the size of the data, or a little more or less, by the byte array API, with a new
 * decompressor and with one used for every case before it, and by the ByteBuffer API with direct
 * buffers, which the decoder for any kind of memory serves; Zstandard also by the input stream and
 * by the stream decoder, reset and reused for every case.
 * <p>
 * Every way into a decoder must have the same outcome. A decoder may only fail with
 * {@link MalformedInputException}, or the stream decoders with an {@link IOException}; it must not
 * change its input, nor write outside the range of the output it was given; and it must not accept
 * what the reference decoder rejects, nor decode it to other bytes. Inputs the reference decoder
 * accepts and this library rejects are counted and logged, not failed.
 * <p>
 * The system property {@value #ITERATIONS_PROPERTY} sets the number of cases for each format
 * (default {@value #DEFAULT_ITERATIONS}), {@value #SEED_PROPERTY} the base seed, and
 * {@value #CASE_SEED_PROPERTY} replays the one case of a seed a failure reports.
 */
@Tag(SmallTests.TAG)
public class TestDecoderReferenceFuzz {

  private static final Logger LOG = LoggerFactory.getLogger(TestDecoderReferenceFuzz.class);

  /** System property: the number of cases for each format. */
  public static final String ITERATIONS_PROPERTY = "hbase.test.decoder.fuzz.iterations";
  /** System property: the base seed. */
  public static final String SEED_PROPERTY = "hbase.test.decoder.fuzz.seed";
  /** System property: the seed of the one case to run, as a failure reports it. */
  public static final String CASE_SEED_PROPERTY = "hbase.test.decoder.fuzz.caseSeed";

  private static final int DEFAULT_ITERATIONS = 3000;
  private static final long DEFAULT_SEED = 20261215L;
  private static final int GUARD = 64;
  private static final int MAX_PROBLEMS = 10;
  private static final byte[] REJECTED = new byte[0];

  /** One of the formats: how to compress for it, and its decoders. */
  abstract static class Format {
    final String name;
    final Decompressor reused;
    int accepted;
    int rejected;
    final Map<String, Integer> stricter = new TreeMap<>();

    Format(String name) {
      this.name = name;
      this.reused = newDecompressor();
    }

    abstract Decompressor newDecompressor();

    abstract Compressor newCompressor();

    /** Compresses with the reference compressor. */
    abstract byte[] referenceCompress(SplittableRandom r, byte[] data) throws IOException;

    /**
     * Decodes with the reference decoder into at most {@code capacity} bytes; null if it rejects.
     */
    abstract byte[] referenceDecode(byte[] input, int capacity);
  }

  static final class Lz4 extends Format {
    Lz4() {
      super("LZ4");
    }

    @Override
    Decompressor newDecompressor() {
      return new Lz4Decompressor();
    }

    @Override
    Compressor newCompressor() {
      return new Lz4Compressor();
    }

    @Override
    byte[] referenceCompress(SplittableRandom r, byte[] data) {
      LZ4Factory factory = LZ4Factory.fastestInstance();
      return r.nextInt(4) == 0
        ? factory.highCompressor().compress(data)
        : factory.fastCompressor().compress(data);
    }

    @Override
    byte[] referenceDecode(byte[] input, int capacity) {
      byte[] output = new byte[capacity];
      try {
        int n = LZ4Factory.fastestInstance().safeDecompressor().decompress(input, 0, input.length,
          output, 0, capacity);
        return Arrays.copyOf(output, n);
      } catch (RuntimeException e) {
        return null;
      }
    }
  }

  static final class Snappy extends Format {
    Snappy() {
      super("Snappy");
    }

    @Override
    Decompressor newDecompressor() {
      return new SnappyDecompressor();
    }

    @Override
    Compressor newCompressor() {
      return new SnappyCompressor();
    }

    @Override
    byte[] referenceCompress(SplittableRandom r, byte[] data) throws IOException {
      return org.xerial.snappy.Snappy.compress(data);
    }

    @Override
    byte[] referenceDecode(byte[] input, int capacity) {
      try {
        // snappy-java decodes into an array without checking its length: give it the length the
        // input declares, when that fits the capacity
        int length = org.xerial.snappy.Snappy.uncompressedLength(input, 0, input.length);
        if (length < 0 || length > capacity) {
          return null;
        }
        byte[] output = new byte[length];
        int n = org.xerial.snappy.Snappy.uncompress(input, 0, input.length, output, 0);
        return n == length ? output : null;
      } catch (IOException | RuntimeException e) {
        return null;
      }
    }
  }

  static final class Zstandard extends Format {
    private static final int[] LEVELS = { -5, -1, 1, 1, 2, 3, 3, 5, 9, 15, 19 };

    Zstandard() {
      super("Zstandard");
    }

    @Override
    Decompressor newDecompressor() {
      return new ZstdDecompressor();
    }

    @Override
    Compressor newCompressor() {
      return new ZstdCompressor();
    }

    @Override
    byte[] referenceCompress(SplittableRandom r, byte[] data) throws IOException {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      // a skippable frame at times, and one frame or, at times, two
      if (r.nextInt(12) == 0) {
        out.write(new byte[] { 0x53, 0x2a, 0x4d, 0x18, 2, 0, 0, 0, 1, 2 });
      }
      int split = r.nextInt(6) == 0 ? r.nextInt(data.length + 1) : 0;
      int[] cuts = split > 0 ? new int[] { 0, split, data.length } : new int[] { 0, data.length };
      for (int i = 1; i < cuts.length; i++) {
        try (ZstdCompressCtx ctx = new ZstdCompressCtx()) {
          ctx.setLevel(LEVELS[r.nextInt(data.length > 100000 ? 8 : LEVELS.length)]);
          ctx.setChecksum(r.nextInt(3) == 0);
          ctx.setContentSize(r.nextInt(3) != 0);
          out.write(ctx.compress(Arrays.copyOfRange(data, cuts[i - 1], cuts[i])));
        }
      }
      return out.toByteArray();
    }

    @Override
    byte[] referenceDecode(byte[] input, int capacity) {
      byte[] output = new byte[capacity];
      try {
        long n = Zstd.decompressByteArray(output, 0, capacity, input, 0, input.length);
        return Zstd.isError(n) ? null : Arrays.copyOf(output, (int) n);
      } catch (RuntimeException e) {
        return null;
      }
    }
  }

  static long mix(long z) {
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
    return z ^ (z >>> 31);
  }

  /** Data of one of several kinds, most of it small. */
  static byte[] data(SplittableRandom r) {
    int size;
    switch (r.nextInt(16)) {
      case 0:
        size = r.nextInt(4);
        break;
      case 1:
      case 2:
      case 3:
        size = r.nextInt(100);
        break;
      case 4:
        size = 120000 + r.nextInt(180000);
        break;
      case 5:
      case 6:
        size = r.nextInt(70000);
        break;
      default:
        size = r.nextInt(5000);
    }
    byte[] data = new byte[size];
    int kind = r.nextInt(6);
    int alphabet = 2 + r.nextInt(60);
    for (int i = 0; i < size;) {
      // the last kind is a mix of the others
      switch (kind == 5 ? r.nextInt(5) : kind) {
        case 0:
          // random bytes
          for (int n = 1 + r.nextInt(64); n > 0 && i < size; n--) {
            data[i++] = (byte) r.nextInt(256);
          }
          break;
        case 1:
          // a skewed alphabet
          for (int n = 1 + r.nextInt(500); n > 0 && i < size; n--) {
            data[i++] = (byte) ('a' + Math.min(r.nextInt(alphabet), r.nextInt(alphabet)));
          }
          break;
        case 2: {
          // runs
          byte value = (byte) r.nextInt(256);
          for (int n = 1 + r.nextInt(r.nextInt(8) == 0 ? 70000 : 40); n > 0 && i < size; n--) {
            data[i++] = value;
          }
          break;
        }
        case 3: {
          // copies of earlier data at short and long distances, with literals between them
          if (i > 0 && r.nextInt(3) != 0) {
            int distance = 1 + r.nextInt(r.nextBoolean() ? Math.min(i, 16) : i);
            for (int n = 3 + r.nextInt(r.nextInt(10) == 0 ? 3000 : 30); n > 0 && i < size; n--) {
              data[i] = data[i - distance];
              i++;
            }
          } else {
            for (int n = 1 + r.nextInt(20); n > 0 && i < size; n--) {
              data[i++] = (byte) r.nextInt(256);
            }
          }
          break;
        }
        default:
          // records of fixed fields
          for (int n = 0; n < 24 && i < size; n++) {
            data[i++] = n < 16 ? (byte) ('A' + n) : (byte) r.nextInt(n < 20 ? 4 : 256);
          }
      }
    }
    return data;
  }

  /** Damages compressed data in one to three ways. */
  static byte[] damage(SplittableRandom r, byte[] compressed) {
    byte[] c = compressed.clone();
    for (int ops = 1 + r.nextInt(3); ops > 0 && c.length > 0; ops--) {
      // often near the start, where the headers are
      int at = r.nextInt(3) == 0 ? r.nextInt(Math.min(c.length, 24)) : r.nextInt(c.length);
      switch (r.nextInt(9)) {
        case 0:
          c[at] ^= (byte) (1 << r.nextInt(8));
          break;
        case 1:
          c[at] = (byte) r.nextInt(256);
          break;
        case 2:
          c[at] += (byte) (r.nextBoolean() ? 1 : -1);
          break;
        case 3:
          c = Arrays.copyOf(c, at);
          break;
        case 4:
          Arrays.fill(c, at, Math.min(c.length, at + 1 + r.nextInt(8)),
            (byte) (r.nextBoolean() ? 0xff : 0));
          break;
        case 5: {
          int from = r.nextInt(c.length);
          int n = Math.min(1 + r.nextInt(16), c.length - Math.max(at, from));
          System.arraycopy(c, from, c, at, n);
          break;
        }
        case 6: {
          int n = Math.min(1 + r.nextInt(8), c.length - at);
          byte[] d = new byte[c.length - n];
          System.arraycopy(c, 0, d, 0, at);
          System.arraycopy(c, at + n, d, at, d.length - at);
          c = d;
          break;
        }
        case 7: {
          int n = 1 + r.nextInt(8);
          byte[] d = new byte[c.length + n];
          System.arraycopy(c, 0, d, 0, at);
          for (int i = 0; i < n; i++) {
            d[at + i] = (byte) r.nextInt(256);
          }
          System.arraycopy(c, at, d, at + n, c.length - at);
          c = d;
          break;
        }
        default:
          c[at] = (byte) (r.nextBoolean() ? 0xff : 0x7f);
      }
    }
    return c;
  }

  private static String describe(Throwable t) {
    return t.getClass().getSimpleName() + ": " + t.getMessage();
  }

  /** The byte array API: the decoded bytes, {@link #REJECTED}, or null after adding a problem. */
  private static byte[] decodeArrays(Decompressor d, byte[] input, int capacity, SplittableRandom r,
    String what, List<String> problems, String[] message) {
    int inputOffset = r.nextInt(8);
    byte[] in = new byte[inputOffset + input.length + r.nextInt(8)];
    r.nextBytes(in);
    System.arraycopy(input, 0, in, inputOffset, input.length);
    byte[] inBefore = in.clone();
    byte[] out = new byte[GUARD + capacity + GUARD];
    r.nextBytes(out);
    byte[] outBefore = out.clone();
    byte[] result;
    try {
      int n = d.decompress(in, inputOffset, input.length, out, GUARD, capacity);
      if (n < 0 || n > capacity) {
        problems.add(what + " returned " + n + " for a capacity of " + capacity);
        return null;
      }
      result = Arrays.copyOfRange(out, GUARD, GUARD + n);
    } catch (MalformedInputException | IllegalArgumentException e) {
      // the Snappy decoder reports an output smaller than the length its input declares as an
      // illegal argument
      message[0] = String.valueOf(e.getMessage()).replaceAll("[0-9]+", "N");
      result = REJECTED;
    } catch (Throwable t) {
      problems.add(what + " failed with " + describe(t));
      return null;
    }
    if (!Arrays.equals(in, inBefore)) {
      problems.add(what + " changed its input");
      return null;
    }
    for (int i = 0; i < GUARD; i++) {
      if (out[i] != outBefore[i] || out[GUARD + capacity + i] != outBefore[GUARD + capacity + i]) {
        problems.add(what + " wrote outside its output");
        return null;
      }
    }
    return result;
  }

  /** The ByteBuffer API with direct buffers, as {@link #decodeArrays}. */
  private static byte[] decodeDirect(Decompressor d, byte[] input, int capacity, String what,
    List<String> problems) {
    ByteBuffer in = ByteBuffer.allocateDirect(GUARD + input.length + GUARD);
    in.position(GUARD);
    in.put(input);
    in.flip();
    in.position(GUARD);
    ByteBuffer out = ByteBuffer.allocateDirect(GUARD + capacity + GUARD);
    for (int i = 0; i < out.capacity(); i++) {
      out.put(i, (byte) (i * 7 + 3));
    }
    ByteBuffer whole = out.duplicate();
    out.position(GUARD);
    out.limit(GUARD + capacity);
    byte[] result;
    try {
      d.decompress(in, out);
      result = new byte[out.position() - GUARD];
      for (int i = 0; i < result.length; i++) {
        result[i] = out.get(GUARD + i);
      }
    } catch (MalformedInputException | IllegalArgumentException e) {
      result = REJECTED;
    } catch (Throwable t) {
      problems.add(what + " failed with " + describe(t));
      return null;
    }
    for (int i = 0; i < GUARD; i++) {
      if (
        whole.get(i) != (byte) (i * 7 + 3)
          || whole.get(GUARD + capacity + i) != (byte) ((GUARD + capacity + i) * 7 + 3)
      ) {
        problems.add(what + " wrote outside its output");
        return null;
      }
    }
    return result;
  }

  /** An input stream that returns its bytes a few at a time. */
  private static InputStream trickle(byte[] input, SplittableRandom r) {
    final int most = 1 + r.nextInt(r.nextBoolean() ? 7 : 5000);
    return new ByteArrayInputStream(input) {
      @Override
      public synchronized int read(byte[] b, int off, int len) {
        return super.read(b, off, Math.min(len, most));
      }
    };
  }

  /** What a stream decodes, up to {@code limit} bytes; null if it fails as a stream may. */
  private interface StreamRead {
    int read(byte[] b, int off, int len) throws IOException;
  }

  private static byte[] decodeStream(StreamRead stream, int limit, SplittableRandom r, String what,
    List<String> problems, boolean[] failed) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[1 + r.nextInt(9000)];
    try {
      while (out.size() <= limit) {
        int n = stream.read(buffer, 0, buffer.length);
        if (n < 0) {
          return out.toByteArray();
        }
        out.write(buffer, 0, n);
      }
      return null;
    } catch (IOException | MalformedInputException e) {
      return null;
    } catch (Throwable t) {
      problems.add(what + " failed with " + describe(t));
      failed[0] = true;
      return null;
    }
  }

  private final ZstdStreamDecoder streamDecoder = new ZstdStreamDecoder(1 << 20);

  private void runCase(Format f, long seed, List<String> problems) throws IOException {
    SplittableRandom r = new SplittableRandom(seed);
    byte[] data = data(r);
    byte[] compressed;
    if (r.nextBoolean()) {
      compressed = f.referenceCompress(r, data);
    } else {
      Compressor c = f.newCompressor();
      byte[] buffer = new byte[c.maxCompressedLength(data.length)];
      compressed =
        Arrays.copyOf(buffer, c.compress(data, 0, data.length, buffer, 0, buffer.length));
    }
    boolean damaged = r.nextInt(7) != 0;
    byte[] input = damaged ? damage(r, compressed) : compressed;
    int capacity = data.length;
    switch (r.nextInt(8)) {
      case 0:
        capacity = Math.max(0, capacity - 1 - r.nextInt(16));
        break;
      case 1:
        capacity += 1 + r.nextInt(16);
        break;
      case 2:
        capacity += 4096;
        break;
      default:
    }
    String id = f.name + " case seed " + seed + " (" + input.length + " bytes into " + capacity
      + (damaged ? ", damaged" : "") + "): ";
    int before = problems.size();

    byte[] reference = f.referenceDecode(input, capacity);
    String[] message = new String[1];
    byte[] arrays =
      decodeArrays(f.newDecompressor(), input, capacity, r, id + "byte arrays", problems, message);
    byte[] again =
      decodeArrays(f.reused, input, capacity, r, id + "reused decompressor", problems, message);
    byte[] direct =
      decodeDirect(f.newDecompressor(), input, capacity, id + "direct buffers", problems);
    if (problems.size() > before) {
      return;
    }
    if (!Arrays.equals(arrays, again) || (arrays == REJECTED) != (again == REJECTED)) {
      problems.add(id + "a reused decompressor differs from a new one");
    }
    if (!Arrays.equals(arrays, direct) || (arrays == REJECTED) != (direct == REJECTED)) {
      problems.add(id + "direct buffers differ from byte arrays");
    }
    if (arrays == REJECTED) {
      f.rejected++;
      if (reference != null) {
        f.stricter.merge(message[0], 1, Integer::sum);
        if (f.stricter.get(message[0]) == 1) {
          LOG.info("{}rejected with \"{}\", the reference decodes {} bytes", id, message[0],
            reference.length);
        }
      }
    } else {
      f.accepted++;
      if (reference == null) {
        problems.add(id + "decoded " + arrays.length + " bytes, the reference rejects");
      } else if (!Arrays.equals(arrays, reference)) {
        problems.add(id + "decoded other bytes than the reference");
      }
      if (!damaged && capacity >= data.length && !Arrays.equals(arrays, data)) {
        problems.add(id + "did not decode to the data");
      }
    }

    // no input at all decodes to nothing, but is not a stream
    if (f instanceof Zstandard && input.length > 0) {
      int limit = capacity + (1 << 20);
      boolean[] failed = new boolean[1];
      InputStream first = new ZstdInputStream(trickle(input, r));
      byte[] stream = decodeStream(first::read, limit, r, id + "input stream", problems, failed);
      streamDecoder.reset();
      InputStream source = trickle(input, r);
      byte[] decoder = decodeStream((b, off, len) -> streamDecoder.read(source, b, off, len), limit,
        r, id + "stream decoder", problems, failed);
      if (!failed[0]) {
        // The input stream ends quietly at fewer than four bytes after a frame, so it is only
        // compared when the byte arrays decode. The stream decoder must agree with the byte
        // arrays: it decodes what they decode, and what they reject it rejects, unless it is
        // more than their capacity.
        if (arrays != REJECTED && !Arrays.equals(arrays, stream)) {
          problems.add(id + "the input stream differs from byte arrays");
        }
        if (
          arrays != REJECTED
            ? !Arrays.equals(arrays, decoder)
            : decoder != null && decoder.length <= capacity
        ) {
          problems.add(id + "the stream decoder differs from byte arrays");
        }
      }
    }
  }

  private void run(Format f) throws IOException {
    List<String> problems = new ArrayList<>();
    String caseSeed = System.getProperty(CASE_SEED_PROPERTY);
    if (caseSeed != null) {
      runCase(f, Long.parseLong(caseSeed), problems);
    } else {
      int iterations = Integer.getInteger(ITERATIONS_PROPERTY, DEFAULT_ITERATIONS);
      long seed = Long.getLong(SEED_PROPERTY, DEFAULT_SEED);
      for (int i = 0; i < iterations && problems.size() < MAX_PROBLEMS; i++) {
        runCase(f, mix(seed * 0x9E3779B97F4A7C15L + i), problems);
      }
      LOG.info("{}: seed {}, {} cases, {} accepted, {} rejected; rejected though the reference"
        + " accepts: {}", f.name, seed, iterations, f.accepted, f.rejected, f.stricter);
    }
    assertTrue(problems.isEmpty(), String.join("\n", problems));
  }

  @Test
  public void testLz4() throws IOException {
    run(new Lz4());
  }

  @Test
  public void testSnappy() throws IOException {
    run(new Snappy());
  }

  @Test
  public void testZstandard() throws IOException {
    run(new Zstandard());
  }
}
