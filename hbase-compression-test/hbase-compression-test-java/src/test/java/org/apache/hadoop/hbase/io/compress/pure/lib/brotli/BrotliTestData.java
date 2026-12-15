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
package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Test data for the Brotli decoder: the test vectors of the Brotli project, copied with a manifest
 * under {@code brotli/upstream} in the test resources, inputs generated from fixed seeds, and
 * access to Brotli4j, which writes streams at every quality and window and serves as a reference
 * decoder, where its native library loads.
 */
public final class BrotliTestData {

  private static final String DIR = "/brotli/upstream/";

  private BrotliTestData() {
  }

  /** A Brotli project test vector: a compressed stream and the hash of what it decompresses to. */
  static final class Vector {
    final String name;
    final byte[] compressed;
    final int plainLength;
    final String plainSha256;

    Vector(String name, byte[] compressed, int plainLength, String plainSha256) {
      this.name = name;
      this.compressed = compressed;
      this.plainLength = plainLength;
      this.plainSha256 = plainSha256;
    }

    @Override
    public String toString() {
      return name;
    }
  }

  private static List<Vector> vectors;

  /** The Brotli project test vectors, in manifest order. */
  static synchronized List<Vector> upstreamVectors() {
    if (vectors == null) {
      List<Vector> list = new ArrayList<>();
      String manifest = new String(resource(DIR + "manifest.tsv"), StandardCharsets.UTF_8);
      for (String line : manifest.split("\n")) {
        if (line.isEmpty() || line.startsWith("#")) {
          continue;
        }
        String[] f = line.split("\t");
        list.add(new Vector(f[0], resource(DIR + f[0]), Integer.parseInt(f[1]), f[2]));
      }
      vectors = Collections.unmodifiableList(list);
    }
    return vectors;
  }

  /**
   * The Brotli project test vectors as pairs of decompressed and compressed bytes, for tests of the
   * codec. The decompressed bytes are decoded with the Java decoder and checked against the
   * manifest's hash.
   */
  public static List<byte[][]> upstreamPlainAndCompressed() throws IOException {
    List<byte[][]> pairs = new ArrayList<>();
    BrotliDecoder decoder = new BrotliDecoder();
    for (Vector v : upstreamVectors()) {
      byte[] plain = new byte[v.plainLength];
      decoder.decompress(v.compressed, 0, v.compressed.length, plain, 0, plain.length);
      if (!v.plainSha256.equals(sha256(plain, 0, plain.length))) {
        throw new IOException("Decoded " + v.name + " does not match the manifest");
      }
      pairs.add(new byte[][] { plain, v.compressed });
    }
    return pairs;
  }

  /** Key-value records like those of HFile blocks, generated from a seed. */
  public static byte[] kv(int length, long seed) {
    return generate(Kind.KV, length, seed);
  }

  /** The upstream vector with the given file name. */
  static Vector upstream(String name) {
    for (Vector v : upstreamVectors()) {
      if (v.name.equals(name)) {
        return v;
      }
    }
    throw new IllegalArgumentException(name);
  }

