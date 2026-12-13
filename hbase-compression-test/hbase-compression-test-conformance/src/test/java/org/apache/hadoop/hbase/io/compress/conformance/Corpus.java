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

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import org.apache.hadoop.hbase.HBaseConfiguration;
import org.apache.hadoop.hbase.HConstants;
import org.apache.hadoop.hbase.KeyValue;
import org.apache.hadoop.hbase.codec.Codec;
import org.apache.hadoop.hbase.codec.KeyValueCodecWithTags;
import org.apache.hadoop.hbase.io.encoding.DataBlockEncoding;
import org.apache.hadoop.hbase.io.encoding.EncodedDataBlock;
import org.apache.hadoop.hbase.io.hfile.HFileContext;
import org.apache.hadoop.hbase.io.hfile.HFileContextBuilder;
import org.apache.hadoop.io.WritableUtils;

/**
 * The conformance corpus: named inputs generated in code, deterministically. Every generator uses a
 * fixed seed and nothing depends on the clock, the locale, the default charset or the host, so
 * every item has the same bytes on every run and every machine. The one input not generated is a
 * snapshot of an Apache-licensed text file from this repository, kept in the test resources.
 * <p>
 * The name, length and SHA-256 of every item are recorded in
 * {@code conformance/corpus-manifest.tsv} in the test resources, and {@link TestCorpus} checks the
 * generated corpus against it, so a change to any generator is noticed. The golden vectors depend
 * on the corpus being stable.
 * <p>
 * The items fall into groups, given by {@link Group}:
 * <ul>
 * <li>sizes around every framing and buffer boundary of the block streams, filled with mixed data
 * (prefixes of one generated stream);</li>
 * <li>content classes: empty, one byte, zeros, one repeated byte, short and long period repeats,
 * uniformly random, low entropy, skewed, text;</li>
 * <li>HBase-shaped data: HFile data blocks with and without tags and with data block encodings, WAL
 * values and edits, RPC cell blocks;</li>
 * <li>format edge cases: matches at the largest offsets of each format, long matches,
 * incompressible stretches, inputs that lead Zstandard to each block type and sequence mode, and
 * bzip2 run-length and block-size cases.</li>
 * </ul>
 */
public final class Corpus {

  /** Groups of items, used to choose items for a surface or a codec. */
  public enum Group {
    /** Sizes around the framing and buffer boundaries of the block streams. */
    BOUNDARY,
    /** Content classes. */
    CONTENT,
    /** Data shaped like what HBase compresses. */
    HBASE,
    /** Edge cases of the compressed formats. */
    FORMAT,
    /** bzip2 block size boundaries, for the bzip2 codecs only. */
    BZIP2
  }

  /** One item of the corpus. */
  public static final class Item {
    private final String name;
    private final Group group;
    private final String description;
    private final byte[] data;
    private final int[] records;

    Item(String name, Group group, String description, byte[] data, int[] records) {
      this.name = name;
      this.group = group;
      this.description = description;
      this.data = data;
      this.records = records;
    }

    public String getName() {
      return name;
    }

    public Group getGroup() {
      return group;
    }

    public String getDescription() {
      return description;
    }

    /** The bytes. Callers must not modify the array. */
    public byte[] getData() {
      return data;
    }

    public int length() {
      return data.length;
    }

    /**
     * Where the item splits into records, for the surfaces that compress a sequence of values or
     * cells: offsets with the end last, so record i is [r[i], r[i + 1]). Items made of values or
     * cells use their natural boundaries. Other items are cut into records of a fixed cycle of
     * sizes, from zero bytes to more than the codec buffer size.
     */
    public int[] getRecords() {
      return records;
    }

    public String sha256() {
      return Corpus.sha256(data);
    }

    @Override
    public String toString() {
      return name;
    }
  }

  /** The default buffer size of the block stream codecs. */
  public static final int DEFAULT_BUFFER = 256 * 1024;
  /** The non-default buffer size the suite also uses. */
  public static final int SMALL_BUFFER = 64 * 1024;

