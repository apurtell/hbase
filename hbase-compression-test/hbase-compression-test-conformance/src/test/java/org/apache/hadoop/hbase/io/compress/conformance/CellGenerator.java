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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import org.apache.hadoop.hbase.ArrayBackedTag;
import org.apache.hadoop.hbase.KeyValue;
import org.apache.hadoop.hbase.Tag;
import org.apache.hadoop.hbase.util.Bytes;

/**
 * Generates rows of cells, in sorted order, from a seeded random source, with row, family,
 * qualifier and value distributions like those of a typical table: row keys with a long shared
 * prefix, timestamps that mostly agree within a row, and values of mixed types and sizes (counters,
 * epoch timestamps, short decimals, status strings, names and e-mail addresses made of words,
 * JSON-like documents of 150 to 1500 bytes, and random byte strings of 16 to 200 bytes). The words
 * come from a generated vocabulary with a skewed frequency.
 * <p>
 * Every choice comes from the given {@link SplittableRandom}, and text is formatted with
 * {@link Locale#ROOT}, so the cells are the same on every run and every host.
 */
final class CellGenerator {

  /** The kinds of value the generated columns hold. */
  private enum ValueKind {
    COUNTER,
    EPOCH_MILLIS,
    DECIMAL,
    STATUS,
    NAME,
    EMAIL,
    DOCUMENT,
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

  private static final String[] SYLLABLES = { "ba", "co", "de", "fi", "ga", "hu", "ka", "lo", "ma",
    "ne", "po", "ra", "si", "ta", "vu", "xe", "yo", "zi", "an", "el", "or", "us" };
  private static final String[] STATUSES =
    { "ACTIVE", "ACTIVE", "ACTIVE", "INACTIVE", "PENDING", "SUSPENDED", "DELETED" };
  private static final String[] DOMAINS =
    { "example.com", "example.org", "mail.example.net", "corp.example.com" };

  private final SplittableRandom rnd;
  private final Column[] columns;
  private final String[] words;
  private final int tenant;
  private final boolean withTags;
  private final ArrayDeque<KeyValue> pending = new ArrayDeque<>();
  private long rowId;
  private long ts;

  /**
   * @param rnd         the source of every choice
   * @param multiFamily whether the columns are spread over three families, as in a WAL edit or an
   *                    RPC, rather than all in one family, as in a store file
   * @param withTags    whether cells carry tags (a TTL tag on some cells and an ACL-like tag on
   *                    others), as cells of tables with per-cell TTLs or visibility do
   */
  CellGenerator(SplittableRandom rnd, boolean multiFamily, boolean withTags) {
    this.rnd = rnd;
    this.columns = columns(multiFamily);
    this.withTags = withTags;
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

  /** The next cell, in sorted order, starting a new row when the current one is used up. */
  KeyValue nextCell() {
    while (pending.isEmpty()) {
      pending.addAll(nextRow());
    }
    return pending.removeFirst();
  }

  private List<KeyValue> nextRow() {
    rowId += 1 + rnd.nextInt(7);
    ts += rnd.nextInt(2000);
    byte[] row = Bytes.toBytes(String.format(Locale.ROOT, "t%03d/u%010d", tenant, rowId));
    List<KeyValue> cells = new ArrayList<>(columns.length);
    for (Column c : columns) {
      if (rnd.nextDouble() < c.presence) {
        // Most cells of a row are written together; a few were updated later
        long cellTs = rnd.nextInt(10) == 0 ? ts + rnd.nextInt(100_000) : ts;
        byte[] value = value(c.kind);
        if (withTags) {
          cells.add(
            new KeyValue(row, c.family, c.qualifier, cellTs, KeyValue.Type.Put, value, tags()));
        } else {
          cells.add(new KeyValue(row, c.family, c.qualifier, cellTs, KeyValue.Type.Put, value));
        }
      }
    }
    return cells;
  }

  private List<Tag> tags() {
    List<Tag> tags = new ArrayList<>(2);
    int r = rnd.nextInt(4);
    if (r == 0 || r == 3) {
      // A TTL tag, type 8, holding a long
      tags.add(new ArrayBackedTag((byte) 8, Bytes.toBytes(86_400_000L * (1 + rnd.nextInt(30)))));
    }
    if (r == 1 || r == 3) {
      // An ACL-like tag, type 1, holding a short user list
      tags.add(new ArrayBackedTag((byte) 1, Bytes.toBytes("user" + rnd.nextInt(50) + ",admin")));
    }
    return tags;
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

  /** Generated text, at least the given length, for inputs that need more text. */
  String text(int minLength) {
    return sentence(minLength);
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
        for (int i = 0; i < b.length; i++) {
          b[i] = (byte) rnd.nextInt(256);
        }
        return b;
      }
      default:
        throw new IllegalArgumentException(kind.toString());
    }
  }
}
