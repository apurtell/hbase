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
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.SplittableRandom;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests that the sequence decoding table the FSE table reader writes as it reads a table is the
 * table {@link ZstdArraySequenceDecoderReference#buildDecodeTable} builds from the table it read,
 * for random distributions of the literal length, match length and offset codes at every table log,
 * including distributions with symbols of probability less than one, and that the table read is the
 * same either way.
 */
@Tag(SmallTests.TAG)
public class TestFseDecodeTable {

  /** Reads the header both ways and compares the tables. */
  private static void check(byte[] header, int maxSymbol, int maxTableLog, int[] base,
    int[] extraBits, String what) {
    FiniteStateEntropy.Table plain = new FiniteStateEntropy.Table(maxTableLog);
    int read =
      new FseTableReader().readFseTable(plain, header, 0, header.length, maxSymbol, maxTableLog);
    long[] expected = new long[1 << maxTableLog];
    new ZstdArraySequenceDecoderReference().buildDecodeTable(plain, base, extraBits, expected);

    FiniteStateEntropy.Table fused = new FiniteStateEntropy.Table(maxTableLog);
    long[] actual = new long[1 << maxTableLog];
    int fusedRead = new FseTableReader().readFseTable(fused, header, 0, header.length, maxSymbol,
      maxTableLog, FseTableReader.packCodes(base, extraBits), actual);

    assertEquals(read, fusedRead, what + ": bytes read");
    assertEquals(plain.log2Size, fused.log2Size, what + ": log");
    int size = 1 << plain.log2Size;
    assertArrayEquals(Arrays.copyOf(plain.symbol, size), Arrays.copyOf(fused.symbol, size),
      what + ": symbols");
    assertArrayEquals(Arrays.copyOf(plain.numberOfBits, size),
      Arrays.copyOf(fused.numberOfBits, size), what + ": numbers of bits");
    assertArrayEquals(Arrays.copyOf(plain.newState, size), Arrays.copyOf(fused.newState, size),
      what + ": new states");
    assertArrayEquals(Arrays.copyOf(expected, size), Arrays.copyOf(actual, size),
      what + ": decoding table");
  }

  private static void checkKind(SplittableRandom random, int maxSymbol, int maxTableLog, int[] base,
    int[] extraBits, String kind) {
    for (int tableLog = FiniteStateEntropy.MIN_TABLE_LOG; tableLog <= maxTableLog; tableLog++) {
      for (int k = 0; k < 40; k++) {
        // a few symbols or all of them, some very rare, so that some have probability less than
        // one in the normalized counts
        int symbols = 1 + random.nextInt(maxSymbol + 1);
        int[] counts = new int[maxSymbol + 1];
        int total = 0;
        for (int s = 0; s < symbols; s++) {
          int symbol = random.nextInt(maxSymbol + 1);
          int count = random.nextBoolean() ? 1 : random.nextInt(1, 1000);
          counts[symbol] += count;
          total += count;
        }
        int maxUsed = 0;
        int used = 0;
        for (int s = 0; s <= maxSymbol; s++) {
          if (counts[s] > 0) {
            maxUsed = s;
            used++;
          }
        }
        if (used < 2 || tableLog < Util.minTableLog(total, maxUsed)) {
          continue;
        }
        short[] normalized = new short[maxSymbol + 1];
        FiniteStateEntropy.normalizeCounts(normalized, tableLog, counts, total, maxUsed);
        byte[] header = new byte[512];
        int size = FiniteStateEntropy.writeNormalizedCounts(header, 0, header.length, normalized,
          maxUsed, tableLog);
        // room for the reader's four byte loads past the header, as in a block
        check(Arrays.copyOf(header, size + 8), maxSymbol, maxTableLog, base, extraBits,
          kind + ", log " + tableLog + ", case " + k);
      }
    }
  }

  @Test
  public void testDecodeTables() {
    SplittableRandom random = new SplittableRandom(0x46736554L);
    checkKind(random, Constants.MAX_LITERALS_LENGTH_SYMBOL, Constants.LITERAL_LENGTH_TABLE_LOG,
      ZstdFrameDecompressor.LITERALS_LENGTH_BASE, Constants.LITERALS_LENGTH_BITS,
      "literal lengths");
    checkKind(random, Constants.MAX_MATCH_LENGTH_SYMBOL, Constants.MATCH_LENGTH_TABLE_LOG,
      ZstdFrameDecompressor.MATCH_LENGTH_BASE, Constants.MATCH_LENGTH_BITS, "match lengths");
    int[] offsetBits = new int[Constants.DEFAULT_MAX_OFFSET_CODE_SYMBOL + 1];
    for (int code = 0; code < offsetBits.length; code++) {
      offsetBits[code] = code;
    }
    checkKind(random, Constants.DEFAULT_MAX_OFFSET_CODE_SYMBOL, Constants.OFFSET_TABLE_LOG,
      ZstdFrameDecompressor.OFFSET_CODES_BASE, offsetBits, "offset codes");
  }
}
