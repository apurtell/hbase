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

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.CRC32;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lzo.LzoDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdLevelCompressor;

/**
 * Exercises the codec library's kernels at whatever tier the JVM selected, and checks that the
 * compressed output is the same as every other tier's.
 * <p>
 * It compresses a fixed corpus with every codec, through the byte array API, the heap buffer API
 * and the direct buffer API, checks that the three give the same bytes, decompresses each result
 * through all three APIs, and checks the round trip. The CRC-32 of each codec's compressed output
 * is compared with {@link #EXPECTED}, so a run on any tier and any Java release checks that the
 * output is byte for byte the same.
 * <p>
 * It uses only the Java 8 class library and the codec library, so that it also runs on a Java 8
 * runtime, as a standalone check of tier 8: {@code java -cp <this class>:<codec jar>:<hbase-unsafe
 * jar>:<slf4j-api jar> KernelTierCheck}. The tests run it through
 * {@link TestAircompressorCrossTier} once for every tier the runtime supports, each in its own
 * class loader.
 */
public final class KernelTierCheck {

  /** The codecs, by name, in the order of {@link #EXPECTED}. */
  public static final String[] CODECS = { "LZ4", "SNAPPY", "LZO", "ZSTD", "ZSTD_-5", "ZSTD_1",
    "ZSTD_3", "ZSTD_6", "ZSTD_9", "ZSTD_13", "ZSTD_16", "ZSTD_19" };

  /** The CRC-32 of each codec's compressed output for the whole corpus. */
  static final long[] EXPECTED = { 0x84390748L, 0xef972671L, 0x4afb8554L, 0x580eb3c3L, 0x8e2b7856L,
    0xb871c477L, 0x76032d7dL, 0x807b3a05L, 0x85cf1378L, 0x8e0d11d7L, 0xd5b7999eL, 0x53391cc4L };

  /** The concerns that vary by tier, by the name of their type. */
  public static final String[] CONCERNS =
    { "lib.MemoryAccess", "lib.lz4.Lz4RawArrayCompressor", "lib.lz4.Lz4RawArrayDecompressor",
      "lib.lzo.LzoRawArrayCompressor", "lib.lzo.LzoRawArrayDecompressor",
      "lib.snappy.SnappyRawArrayCompressor", "lib.snappy.SnappyRawArrayDecompressor",
      "lib.zstd.HuffmanArrayDecoder", "lib.zstd.ZstdArraySequenceDecoder" };

  private static final String PACKAGE = "org.apache.hadoop.hbase.io.compress.pure.";

  private KernelTierCheck() {
  }

  public static void main(String[] args) {
    int expectedTier = args.length > 0 ? Integer.parseInt(args[0]) : Tier.selected();
    String report = run(expectedTier);
    System.out.println(report);
    System.out.println("Kernel tier check passed on Java " + System.getProperty("java.version")
      + " (" + System.getProperty("os.arch") + "), tier " + Tier.selected());
  }

  /**
   * Runs the check, failing with an {@link AssertionError} on any difference, and returns a short
   * report. The selected tier, and the tier of every concern after the run, must be
   * {@code expectedTier}.
   */
  public static String run(int expectedTier) {
    check(Tier.selected() == expectedTier,
      "selected tier is " + Tier.selected() + ", expected " + expectedTier);
    List<byte[]> corpus = corpus();
    StringBuilder report = new StringBuilder();
    long[] crcs = new long[CODECS.length];
    for (int c = 0; c < CODECS.length; c++) {
      String codec = CODECS[c];
      CRC32 crc = new CRC32();
      for (byte[] input : corpus) {
        byte[] compressed = compressAllWays(codec, input);
        crc.update(compressed, 0, compressed.length);
        decompressAllWays(codec, compressed, input);
      }
      crcs[c] = crc.getValue();
      report.append(codec).append(" crc32 ").append(Long.toHexString(crcs[c])).append('\n');
    }
    for (int c = 0; c < CODECS.length; c++) {
      check(crcs[c] == EXPECTED[c],
        CODECS[c] + " compressed output differs from the expected: crc32 "
          + Long.toHexString(crcs[c]) + ", expected " + Long.toHexString(EXPECTED[c]) + "\n"
          + report);
    }
    Map<String, Integer> loaded = Tier.loaded();
    for (String concern : CONCERNS) {
      Integer tier = loaded.get(PACKAGE + concern);
      check(tier != null && tier == expectedTier,
        concern + " uses tier " + tier + ", expected " + expectedTier + "; loaded: " + loaded);
    }
    report.append("tiers ").append(loaded);
    return report.toString();
  }