  /** Record sizes for items that have no natural records: zero, small, and larger than a chunk. */
  private static final int[] RECORD_CYCLE =
    { 37, 0, 1, 900, 4096, 65536 + 5, 13, 250_000, 2, 30_000 };

  static final long SEED = 0x436f6e666f726d4cL;

  /**
   * A byte for byte copy of hbase-common/src/main/resources/hbase-default.xml as of Apache HBase
   * commit 028de4a4366, kept as a fixture so that the corpus does not change when that file does.
   */
  private static final String TEXT_RESOURCE = "/conformance/text/hbase-default-snapshot.xml";

  private static Map<String, Item> items;

  private Corpus() {
  }

  /** All items, in a fixed order. */
  public static synchronized List<Item> all() {
    if (items == null) {
      items = Collections.unmodifiableMap(generate());
    }
    return new ArrayList<>(items.values());
  }

  public static Item get(String name) {
    all();
    Item item = items.get(name);
    if (item == null) {
      throw new IllegalArgumentException("No corpus item " + name);
    }
    return item;
  }

  /** The largest input size the block streams pass to a compressor at once, for a codec. */
  static int maxInput(int bufferSize, int overhead) {
    return bufferSize - overhead;
  }

  /** The sizes around block stream boundaries. */
  static int[] boundarySizes() {
    List<Integer> sizes = new ArrayList<>();
    for (int n : new int[] { 0, 1, 2, 3, 4, 5, 7, 8, 15, 16, 17, 31, 32, 33, 63, 64, 65, 255, 256,
      257, 4095, 4096, 4097 }) {
      sizes.add(n);
    }
    // Centers: the buffer sizes; the format block sizes (64 KiB for Snappy fragments and the LZ4
    // window, 128 KiB for Zstandard blocks); and the largest input each codec's block stream
    // passes to its compressor at once, which is the buffer size less the codec's compression
    // overhead: buffer / 6 + 32 for the Java, aircompressor, xerial, lz4-java and Hadoop Snappy
    // codecs; buffer / 255 + 16 for Hadoop's LZ4 codec; and the Zstandard compress bound less the
    // buffer for zstd-jni.
    int[] centers = { SMALL_BUFFER, DEFAULT_BUFFER, 128 * 1024, //
      maxInput(SMALL_BUFFER, SMALL_BUFFER / 6 + 32), //
      maxInput(DEFAULT_BUFFER, DEFAULT_BUFFER / 6 + 32), //
      maxInput(SMALL_BUFFER, SMALL_BUFFER / 255 + 16), //
      maxInput(DEFAULT_BUFFER, DEFAULT_BUFFER / 255 + 16), //
      maxInput(SMALL_BUFFER, zstdBoundOverhead(SMALL_BUFFER)), //
      maxInput(DEFAULT_BUFFER, zstdBoundOverhead(DEFAULT_BUFFER)) };
    for (int c : centers) {
      for (int d = -1; d <= 1; d++) {
        if (!sizes.contains(c + d)) {
          sizes.add(c + d);
        }
      }
    }
    // Two and a bit chunks of the default stream
    int m = maxInput(DEFAULT_BUFFER, DEFAULT_BUFFER / 6 + 32);
    sizes.add(2 * m);
    sizes.add(2 * m + 1);
    // Many chunks
    sizes.add(1_000_000);
    Collections.sort(sizes);
    int[] a = new int[sizes.size()];
    for (int i = 0; i < a.length; i++) {
      a[i] = sizes.get(i);
    }
    return a;
  }

  /** ZSTD_compressBound(n) - n, as zstd-jni's codec computes its compression overhead. */
  static int zstdBoundOverhead(int n) {
    int margin = n < (128 << 10) ? ((128 << 10) - n) >> 11 : 0;
    return (n >> 8) + margin;
  }

