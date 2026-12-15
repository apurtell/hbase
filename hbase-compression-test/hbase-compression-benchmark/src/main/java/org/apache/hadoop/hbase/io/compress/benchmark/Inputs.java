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
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import org.apache.hadoop.hbase.HBaseConfiguration;
import org.apache.hadoop.hbase.HConstants;
import org.apache.hadoop.hbase.KeyValue;
import org.apache.hadoop.hbase.io.encoding.DataBlockEncoding;
import org.apache.hadoop.hbase.io.encoding.EncodedDataBlock;
import org.apache.hadoop.hbase.io.hfile.HFileContext;
import org.apache.hadoop.hbase.io.hfile.HFileContextBuilder;
import org.apache.hadoop.hbase.util.Bytes;
import org.apache.hadoop.io.WritableUtils;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Deterministic generation of the benchmark inputs. Nothing is downloaded and every generator uses
 * a fixed seed, so the bytes of each input are the same on every run and every machine.
 */
@InterfaceAudience.Private
public final class Inputs {

  /** Target size of an HFile data block, the default block size. */
  public static final int BLOCK_SIZE = 64 * 1024;
  /** Target size of the RPC cell block input. */
  public static final int CELL_BLOCK_SIZE = 4 * 1024;
  /** Target total size of the WAL values input. */
  public static final int WAL_VALUES_SIZE = 64 * 1024;

  private static final long SEED = 0x48426173654c5a4bL;

  /** One generated input. */
  public static final class Input {
    private final InputClass inputClass;
    private final byte[] data;
    private final int[] boundaries;

    Input(InputClass inputClass, byte[] data, int[] boundaries) {
      this.inputClass = inputClass;
      this.data = data;
      this.boundaries = boundaries;
    }

    public InputClass getInputClass() {
      return inputClass;
    }

    /** The bytes to compress. Callers must not modify the array. */
    public byte[] getData() {
      return data;
    }

    /**
     * Offsets of the records inside {@link #getData()}, with the end offset last, so record i is
     * [boundaries[i], boundaries[i + 1]). For WAL_VALUES the records are values, for RPC_CELL_BLOCK
     * they are cells with their length prefix. Other inputs have one record.
     */
    public int[] getBoundaries() {
      return boundaries;
    }

    public int getRecordCount() {
      return boundaries.length - 1;
    }
  }

  /** The size of the {@link InputClass#TINY} inputs. */
  static final int TINY_SIZE = 128;

  /** The variants generated so far of each input class, variant 0 first. */
  private static final Map<InputClass, List<Input>> CACHE = new EnumMap<>(InputClass.class);

  private Inputs() {
  }

  /** The input of a class: its variant 0. */
  public static Input get(InputClass inputClass) {
    return variants(inputClass, 1).get(0);
  }

  /**
   * The first {@code count} variants of an input class, variant 0 being {@link #get(InputClass)}.
   * The variants of a class are distinct inputs of the same kind, generated in sequence from the
   * same seeded source: successive HFile blocks of one file, the next values of the same WAL, the
   * next cell blocks of the same rows, more random bytes, or another record repeated. Benchmarks
   * that rotate through them keep the branch predictor from learning one input.
   */
  public static synchronized List<Input> variants(InputClass inputClass, int count) {
    if (count < 1) {
      throw new IllegalArgumentException("variants must be at least 1: " + count);
    }
    List<Input> list = CACHE.get(inputClass);
    if (list == null || list.size() < count) {
      list = generate(inputClass, count);
      CACHE.put(inputClass, list);
    }
    return list.subList(0, count);
  }

  /** The total uncompressed size of the first {@code count} variants of an input class. */
  public static long totalSize(InputClass inputClass, int count) {
    long total = 0;
    for (Input input : variants(inputClass, count)) {
      total += input.getData().length;
    }
    return total;
  }