  /** A deterministic corpus: text, structured records, repetitive and random data. */
  public static List<byte[]> corpus() {
    List<byte[]> corpus = new ArrayList<>();
    Random random = new Random(20261213L);
    String[] words = new String[512];
    for (int i = 0; i < words.length; i++) {
      StringBuilder word = new StringBuilder();
      int length = 2 + random.nextInt(9);
      for (int j = 0; j < length; j++) {
        word.append((char) ('a' + random.nextInt(26)));
      }
      words[i] = word.toString();
    }
    int[] sizes = { 0, 1, 7, 64, 1000, 4096, 65536, 200000 };
    for (int size : sizes) {
      // Text with a skewed vocabulary
      byte[] text = new byte[size];
      int p = 0;
      while (p < size) {
        int w = (int) (words.length * Math.pow(random.nextDouble(), 3));
        byte[] word = (words[w] + (random.nextInt(12) == 0 ? ".\n" : " ")).getBytes();
        int n = Math.min(word.length, size - p);
        System.arraycopy(word, 0, text, p, n);
        p += n;
      }
      corpus.add(text);
      // Records with a shared prefix, counters and short random fields, like cells
      byte[] records = new byte[size];
      p = 0;
      long counter = 1_000_000L;
      while (p < size) {
        counter += random.nextInt(3);
        String record = "row/t042/u" + (1234567 + random.nextInt(64)) + "/cf:q" + random.nextInt(8)
          + "/" + counter + "/";
        byte[] bytes = record.getBytes();
        int n = Math.min(bytes.length, size - p);
        System.arraycopy(bytes, 0, records, p, n);
        p += n;
        for (int i = 0; i < 6 && p < size; i++) {
          records[p++] = (byte) random.nextInt(256);
        }
      }
      corpus.add(records);
      // Short periodic patterns, which make overlapping matches
      byte[] periodic = new byte[size];
      int period = 1 + random.nextInt(20);
      for (int i = 0; i < size; i++) {
        periodic[i] = (byte) ('A' + (i % period));
      }
      corpus.add(periodic);
      // Incompressible
      byte[] noise = new byte[size];
      random.nextBytes(noise);
      corpus.add(noise);
    }
    return corpus;
  }

  /** Returns a new compressor for the named codec. */
  public static Compressor compressor(String codec) {
    switch (codec) {
      case "LZ4":
        return new Lz4Compressor();
      case "SNAPPY":
        return new SnappyCompressor();
      case "LZO":
        return new LzoCompressor();
      case "ZSTD":
        return new ZstdCompressor();
      default:
        return new ZstdLevelCompressor(Integer.parseInt(codec.substring("ZSTD_".length())));
    }
  }

  /** Returns a new decompressor for the named codec. */
  public static Decompressor decompressor(String codec) {
    switch (codec) {
      case "LZ4":
        return new Lz4Decompressor();
      case "SNAPPY":
        return new SnappyDecompressor();
      case "LZO":
        return new LzoDecompressor();
      default:
        return new ZstdDecompressor();
    }
  }

  /** Compresses each input of the corpus with the named codec, through the byte array API. */
  public static byte[][] compressCorpus(String codec) {
    List<byte[]> corpus = corpus();
    byte[][] compressed = new byte[corpus.size()][];
    for (int i = 0; i < compressed.length; i++) {
      compressed[i] = compress(codec, corpus.get(i));
    }
    return compressed;
  }

  /**
   * Decompresses each output of {@link #compressCorpus} with the named codec, through the byte
   * array API, and checks that it reproduces the corpus.
   */
  public static void decompressCorpus(String codec, byte[][] compressed) {
    List<byte[]> corpus = corpus();
    check(compressed.length == corpus.size(), "wrong number of inputs");
    for (int i = 0; i < compressed.length; i++) {
      byte[] input = corpus.get(i);
      check(Arrays.equals(input, decompress(codec, compressed[i], input.length)),
        codec + " round trip failed, input " + i + " of " + input.length + " bytes");
    }
  }