  private static Map<String, Item> generate() {
    Map<String, Item> map = new LinkedHashMap<>();
    // Boundary sizes, as prefixes of one stream of mixed data
    int[] sizes = boundarySizes();
    byte[] mixed = mixed(sizes[sizes.length - 1], SEED);
    for (int size : sizes) {
      String name = size == 0 ? "empty" : size == 1 ? "one-byte" : "mixed-" + size;
      add(map, name, Group.BOUNDARY,
        size == 0 ? "No bytes"
          : size == 1 ? "One byte"
          : "The first " + size + " bytes of mixed text, records, runs and random bytes",
        Arrays.copyOf(mixed, size));
    }

    // Content classes
    add(map, "zeros-300k", Group.CONTENT, "300 KiB of zero bytes, more than one chunk",
      new byte[300 * 1024]);
    add(map, "byte-0x61-100k", Group.CONTENT, "100 KiB of one repeated byte",
      fill(new byte[100 * 1024], (byte) 0x61));
    add(map, "period-3-64k", Group.CONTENT, "A 3 byte pattern repeated to 64 KiB",
      periodic(64 * 1024, 3, SEED + 1));
    add(map, "period-7-64k", Group.CONTENT, "A 7 byte pattern repeated to 64 KiB",
      periodic(64 * 1024, 7, SEED + 2));
    add(map, "period-251-128k", Group.CONTENT, "A 251 byte random pattern repeated to 128 KiB",
      periodic(128 * 1024, 251, SEED + 3));
    add(map, "period-4093-256k", Group.CONTENT, "A 4093 byte random pattern repeated to 256 KiB",
      periodic(256 * 1024, 4093, SEED + 4));
    add(map, "period-70000-300k", Group.CONTENT,
      "A 70000 byte random pattern repeated to 300 KiB: repeats beyond a 64 KiB window",
      periodic(300 * 1024, 70000, SEED + 5));
    add(map, "random-128k", Group.CONTENT, "128 KiB of uniformly random bytes",
      random(128 * 1024, SEED + 6));
    add(map, "random-300k", Group.CONTENT, "300 KiB of uniformly random bytes, more than one chunk",
      random(300 * 1024, SEED + 7));
    add(map, "symbols-4-256k", Group.CONTENT, "256 KiB of random bytes from 4 symbols",
      symbols(256 * 1024, 4, SEED + 8));
    add(map, "symbols-16-128k", Group.CONTENT, "128 KiB of random bytes from 16 symbols",
      symbols(128 * 1024, 16, SEED + 9));
    add(map, "skewed-256k", Group.CONTENT, "256 KiB of bytes with a steeply skewed distribution",
      skewed(256 * 1024, SEED + 10));
    byte[] text = text();
    add(map, "text-hbase-default", Group.CONTENT,
      "hbase-default.xml from this repository, a snapshot kept in the test resources", text);
    add(map, "text-tiled-1m", Group.CONTENT,
      "The text tiled to 1 MiB: repeats at a distance of about 100 KiB", tile(text, 1 << 20));

    // HBase-shaped data
    byte[] blockTags = dataBlock(true, SEED + 11);
    add(map, "hfile-block-tags", Group.HBASE,
      "An unencoded HFile v3 data block of about 64 KiB, cells with tags and memstore timestamps",
      blockTags);
    byte[] blockNoTags = dataBlock(false, SEED + 12);
    add(map, "hfile-block-notags", Group.HBASE,
      "An unencoded HFile data block of about 64 KiB, cells without tags", blockNoTags);
    add(map, "hfile-block-fast-diff", Group.HBASE,
      "The cells of hfile-block-notags with the FAST_DIFF data block encoding",
      encode(blockNoTags, DataBlockEncoding.FAST_DIFF, false));
    add(map, "hfile-block-prefix", Group.HBASE,
      "The cells of hfile-block-tags with the PREFIX data block encoding",
      encode(blockTags, DataBlockEncoding.PREFIX, true));
    add(map, "hfile-block-large-cells", Group.HBASE,
      "An HFile data block holding a few cells with values of 40 to 300 KiB, larger than a chunk",
      largeCellBlock(SEED + 13));
    addRecords(map, "wal-values", Group.HBASE,
      "About 64 KiB of cell values, as WAL value compression sees them, with their boundaries",
      walValues(SEED + 14));
    addRecords(map, "wal-edit-cells", Group.HBASE,
      "Cells of WAL edits over three families, with tags, in KeyValueCodecWithTags framing",
      cellBlock(64 * 1024, true, SEED + 15));
    addRecords(map, "rpc-cellblock-4k", Group.HBASE,
      "An RPC cell block of about 4 KiB, cells over three families in KeyValueCodec framing",
      cellBlock(4 * 1024, false, SEED + 16));
    addRecords(map, "rpc-cellblock-256k", Group.HBASE,
      "An RPC cell block of about 256 KiB in KeyValueCodec framing",
      cellBlock(256 * 1024, false, SEED + 17));

    // Format edge cases
    for (int distance : new int[] { 49151, 49152, 65471, 65535, 65536, 131072, 200000 }) {
      add(map, "probe-" + distance, Group.FORMAT, "A 32 byte random probe, zeros, then the probe"
        + " again " + distance + " bytes after the first", probe(distance, SEED + 18));
    }
    add(map, "repeat-random-32k-x8", Group.FORMAT,
      "32 KiB of random bytes repeated 8 times: long matches of non-zero bytes",
      tile(random(32 * 1024, SEED + 19), 256 * 1024));
    add(map, "alternating-512k", Group.FORMAT,
      "64 KiB stretches of random bytes and of text, alternating: stored and compressed blocks",
      alternating(512 * 1024, text, SEED + 20));
    add(map, "zstd-tiny-text", Group.FORMAT,
      "47 bytes of text: predefined entropy tables and raw literals", Arrays.copyOf(text, 47));
    add(map, "zstd-same-sequences-64k", Group.FORMAT,
      "16 byte units of 4 random bytes and 12 repeated bytes: identical sequences (RLE modes)",
      sameSequences(64 * 1024, SEED + 21));
    add(map, "zstd-literals-skewed-64k", Group.FORMAT,
      "Skewed bytes with few matches: Huffman-compressed literals", skewed(64 * 1024, SEED + 22));
    add(map, "bzip2-runs-256k", Group.FORMAT,
      "Runs of random bytes with lengths cycling from 1 to 300: every bzip2 run-length case",
      runs(256 * 1024, SEED + 23));
    add(map, "bzip2-repetitive-1m", Group.FORMAT,
      "A 10 byte pattern repeated to 1 MiB, which bzip2's main block sort hands to its fallback",
      periodic(1 << 20, 10, SEED + 24));
    add(map, "bzip2-small-9999", Group.FORMAT,
      "9999 bytes of a short period, under bzip2's threshold for the fallback sort",
      periodic(9999, 5, SEED + 25));

    // bzip2 block boundaries: bzip2 cuts a block at 100000 * blockSize - 19 bytes after its first
    // run-length stage, which leaves data without runs of four equal bytes unchanged
    for (int blockSize : new int[] { 1, 9 }) {
      int limit = 100_000 * blockSize - 19;
      for (int d = -1; d <= 1; d++) {
        add(map, "bzip2-block" + blockSize + "-" + (limit + d), Group.BZIP2,
          "Random bytes without runs, " + (limit + d) + " bytes, around the end of a bzip2 block"
            + " at block size " + blockSize,
          noRuns(limit + d, SEED + 26));
      }
    }
    return map;
  }