  private static List<Input> generate(InputClass inputClass, int count) {
    List<Input> list = new ArrayList<>(count);
    switch (inputClass) {
      case BLOCK_KV:
      case BLOCK_FAST_DIFF: {
        CellSource source = new CellSource(new SplittableRandom(SEED + 1), false);
        for (int i = 0; i < count; i++) {
          byte[] block = dataBlock(source);
          list.add(whole(inputClass,
            inputClass == InputClass.BLOCK_KV
              ? block
              : encode(block, DataBlockEncoding.FAST_DIFF)));
        }
        break;
      }
      case WAL_VALUES: {
        CellSource source = new CellSource(new SplittableRandom(SEED + 2), true);
        for (int i = 0; i < count; i++) {
          list.add(walValues(source));
        }
        break;
      }
      case RPC_CELL_BLOCK: {
        CellSource source = new CellSource(new SplittableRandom(SEED + 3), true);
        for (int i = 0; i < count; i++) {
          list.add(cellBlock(source));
        }
        break;
      }
      case INCOMPRESSIBLE: {
        SplittableRandom rnd = new SplittableRandom(SEED + 4);
        for (int i = 0; i < count; i++) {
          byte[] b = new byte[BLOCK_SIZE];
          fill(rnd, b);
          list.add(whole(inputClass, b));
        }
        break;
      }
      case REPETITIVE: {
        for (int i = 0; i < count; i++) {
          // Variant 0 repeats user 1234; each further variant another user, same record length
          byte[] record =
            String.format(Locale.ROOT, "t042/u%010d,d:status,ACTIVE,1765500000000\n", 1234 + i)
              .getBytes(StandardCharsets.US_ASCII);
          byte[] b = new byte[BLOCK_SIZE];
          for (int j = 0; j < b.length; j++) {
            b[j] = record[j % record.length];
          }
          list.add(whole(inputClass, b));
        }
        break;
      }
      case TINY: {
        CellSource source = new CellSource(new SplittableRandom(SEED + 5), true);
        for (int i = 0; i < count; i++) {
          ByteArrayOutputStream baos = new ByteArrayOutputStream(TINY_SIZE + 4096);
          while (baos.size() < TINY_SIZE) {
            KeyValue kv = source.nextCell();
            baos.write(kv.getValueArray(), kv.getValueOffset(), kv.getValueLength());
          }
          list.add(whole(inputClass, Arrays.copyOf(baos.toByteArray(), TINY_SIZE)));
        }
        break;
      }
      default:
        throw new IllegalArgumentException(inputClass.toString());
    }
    return list;
  }

  private static Input whole(InputClass inputClass, byte[] data) {
    return new Input(inputClass, data, new int[] { 0, data.length });
  }

  private static void fill(SplittableRandom rnd, byte[] b) {
    for (int i = 0; i < b.length; i++) {
      b[i] = (byte) rnd.nextInt(256);
    }
  }

  /** The HFile context the block inputs are laid out for: HFile v3, with tags and mvcc. */
  static HFileContext blockLayoutContext() {
    return new HFileContextBuilder().withIncludesMvcc(true).withIncludesTags(true)
      .withBlockSize(BLOCK_SIZE).build();
  }