  /** Compresses through the byte array API. */
  public static byte[] compress(String codec, byte[] input) {
    Compressor compressor = compressor(codec);
    byte[] output = new byte[compressor.maxCompressedLength(input.length)];
    int n = compressor.compress(input, 0, input.length, output, 0, output.length);
    return Arrays.copyOf(output, n);
  }

  /** Decompresses through the byte array API, into an output of exactly the given length. */
  public static byte[] decompress(String codec, byte[] compressed, int length) {
    byte[] output = new byte[length];
    int n = decompressor(codec).decompress(compressed, 0, compressed.length, output, 0, length);
    check(n == length, codec + " decompressed " + n + " bytes, expected " + length);
    return output;
  }

  /**
   * Compresses through the byte array API at non-zero offsets, a heap buffer slice and a direct
   * buffer, checks that all three give the same bytes, and returns them.
   */
  static byte[] compressAllWays(String codec, byte[] input) {
    Compressor compressor = compressor(codec);
    int max = compressor.maxCompressedLength(input.length);

    byte[] in = new byte[input.length + 10];
    System.arraycopy(input, 0, in, 3, input.length);
    byte[] out = new byte[max + 12];
    int n = compressor.compress(in, 3, input.length, out, 5, max);
    byte[] viaArray = Arrays.copyOfRange(out, 5, 5 + n);

    ByteBuffer heapIn = slice(ByteBuffer.allocate(input.length + 9), 4, input);
    ByteBuffer heapOut = ByteBuffer.allocate(max + 9);
    heapOut.position(7);
    heapOut = heapOut.slice();
    compressor(codec).compress(heapIn, heapOut);
    byte[] viaHeap = flipToArray(heapOut);

    ByteBuffer directIn = slice(ByteBuffer.allocateDirect(input.length + 9), 2, input);
    ByteBuffer directOut = ByteBuffer.allocateDirect(max);
    compressor(codec).compress(directIn, directOut);
    byte[] viaDirect = flipToArray(directOut);

    check(Arrays.equals(viaArray, viaHeap),
      codec + " heap buffer output differs, input of " + input.length + " bytes");
    check(Arrays.equals(viaArray, viaDirect),
      codec + " direct buffer output differs, input of " + input.length + " bytes");
    return viaArray;
  }

  /** Decompresses through all three APIs and checks that each reproduces the input. */
  static void decompressAllWays(String codec, byte[] compressed, byte[] input) {
    check(Arrays.equals(input, decompress(codec, compressed, input.length)),
      codec + " byte array round trip failed, input of " + input.length + " bytes");

    ByteBuffer heapIn = slice(ByteBuffer.allocate(compressed.length + 9), 6, compressed);
    ByteBuffer heapOut = ByteBuffer.allocate(input.length);
    decompressor(codec).decompress(heapIn, heapOut);
    check(Arrays.equals(input, flipToArray(heapOut)),
      codec + " heap buffer round trip failed, input of " + input.length + " bytes");

    ByteBuffer directIn = slice(ByteBuffer.allocateDirect(compressed.length + 9), 1, compressed);
    ByteBuffer directOut = ByteBuffer.allocateDirect(input.length);
    decompressor(codec).decompress(directIn, directOut);
    check(Arrays.equals(input, flipToArray(directOut)),
      codec + " direct buffer round trip failed, input of " + input.length + " bytes");
  }

  /** Returns a buffer holding exactly {@code data}, a slice of {@code buffer} at {@code offset}. */
  private static ByteBuffer slice(ByteBuffer buffer, int offset, byte[] data) {
    buffer.position(offset);
    ByteBuffer slice = buffer.slice();
    slice.put(data);
    slice.flip();
    return slice;
  }

  /** Returns the bytes written to a buffer, from its start to its position. */
  private static byte[] flipToArray(ByteBuffer buffer) {
    buffer.flip();
    byte[] bytes = new byte[buffer.remaining()];
    buffer.get(bytes);
    return bytes;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