  private static void add(Map<String, Item> map, String name, Group group, String description,
    byte[] data) {
    if (map.containsKey(name)) {
      throw new IllegalStateException("Duplicate corpus item " + name);
    }
    map.put(name, new Item(name, group, description, data, cycleRecords(data.length)));
  }

  private static void addRecords(Map<String, Item> map, String name, Group group,
    String description, Records records) {
    map.put(name, new Item(name, group, description, records.data, records.bounds));
  }

  private static int[] cycleRecords(int length) {
    List<Integer> bounds = new ArrayList<>();
    bounds.add(0);
    int pos = 0;
    for (int i = 0; pos < length; i++) {
      pos = Math.min(length, pos + RECORD_CYCLE[i % RECORD_CYCLE.length]);
      bounds.add(pos);
    }
    return toArray(bounds);
  }

  /** Bytes with their record boundaries. */
  private static final class Records {
    final byte[] data;
    final int[] bounds;

    Records(byte[] data, int[] bounds) {
      this.data = data;
      this.bounds = bounds;
    }
  }

  // Generators

  static byte[] fill(byte[] b, byte v) {
    Arrays.fill(b, v);
    return b;
  }

  static byte[] random(int size, long seed) {
    SplittableRandom rnd = new SplittableRandom(seed);
    byte[] b = new byte[size];
    for (int i = 0; i < size; i++) {
      b[i] = (byte) rnd.nextInt(256);
    }
    return b;
  }

