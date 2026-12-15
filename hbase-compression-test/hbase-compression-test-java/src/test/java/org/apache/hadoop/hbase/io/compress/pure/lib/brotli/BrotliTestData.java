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
  static byte[] brotli4jDecompress(byte[] input) {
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