  static byte[] resource(String path) {
    try (InputStream in = BrotliTestData.class.getResourceAsStream(path)) {
      assertNotNull(in, path);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      int n;
      while ((n = in.read(buf)) > 0) {
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static String sha256(byte[] b, int off, int len) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      md.update(b, off, len);
      StringBuilder sb = new StringBuilder();
      for (byte x : md.digest()) {
        sb.append(String.format("%02x", x & 0xff));
      }
      return sb.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Kinds of generated input. */
  enum Kind {
    /** Text built from a small vocabulary, compressible, uses the static dictionary. */
    TEXT,
    /** Key-value records with shared prefixes and small binary fields, like HFile blocks. */
    KV,
    /** Random bytes, incompressible, written as uncompressed meta-blocks. */
    RANDOM,
    /** Runs of a few byte values with long repeats. */
    RUNS,
    /** All zeros. */
    ZEROS
  }

  private static final String[] WORDS = { "the", "region", "server", "store", "file", "block",
    "compaction", "flush", "memstore", "table", "family", "qualifier", "timestamp", "value", "row",
    "HBase", "Brotli", "dictionary", "window", "length", "and", "of", "to", "in", "with", "time",
    "people", "information", "website", "\n", ", ", ". " };

  /** Generates {@code length} bytes of the given kind from a seed. */
  static byte[] generate(Kind kind, int length, long seed) {
    Random r = new Random(seed);
    byte[] b = new byte[length];
    switch (kind) {
      case TEXT: {
        int i = 0;
        while (i < length) {
          byte[] w = WORDS[r.nextInt(WORDS.length)].getBytes(StandardCharsets.US_ASCII);
          for (int k = 0; k < w.length && i < length; k++) {
            b[i++] = w[k];
          }
          if (i < length) {
            b[i++] = ' ';
          }
        }
        break;
      }
      case KV: {
        ByteBuffer bb = ByteBuffer.wrap(b);
        long row = r.nextInt(1000);
        while (bb.remaining() > 0) {
          byte[] rec = ("row-" + String.format("%08d", row) + "/cf:q" + r.nextInt(16) + "/"
            + (1700000000000L + r.nextInt(100000))).getBytes(StandardCharsets.US_ASCII);
          int valueLength = 8 + r.nextInt(64);
          if (bb.remaining() < rec.length + valueLength + 8) {
            while (bb.remaining() > 0) {
              bb.put((byte) r.nextInt(4));
            }
            break;
          }
          bb.putInt(rec.length).putInt(valueLength).put(rec);
          for (int k = 0; k < valueLength; k++) {
            bb.put((byte) (r.nextInt(3) == 0 ? r.nextInt(256) : 'a' + r.nextInt(8)));
          }
          row += r.nextInt(3);
        }
        break;
      }
      case RANDOM:
        r.nextBytes(b);
        break;
      case RUNS: {
        int i = 0;
        while (i < length) {
          byte v = (byte) r.nextInt(4);
          int run = 1 + r.nextInt(300);
          for (int k = 0; k < run && i < length; k++) {
            b[i++] = v;
          }
        }
        break;
      }
      case ZEROS:
      default:
        break;
    }
    return b;
  }

  /**
   * Decodes with a new Java decoder into at most {@code maxOut} bytes; returns null if the input is
   * rejected. Any exception other than an IOException propagates, and the IOException must report
   * an error the decoder found (see {@link #assertDecoderError(IOException)}).
   */
  static byte[] decodeFresh(byte[] in, int maxOut) {
    byte[] out = new byte[maxOut];
    try {
      int n = new BrotliDecoder().decompress(in, 0, in.length, out, 0, maxOut);
      return java.util.Arrays.copyOf(out, n);
    } catch (IOException e) {
      assertDecoderError(e);
      return null;
    }
  }

  /**
   * Checks that an IOException of the decoder reports an error the decoder found in the stream: its
   * cause is the decoder's own exception, or it has no cause and reports that the stream does not
   * fit the output range. An index out of bounds, or any other unchecked exception, turned into an
   * IOException fails the check, so that it cannot pass for a rejected stream.
   */
  static void assertDecoderError(IOException e) {
    assertDecoderError(e, "");
  }

  /** As {@link #assertDecoderError(IOException)}, with a description of the case for failures. */
  static void assertDecoderError(IOException e, String what) {
    Throwable cause = e.getCause();
    if (cause == null) {
      if (!e.getMessage().startsWith("Brotli stream decompresses to more than")) {
        throw new AssertionError(what + "unexpected IOException: " + e, e);
      }
    } else if (cause.getClass() != BrotliRuntimeException.class) {
      throw new AssertionError(what + "not an error found by the decoder: " + e, e);
    }
  }

  /**
   * A malformed input made from one of the given streams: bits flipped, bytes changed, inserted or
   * deleted, truncated, bytes appended, spliced with another of the streams, a region repeated, or
   * random bytes, some behind the first bytes of the stream. The same seeded generator gives the
   * same inputs.
   */
  static byte[] mutate(Random r, List<byte[]> seeds) {
    byte[] s = seeds.get(r.nextInt(seeds.size()));
    switch (r.nextInt(10)) {
      case 0: { // flip bits
        byte[] c = s.clone();
        int flips = 1 + r.nextInt(3);
        for (int k = 0; k < flips && c.length > 0; k++) {
          c[r.nextInt(c.length)] ^= (byte) (1 << r.nextInt(8));
        }
        return c;
      }
      case 1: { // replace bytes
        byte[] c = s.clone();
        int n = 1 + r.nextInt(4);
        for (int k = 0; k < n && c.length > 0; k++) {
          c[r.nextInt(c.length)] = (byte) r.nextInt(256);
        }
        return c;
      }
      case 2: { // insert bytes
        int at = r.nextInt(s.length + 1);
        int n = 1 + r.nextInt(8);
        byte[] c = new byte[s.length + n];
        System.arraycopy(s, 0, c, 0, at);
        for (int k = 0; k < n; k++) {
          c[at + k] = (byte) r.nextInt(256);
        }
        System.arraycopy(s, at, c, at + n, s.length - at);
        return c;
      }
      case 3: { // delete bytes
        if (s.length < 2) {
          return new byte[0];
        }
        int at = r.nextInt(s.length);
        int n = Math.min(1 + r.nextInt(8), s.length - at);
        byte[] c = new byte[s.length - n];
        System.arraycopy(s, 0, c, 0, at);
        System.arraycopy(s, at + n, c, at, s.length - at - n);
        return c;
      }
      case 4: // truncate
        return Arrays.copyOf(s, r.nextInt(Math.max(1, s.length)));
      case 5: { // append bytes
        byte[] c = Arrays.copyOf(s, s.length + 1 + r.nextInt(16));
        for (int k = s.length; k < c.length; k++) {
          c[k] = (byte) (r.nextInt(2) == 0 ? 0 : r.nextInt(256));
        }
        return c;
      }
      case 6: { // splice two streams
        byte[] t = seeds.get(r.nextInt(seeds.size()));
        int a = r.nextInt(s.length + 1);
        int b = r.nextInt(t.length + 1);
        byte[] c = new byte[a + t.length - b];
        System.arraycopy(s, 0, c, 0, a);
        System.arraycopy(t, b, c, a, t.length - b);
        return c;
      }
      case 7: { // repeat a region
        if (s.length < 2) {
          return s.clone();
        }
        int a = r.nextInt(s.length);
        int n = Math.min(1 + r.nextInt(32), s.length - a);
        byte[] c = new byte[s.length + n];
        System.arraycopy(s, 0, c, 0, a + n);
        System.arraycopy(s, a, c, a + n, s.length - a);
        return c;
      }
      case 8: { // random bytes behind the first bytes of a valid stream
        int keep = Math.min(s.length, r.nextInt(4));
        byte[] c = new byte[keep + 1 + r.nextInt(64)];
        System.arraycopy(s, 0, c, 0, keep);
        for (int k = keep; k < c.length; k++) {
          c[k] = (byte) r.nextInt(256);
        }
        return c;
      }
      default: { // random bytes
        byte[] c = new byte[r.nextInt(48)];
        r.nextBytes(c);
        return c;
      }
    }
  }

  /**
   * A stream built from a seed with {@link BrotliBitWriter}: a window of any size, up to three
   * meta-blocks, each a metadata block, an uncompressed meta-block, or a compressed meta-block of
   * simple prefix codes with one command code, then the last, empty, meta-block. The stream may be
   * valid or not: a command may copy from before the start of the output, refer to the static
   * dictionary with a length it does not have, or run past the end of its meta-block.
   */
  static byte[] crafted(Random r) {
    BrotliBitWriter w = new BrotliBitWriter().windowBits(10 + r.nextInt(15));
    int blocks = r.nextInt(4);
    for (int b = 0; b < blocks; b++) {
      switch (r.nextInt(3)) {
        case 0:
          w.metadataBlock(randomBytes(r, r.nextInt(r.nextBoolean() ? 4 : 300)));
          break;
        case 1:
          w.uncompressedMetaBlock(randomBytes(r, 1 + r.nextInt(r.nextBoolean() ? 16 : 5000)));
          break;
        default:
          compressedMetaBlock(w, r);
          break;
      }
    }
    return w.lastEmptyMetaBlock().toByteArray();
  }

  /**
   * Writes a compressed meta-block, not the last, of up to 4000 bytes: one block type of each kind,
   * one literal tree of one to four symbols, one command code, and one distance code, with chosen
   * extra bits and literals.
   */
  private static void compressedMetaBlock(BrotliBitWriter w, Random r) {
    int mlen = 1 + r.nextInt(r.nextBoolean() ? 64 : 4000);
    w.metaBlockHeader(false, mlen, false);
    // One block type of literals, of commands and of distances; no postfix bits and no direct
    // distance codes; the context mode of the literals
    w.varLenUint8(0).varLenUint8(0).varLenUint8(0).bits(2, 0).bits(4, 0).bits(2, r.nextInt(4));
    // One literal tree and one distance tree: no context maps
    w.varLenUint8(0).varLenUint8(0);
    int[] literals = distinct(r, 1 + r.nextInt(4), 256);
    BrotliBitWriter.PrefixCode literalCode = w.simplePrefixCode(256, literals);
    // A command of the first 128 uses the last distance; the others read a distance code
    int command = r.nextInt(r.nextBoolean() ? 128 : 704);
    w.simplePrefixCode(704, command);
    int distance = r.nextInt(r.nextBoolean() ? 16 : 64);
    w.simplePrefixCode(64, distance);
    int index = command * 4;
    int insertBits = Decode.CMD_LOOKUP[index] & 0xFF;
    int copyBits = Decode.CMD_LOOKUP[index] >> 8;
    int produced = 0;
    for (int c = 0; c < 64 && produced < mlen; c++) {
      // The command code takes no bits: its extra bits, the literals, and the distance's extra bits
      int insertExtra = smallValue(r, insertBits);
      int copyExtra = smallValue(r, copyBits);
      w.bits(insertBits, insertExtra).bits(copyBits, copyExtra);
      int insert = Decode.CMD_LOOKUP[index + 1] + insertExtra;
      for (int k = 0; k < insert; k++) {
        literalCode.write(w, literals[r.nextInt(literals.length)]);
      }
      produced += insert;
      if (produced >= mlen) {
        break;
      }
      if (command >= 128 && distance >= 16) {
        int distanceBits = 1 + ((distance - 16) >> 1);
        w.bits(distanceBits, smallValue(r, distanceBits));
      }
      produced += Decode.CMD_LOOKUP[index + 2] + copyExtra;
    }
  }

  private static int smallValue(Random r, int bits) {
    return bits == 0 ? 0 : r.nextInt(1 << Math.min(bits, 4));
  }

  private static byte[] randomBytes(Random r, int n) {
    byte[] b = new byte[n];
    r.nextBytes(b);
    return b;
  }

  private static int[] distinct(Random r, int n, int alphabetSize) {
    int[] s = new int[n];
    for (int i = 0; i < n; i++) {
      boolean again;
      do {
        s[i] = r.nextInt(alphabetSize);
        again = false;
        for (int j = 0; j < i; j++) {
          again |= s[j] == s[i];
        }
      } while (again);
    }
    return s;
  }

  /** What {@link #largeContextMapStream()} decompresses to. */
  static final byte[] LARGE_CONTEXT_MAP_OUTPUT = { 'x' };

  /**
   * A valid stream of one compressed meta-block with two context maps. The literal context map
   * selects among 256 trees and its prefix code, of 271 symbols, has codes of up to 15 bits, so
   * that its table takes 404 entries; the distance context map that follows has two trees, and the
   * smallest table, of 402 entries and an offset slot. The 256 literal prefix codes have one symbol
   * each, so the meta-block needs a literal tree group of more than 64Ki ints. The stream
   * decompresses to {@link #LARGE_CONTEXT_MAP_OUTPUT}.
   */
  static byte[] largeContextMapStream() {
    BrotliBitWriter w = new BrotliBitWriter().windowBits(16);
    w.metaBlockHeader(true, LARGE_CONTEXT_MAP_OUTPUT.length, false);
    // One block type of each kind, no postfix bits or direct distance codes, context mode LSB6
    w.varLenUint8(0).varLenUint8(0).varLenUint8(0).bits(2, 0).bits(4, 0).bits(2, 0);
    // 256 literal trees, and runs of zeros of up to 2^15 entries: an alphabet of 271 symbols
    w.varLenUint8(255).bits(1, 1).bits(4, 14);
    // Code lengths: 2 of 7 bits, 241 of 8, then in the last root entries 21 of 9 bits, one each of
    // 10 to 14 bits, and 2 of 15 bits, which need ten 2-entry and one 128-entry second level tables
    int[] lengths = new int[271];
    int s = 0;
    for (int[] run : new int[][] { { 7, 2 }, { 8, 241 }, { 9, 21 }, { 10, 1 }, { 11, 1 }, { 12, 1 },
      { 13, 1 }, { 14, 1 }, { 15, 2 } }) {
      for (int k = 0; k < run[1]; k++) {
        lengths[s++] = run[0];
      }
    }
    BrotliBitWriter.PrefixCode contextMapCode = w.complexPrefixCode(lengths);
    for (int i = 0; i < 64; i++) {
      // Every context of the one literal block type uses tree 0
      contextMapCode.write(w, 0);
    }
    // No inverse move-to-front transform; two distance trees, no runs, a one-symbol prefix code
    // whose four symbols take no bits; no inverse move-to-front transform
    w.bits(1, 0).varLenUint8(1).bits(1, 0);
    w.simplePrefixCode(2, 0);
    w.bits(1, 0);
    for (int t = 0; t < 256; t++) {
      w.simplePrefixCode(256, LARGE_CONTEXT_MAP_OUTPUT[0]);
    }
    // Command code 8: insert one literal and copy two bytes from the last distance; the literal
    // ends the meta-block. The command, its extra bits and the literal take no bits
    w.simplePrefixCode(704, 8);
    w.simplePrefixCode(64, 0);
    w.simplePrefixCode(64, 0);
    return w.toByteArray();
  }

  /** Whether Brotli4j's native library loads here; null if it does, otherwise why not. */
  public static String brotli4jUnavailable() {
    try {
      if (com.aayushatharva.brotli4j.Brotli4jLoader.isAvailable()) {
        return null;
      }
      return "Brotli4j native library not loaded: "
        + com.aayushatharva.brotli4j.Brotli4jLoader.getUnavailabilityCause();
    } catch (Throwable t) {
      return "Brotli4j native library not loaded: " + t;
    }
  }

  /** Compresses with Brotli4j at a quality and window. */
  public static byte[] brotli4jCompress(byte[] input, int quality, int window) throws IOException {
    com.aayushatharva.brotli4j.encoder.Encoder.Parameters p =
      new com.aayushatharva.brotli4j.encoder.Encoder.Parameters().setQuality(quality)
        .setWindow(window);
    return com.aayushatharva.brotli4j.encoder.Encoder.compress(input, p);
  }

  /**
   * Decompresses with Brotli4j's native decoder, with no bound on the output. Returns the output if
   * the decoder reports the end of a stream after reading all input it was given, and null if it
   * reports an error or needs more input, or fails. Bytes after the end of the stream are not
   * reported by the native decoder, so input with such bytes may decode here.
   */
  public static byte[] brotli4jDecompress(byte[] input) {
    com.aayushatharva.brotli4j.decoder.DirectDecompress d;
    try {
      d = com.aayushatharva.brotli4j.decoder.Decoder.decompress(input);
    } catch (IOException e) {
      return null;
    }
    if (d.getResultStatus() != com.aayushatharva.brotli4j.decoder.DecoderJNI.Status.DONE) {
      return null;
    }
    byte[] out = d.getDecompressedData();
    return out == null ? new byte[0] : out;
  }
}