  static byte[] periodic(int size, int period, long seed) {
    byte[] pattern = random(period, seed);
    return tile(pattern, size);
  }

  static byte[] tile(byte[] pattern, int size) {
    byte[] b = new byte[size];
    for (int i = 0; i < size; i += pattern.length) {
      System.arraycopy(pattern, 0, b, i, Math.min(pattern.length, size - i));
    }
    return b;
  }

  static byte[] symbols(int size, int count, long seed) {
    SplittableRandom rnd = new SplittableRandom(seed);
    byte[] alphabet = random(count, seed + 1000);
    byte[] b = new byte[size];
    for (int i = 0; i < size; i++) {
      b[i] = alphabet[rnd.nextInt(count)];
    }
    return b;
  }

  /** Bytes whose values follow a steep power law: a few values are very common. */
  static byte[] skewed(int size, long seed) {
    SplittableRandom rnd = new SplittableRandom(seed);
    byte[] b = new byte[size];
    for (int i = 0; i < size; i++) {
      double u = rnd.nextDouble();
      b[i] = (byte) (u * u * u * u * 256);
    }
    return b;
  }

  /** Random bytes with no two neighbors equal, so no runs. */
  static byte[] noRuns(int size, long seed) {
    SplittableRandom rnd = new SplittableRandom(seed);
    byte[] b = new byte[size];
    for (int i = 0; i < size; i++) {
      int v = rnd.nextInt(255);
      if (i > 0 && v >= (b[i - 1] & 0xff)) {
        v++;
      }
      b[i] = (byte) v;
    }
    return b;
  }

  /** Runs of random byte values with lengths cycling through 1 to 300. */
  static byte[] runs(int size, long seed) {
    SplittableRandom rnd = new SplittableRandom(seed);
    byte[] b = new byte[size];
    int pos = 0;
    for (int len = 1; pos < size; len = len % 300 + 1) {
      byte v = (byte) rnd.nextInt(256);
      int n = Math.min(len, size - pos);
      Arrays.fill(b, pos, pos + n, v);
      pos += n;
    }
    return b;
  }

  /** A probe, zeros, the probe again at the given distance, then a few zeros. */
  static byte[] probe(int distance, long seed) {
    byte[] probe = random(32, seed);
    byte[] b = new byte[distance + probe.length + 1000];
    System.arraycopy(probe, 0, b, 0, probe.length);
    System.arraycopy(probe, 0, b, distance, probe.length);
    return b;
  }

  /** Units of 16 bytes: 4 random bytes, then the same 12 bytes in every unit. */
  static byte[] sameSequences(int size, long seed) {
    SplittableRandom rnd = new SplittableRandom(seed);
    byte[] constant = random(12, seed + 1);
    byte[] b = new byte[size];
    for (int i = 0; i < size; i += 16) {
      for (int j = 0; j < 4 && i + j < size; j++) {
        b[i + j] = (byte) rnd.nextInt(256);
      }
      System.arraycopy(constant, 0, b, i + 4, Math.max(0, Math.min(12, size - i - 4)));
    }
    return b;
  }