  /**
   * The next cells of the source, appended in the unencoded HFile v3 layout until the block reaches
   * the block size, as the writer finishes a block once its size reaches the configured block size.
   * Every cell is in the same family, as in a store file. The memstore timestamp is written as
   * zero, as it is in files written by a compaction.
   */
  static byte[] dataBlock(CellSource source) {
    ByteArrayOutputStream baos = new ByteArrayOutputStream(BLOCK_SIZE + 4096);
    DataOutputStream out = new DataOutputStream(baos);
    try {
      while (baos.size() < BLOCK_SIZE) {
        KeyValue kv = source.nextCell();
        out.write(kv.getBuffer(), kv.getOffset(), kv.getLength());
        out.writeShort(0);
        WritableUtils.writeVLong(out, 0);
        out.flush();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return baos.toByteArray();
  }

  /** Encodes an unencoded data block with a data block encoding, without the block header. */
  static byte[] encode(byte[] rawBlock, DataBlockEncoding encoding) {
    EncodedDataBlock block = new EncodedDataBlock(HBaseConfiguration.create(),
      encoding.getEncoder(), encoding, rawBlock, blockLayoutContext());
    byte[] withHeader = block.encodeData();
    return Arrays.copyOfRange(withHeader, HConstants.HFILEBLOCK_HEADER_SIZE, withHeader.length);
  }

  private static Input walValues(CellSource source) {
    ByteArrayOutputStream baos = new ByteArrayOutputStream(WAL_VALUES_SIZE + 4096);
    List<Integer> bounds = new ArrayList<>();
    bounds.add(0);
    while (baos.size() < WAL_VALUES_SIZE) {
      KeyValue kv = source.nextCell();
      baos.write(kv.getValueArray(), kv.getValueOffset(), kv.getValueLength());
      bounds.add(baos.size());
    }
    return new Input(InputClass.WAL_VALUES, baos.toByteArray(), toArray(bounds));
  }

  private static Input cellBlock(CellSource source) {
    ByteArrayOutputStream baos = new ByteArrayOutputStream(CELL_BLOCK_SIZE + 4096);
    DataOutputStream out = new DataOutputStream(baos);
    List<Integer> bounds = new ArrayList<>();
    bounds.add(0);
    try {
      while (baos.size() < CELL_BLOCK_SIZE) {
        KeyValue kv = source.nextCell();
        // KeyValueCodec framing: the serialized length, then the KeyValue without tags
        out.writeInt(kv.getLength());
        out.write(kv.getBuffer(), kv.getOffset(), kv.getLength());
        out.flush();
        bounds.add(baos.size());
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return new Input(InputClass.RPC_CELL_BLOCK, baos.toByteArray(), toArray(bounds));
  }

  private static int[] toArray(List<Integer> list) {
    int[] a = new int[list.size()];
    for (int i = 0; i < a.length; i++) {
      a[i] = list.get(i);
    }
    return a;
  }

  /** The kinds of value the generated columns hold. */
  private enum ValueKind {
    /** An 8-byte counter with a small value, as written by increments. */
    COUNTER,
    /** An 8-byte epoch millisecond timestamp. */
    EPOCH_MILLIS,
    /** A decimal number in ASCII. */
    DECIMAL,
    /** One of a few status strings. */
    STATUS,
    /** A short name made of words. */
    NAME,
    /** An e-mail address. */
    EMAIL,
    /** A JSON-like document of 150 to 1500 bytes. */
    DOCUMENT,
    /** Random bytes, 16 to 200 of them, as a hash, identifier or ciphertext would be. */
    RANDOM
  }

  /** A column: family, qualifier, kind of value, and how often a row has it. */
  private static final class Column {
    final byte[] family;
    final byte[] qualifier;
    final ValueKind kind;
    final double presence;

    Column(String family, String qualifier, ValueKind kind, double presence) {
      this.family = Bytes.toBytes(family);
      this.qualifier = Bytes.toBytes(qualifier);
      this.kind = kind;
      this.presence = presence;
    }
  }

  /**
   * The columns, in the order the cells of a row sort in. In multi-family mode they are spread over
   * three families; in single-family mode, for an HFile block, they all belong to family "d".
   */
  private static Column[] columns(boolean multiFamily) {
    String a = multiFamily ? "a" : "d";
    String x = multiFamily ? "x" : "d";
    List<Column> list = new ArrayList<>();
    list.add(new Column(a, "count", ValueKind.COUNTER, 0.9));
    list.add(new Column(a, "updated", ValueKind.EPOCH_MILLIS, 0.95));
    list.add(new Column("d", "email", ValueKind.EMAIL, 0.8));
    list.add(new Column("d", "name", ValueKind.NAME, 0.95));
    list.add(new Column("d", "score", ValueKind.DECIMAL, 0.7));
    list.add(new Column("d", "status", ValueKind.STATUS, 0.9));
    list.add(new Column(x, "blob", ValueKind.RANDOM, 0.5));
    list.add(new Column(x, "profile", ValueKind.DOCUMENT, 0.4));
    // Sort by family, then qualifier, the order cells of one row have in a store file
    list.sort((c1, c2) -> {
      int r = Bytes.compareTo(c1.family, c2.family);
      return r != 0 ? r : Bytes.compareTo(c1.qualifier, c2.qualifier);
    });
    return list.toArray(new Column[0]);
  }

  /** Generates rows of cells, in sorted order, from a seeded random source. */
  private static final class CellSource {
    private static final String[] SYLLABLES = { "ba", "co", "de", "fi", "ga", "hu", "ka", "lo",
      "ma", "ne", "po", "ra", "si", "ta", "vu", "xe", "yo", "zi", "an", "el", "or", "us" };
    private static final String[] STATUSES =
      { "ACTIVE", "ACTIVE", "ACTIVE", "INACTIVE", "PENDING", "SUSPENDED", "DELETED" };
    private static final String[] DOMAINS =
      { "example.com", "example.org", "mail.example.net", "corp.example.com" };

    private final SplittableRandom rnd;
    private final Column[] columns;
    private final String[] words;
    private final int tenant;
    private final ArrayDeque<KeyValue> pending = new ArrayDeque<>();
    private long rowId;
    private long ts;

    CellSource(SplittableRandom rnd, boolean multiFamily) {
      this.rnd = rnd;
      this.columns = columns(multiFamily);
      this.words = new String[512];
      for (int i = 0; i < words.length; i++) {
        StringBuilder sb = new StringBuilder();
        int n = 1 + rnd.nextInt(4);
        for (int j = 0; j < n; j++) {
          sb.append(SYLLABLES[rnd.nextInt(SYLLABLES.length)]);
        }
        words[i] = sb.toString();
      }
      this.tenant = rnd.nextInt(1000);
      this.rowId = 1_000_000L + rnd.nextInt(1_000_000);
      this.ts = 1_765_500_000_000L;
    }

    /** The next cell, in sorted order, starting a new row when the current one is used up. */
    KeyValue nextCell() {
      while (pending.isEmpty()) {
        pending.addAll(nextRow());
      }
      return pending.removeFirst();
    }

    List<KeyValue> nextRow() {
      rowId += 1 + rnd.nextInt(7);
      ts += rnd.nextInt(2000);
      byte[] row = Bytes.toBytes(String.format("t%03d/u%010d", tenant, rowId));
      List<KeyValue> cells = new ArrayList<>(columns.length);
      for (Column c : columns) {
        if (rnd.nextDouble() < c.presence) {
          // Most cells of a row are written together; a few were updated later
          long cellTs = rnd.nextInt(10) == 0 ? ts + rnd.nextInt(100_000) : ts;
          cells.add(
            new KeyValue(row, c.family, c.qualifier, cellTs, KeyValue.Type.Put, value(c.kind)));
        }
      }
      return cells;
    }

    /** A word, skewed so that some words are much more common than others. */
    private String word() {
      double u = rnd.nextDouble();
      return words[(int) (u * u * u * words.length)];
    }

    private String sentence(int minLength) {
      StringBuilder sb = new StringBuilder();
      while (sb.length() < minLength) {
        if (sb.length() > 0) {
          sb.append(' ');
        }
        sb.append(word());
      }
      return sb.toString();
    }

    private byte[] value(ValueKind kind) {
      switch (kind) {
        case COUNTER:
          return Bytes.toBytes((long) rnd.nextInt(100_000));
        case EPOCH_MILLIS:
          return Bytes.toBytes(ts - rnd.nextInt(86_400_000));
        case DECIMAL:
          return Bytes.toBytes(rnd.nextInt(10_000) + "." + rnd.nextInt(100));
        case STATUS:
          return Bytes.toBytes(STATUSES[rnd.nextInt(STATUSES.length)]);
        case NAME: {
          String w1 = word();
          String w2 = word();
          return Bytes.toBytes(Character.toUpperCase(w1.charAt(0)) + w1.substring(1) + " "
            + Character.toUpperCase(w2.charAt(0)) + w2.substring(1));
        }
        case EMAIL:
          return Bytes.toBytes(
            word() + "." + word() + rnd.nextInt(1000) + "@" + DOMAINS[rnd.nextInt(DOMAINS.length)]);
        case DOCUMENT: {
          int target = 150 + rnd.nextInt(1350);
          StringBuilder sb = new StringBuilder();
          sb.append("{\"id\":").append(rowId).append(",\"version\":").append(rnd.nextInt(20))
            .append(",\"tags\":[\"").append(word()).append("\",\"").append(word())
            .append("\"],\"attributes\":{");
          int n = 0;
          while (sb.length() < target - 40) {
            if (n++ > 0) {
              sb.append(',');
            }
            sb.append('"').append(word()).append("\":");
            if (rnd.nextBoolean()) {
              sb.append(rnd.nextInt(100_000));
            } else {
              sb.append('"').append(sentence(8 + rnd.nextInt(60))).append('"');
            }
          }
          sb.append("},\"active\":").append(rnd.nextBoolean()).append('}');
          return Bytes.toBytes(sb.toString());
        }
        case RANDOM: {
          byte[] b = new byte[16 + rnd.nextInt(185)];
          fill(rnd, b);
          return b;
        }
        default:
          throw new IllegalArgumentException(kind.toString());
      }
    }
  }
}