  static byte[] alternating(int size, byte[] text, long seed) {
    byte[] random = random(size, seed);
    byte[] tiled = tile(text, size);
    byte[] b = new byte[size];
    for (int i = 0; i < size; i++) {
      b[i] = ((i >> 16) & 1) == 0 ? random[i] : tiled[i];
    }
    return b;
  }

  /**
   * Mixed data: generated text, serialized cells, runs of one byte, and random bytes, in segments
   * of varying length.
   */
  static byte[] mixed(int size, long seed) {
    SplittableRandom rnd = new SplittableRandom(seed);
    CellGenerator cells = new CellGenerator(new SplittableRandom(seed + 1), true, false);
    ByteArrayOutputStream out = new ByteArrayOutputStream(size + 8192);
    while (out.size() < size) {
      switch (rnd.nextInt(4)) {
        case 0: {
          byte[] t = cells.text(200 + rnd.nextInt(4000)).getBytes(StandardCharsets.US_ASCII);
          out.write(t, 0, t.length);
          break;
        }
        case 1: {
          int n = 1 + rnd.nextInt(40);
          for (int i = 0; i < n; i++) {
            KeyValue kv = cells.nextCell();
            out.write(kv.getBuffer(), kv.getOffset(), kv.getLength());
          }
          break;
        }
        case 2: {
          int n = 4 + rnd.nextInt(300);
          byte v = (byte) rnd.nextInt(256);
          for (int i = 0; i < n; i++) {
            out.write(v);
          }
          break;
        }
        default: {
          int n = 1 + rnd.nextInt(600);
          for (int i = 0; i < n; i++) {
            out.write(rnd.nextInt(256));
          }
          break;
        }
      }
    }
    return Arrays.copyOf(out.toByteArray(), size);
  }

  static byte[] text() {
    try (InputStream in = Corpus.class.getResourceAsStream(TEXT_RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException("Missing test resource " + TEXT_RESOURCE);
      }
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

  /** The HFile context of the block inputs: HFile v3 with memstore timestamps. */
  static HFileContext blockContext(boolean withTags) {
    return new HFileContextBuilder().withIncludesMvcc(true).withIncludesTags(withTags)
      .withBlockSize(64 * 1024).build();
  }

  /**
   * Cells appended in the unencoded HFile layout until the block reaches 64 KiB, as the writer
   * finishes a block once it reaches the block size. Every cell is in one family, as in a store
   * file. The memstore timestamp is written as zero, as in files written by a compaction.
   */
  static byte[] dataBlock(boolean withTags, long seed) {
    CellGenerator source = new CellGenerator(new SplittableRandom(seed), false, withTags);
    ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024 + 4096);
    DataOutputStream out = new DataOutputStream(baos);
    try {
      while (baos.size() < 64 * 1024) {
        writeBlockCell(out, source.nextCell(), withTags);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return baos.toByteArray();
  }

  /**
   * Writes a cell as the unencoded block layout has it: key length, value length, key, value, then,
   * in a file with tags, the tags length and the tags, even when there are none, then the memstore
   * timestamp.
   */
  private static void writeBlockCell(DataOutputStream out, KeyValue kv, boolean withTags)
    throws IOException {
    out.writeInt(kv.getKeyLength());
    out.writeInt(kv.getValueLength());
    out.write(kv.getBuffer(), kv.getKeyOffset(), kv.getKeyLength());
    out.write(kv.getValueArray(), kv.getValueOffset(), kv.getValueLength());
    if (withTags) {
      out.writeShort(kv.getTagsLength());
      out.write(kv.getTagsArray(), kv.getTagsOffset(), kv.getTagsLength());
    }
    WritableUtils.writeVLong(out, 0);
    out.flush();
  }

  static byte[] largeCellBlock(long seed) {
    SplittableRandom rnd = new SplittableRandom(seed);
    CellGenerator text = new CellGenerator(new SplittableRandom(seed + 1), false, false);
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(baos);
    int[] sizes = { 40 * 1024, 300 * 1024, 100 * 1024, 70 * 1024 };
    try {
      for (int i = 0; i < sizes.length; i++) {
        byte[] value;
        if (i % 2 == 0) {
          value = Arrays.copyOf(text.text(sizes[i]).getBytes(StandardCharsets.US_ASCII), sizes[i]);
        } else {
          value = random(sizes[i], rnd.nextLong());
        }
        KeyValue kv = new KeyValue(("row" + i).getBytes(StandardCharsets.US_ASCII),
          "d".getBytes(StandardCharsets.US_ASCII), "doc".getBytes(StandardCharsets.US_ASCII),
          1_765_500_000_000L + i, KeyValue.Type.Put, value);
        writeBlockCell(out, kv, false);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return baos.toByteArray();
  }

  /** Encodes an unencoded data block with a data block encoding, without the block header. */
  static byte[] encode(byte[] rawBlock, DataBlockEncoding encoding, boolean withTags) {
    EncodedDataBlock block = new EncodedDataBlock(HBaseConfiguration.create(),
      encoding.getEncoder(), encoding, rawBlock, blockContext(withTags));
    byte[] withHeader = block.encodeData();
    return Arrays.copyOfRange(withHeader, HConstants.HFILEBLOCK_HEADER_SIZE, withHeader.length);
  }

  private static Records walValues(long seed) {
    CellGenerator source = new CellGenerator(new SplittableRandom(seed), true, false);
    ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024 + 4096);
    List<Integer> bounds = new ArrayList<>();
    bounds.add(0);
    while (baos.size() < 64 * 1024) {
      KeyValue kv = source.nextCell();
      baos.write(kv.getValueArray(), kv.getValueOffset(), kv.getValueLength());
      bounds.add(baos.size());
    }
    return new Records(baos.toByteArray(), toArray(bounds));
  }

  /**
   * Cells of a few rows over three families, as encoded by KeyValueCodec, or KeyValueCodecWithTags
   * for cells with tags, until the given size is reached. Records are the encoded cells.
   */
  private static Records cellBlock(int size, boolean withTags, long seed) {
    CellGenerator source = new CellGenerator(new SplittableRandom(seed), true, withTags);
    ByteArrayOutputStream baos = new ByteArrayOutputStream(size + 4096);
    List<Integer> bounds = new ArrayList<>();
    bounds.add(0);
    try {
      Codec.Encoder encoder = withTags
        ? new KeyValueCodecWithTags().getEncoder(baos)
        : new org.apache.hadoop.hbase.codec.KeyValueCodec().getEncoder(baos);
      // The KeyValue encoders write straight through to the stream; flush() ends the encoder
      while (baos.size() < size) {
        encoder.write(source.nextCell());
        bounds.add(baos.size());
      }
      encoder.flush();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return new Records(baos.toByteArray(), toArray(bounds));
  }

  private static int[] toArray(List<Integer> list) {
    int[] a = new int[list.size()];
    for (int i = 0; i < a.length; i++) {
      a[i] = list.get(i);
    }
    return a;
  }

  /** Items of the given groups, in corpus order. */
  public static List<Item> select(Set<Group> groups) {
    List<Item> list = new ArrayList<>();
    for (Item item : all()) {
      if (groups.contains(item.getGroup())) {
        list.add(item);
      }
    }
    return list;
  }

  /** Items of every group except the bzip2 block boundaries. */
  public static List<Item> blockStreamItems() {
    return select(EnumSet.of(Group.BOUNDARY, Group.CONTENT, Group.HBASE, Group.FORMAT));
  }

  public static String sha256(byte[] data) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] d = md.digest(data);
      StringBuilder sb = new StringBuilder(64);
      for (byte b : d) {
        sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
      }
      return sb.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
