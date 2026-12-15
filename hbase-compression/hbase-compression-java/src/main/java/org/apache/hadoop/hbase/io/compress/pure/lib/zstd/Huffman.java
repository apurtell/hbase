/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.BitInputStream.isEndOfStream;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.BitInputStream.peekBitsFast;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MIN_LITERALS_FOR_4_STREAMS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_INT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_SHORT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.isPowerOf2;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.verify;

import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
class Huffman {
  /** The memory access of the selected tier, held here so that its accessors inline. */
  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  public static final int MAX_SYMBOL = 255;
  public static final int MAX_SYMBOL_COUNT = MAX_SYMBOL + 1;

  public static final int MAX_TABLE_LOG = 12;
  /**
   * Tables of a smaller log are built at this log, each entry repeated, so that decoders can use a
   * constant shift for the common logs; decoding is the same, as the entries keep the code lengths.
   */
  static final int FAST_TABLE_LOG = 11;
  public static final int MIN_TABLE_LOG = 5;
  public static final int MAX_FSE_TABLE_LOG = 6;

  // stats
  private final byte[] weights = new byte[MAX_SYMBOL + 1];
  private final int[] ranks = new int[MAX_TABLE_LOG + 1];

  // Decoding table: each entry holds the length of its code in its low 8 bits and the symbol above
  // them, so that decoding a symbol takes one table lookup, and a stream's bits can be shifted by
  // the entry itself (a long shift uses the low 6 bits of its count, and lengths are at most 12)
  private int tableLog = -1;
  private final short[] table = new short[1 << MAX_TABLE_LOG];

  private final FseTableReader reader = new FseTableReader();
  private final FiniteStateEntropy.Table fseTable = new FiniteStateEntropy.Table(MAX_FSE_TABLE_LOG);

  public boolean isLoaded() {
    return tableLog != -1;
  }

  /** Forgets the table, as at the start of a frame, which has no earlier table to repeat. */
  public void reset() {
    tableLog = -1;
  }

  int getTableLog() {
    return tableLog;
  }

  short[] getTable() {
    return table;
  }

  /**
   * Reads a Huffman tree description and builds the decoding table from it. The description is
   * validated as the format requires: it describes at most {@link #MAX_SYMBOL} weights, each at
   * most {@link #MAX_TABLE_LOG}; the table log that follows from their sum is at most
   * {@link #MAX_TABLE_LOG}, and what the sum leaves of the table, the share of the last symbol, is
   * a power of two; and the number of symbols of weight one is even and at least two. A description
   * that does not meet these is rejected with a MalformedInputException and leaves no table loaded.
   */
  public int readTable(final Object inputBase, final long inputAddress, final int size) {
    tableLog = -1;
    Arrays.fill(ranks, 0);
    long input = inputAddress;

    // read table header
    verify(size > 0, input, "Not enough input bytes");
    int inputSize = MEM.getByte(inputBase, input++) & 0xFF;

    // the number of weights described; the weight of the last symbol is implied
    int outputSize;
    if (inputSize >= 128) {
      // weights as 4 bit values, two per byte, at most 128 of them
      outputSize = inputSize - 127;
      inputSize = ((outputSize + 1) / 2);

      verify(inputSize + 1 <= size, input, "Not enough input bytes");

      for (int i = 0; i < outputSize; i += 2) {
        int value = MEM.getByte(inputBase, input + i / 2) & 0xFF;
        weights[i] = (byte) (value >>> 4);
        weights[i + 1] = (byte) (value & 0b1111);
      }
    } else {
      // FSE compressed weights
      verify(inputSize + 1 <= size, input, "Not enough input bytes");

      long inputLimit = input + inputSize;
      input += reader.readFseTable(fseTable, inputBase, input, inputLimit,
        FiniteStateEntropy.MAX_SYMBOL, MAX_FSE_TABLE_LOG);
      outputSize = FiniteStateEntropy.decompress(fseTable, inputBase, input, inputLimit, weights);
    }
    verify(outputSize <= MAX_SYMBOL, input, "Too many Huffman weights");

    int totalWeight = 0;
    for (int i = 0; i < outputSize; i++) {
      int weight = weights[i] & 0xFF;
      verify(weight <= MAX_TABLE_LOG, input, "Huffman weight out of range");
      ranks[weight]++;
      totalWeight += (1 << weight) >> 1;
    }
    verify(totalWeight != 0, input, "Input is corrupted");

    int newTableLog = Util.highestBit(totalWeight) + 1;
    verify(newTableLog <= MAX_TABLE_LOG, input, "Huffman table log out of range");

    // the last symbol takes the rest of the table, which must be a power of two
    int total = 1 << newTableLog;
    int rest = total - totalWeight;
    verify(isPowerOf2(rest), input, "Input is corrupted");

    int lastWeight = Util.highestBit(rest) + 1;

    weights[outputSize] = (byte) lastWeight;
    ranks[lastWeight]++;

    // codes of weight one come in pairs, and there is at least one pair
    verify(ranks[1] >= 2 && (ranks[1] & 1) == 0, input, "Input is corrupted");

    int numberOfSymbols = outputSize + 1;

    // populate table, at FAST_TABLE_LOG if the log is smaller: each range then covers
    // 2^(FAST_TABLE_LOG - newTableLog) times as many entries, the same share of the table
    int decodeTableLog = Math.max(newTableLog, FAST_TABLE_LOG);
    int scale = decodeTableLog - newTableLog;
    int nextRankStart = 0;
    for (int i = 1; i < newTableLog + 1; ++i) {
      int current = nextRankStart;
      nextRankStart += (ranks[i] << (i - 1)) << scale;
      ranks[i] = current;
    }

    for (int n = 0; n < numberOfSymbols; n++) {
      int weight = weights[n];
      int length = ((1 << weight) >> 1) << scale;

      short entry = (short) ((n << 8) | (newTableLog + 1 - weight));
      int rankStart = ranks[weight];
      Arrays.fill(table, rankStart, rankStart + length, entry);
      ranks[weight] = rankStart + length;
    }

    tableLog = decodeTableLog;
    return inputSize + 1;
  }

  public void decodeSingleStream(final Object inputBase, final long inputAddress,
    final long inputLimit, final Object outputBase, final long outputAddress,
    final long outputLimit) {
    BitInputStream.Initializer initializer =
      new BitInputStream.Initializer(inputBase, inputAddress, inputLimit);
    initializer.initialize();

    long bits = initializer.getBits();
    int bitsConsumed = initializer.getBitsConsumed();
    long currentAddress = initializer.getCurrentAddress();

    int tableLog = this.tableLog;
    short[] table = this.table;

    // 4 symbols at a time
    long output = outputAddress;
    long fastOutputLimit = outputLimit - 4;
    while (output < fastOutputLimit) {
      BitInputStream.Loader loader =
        new BitInputStream.Loader(inputBase, inputAddress, currentAddress, bits, bitsConsumed);
      boolean done = loader.load();
      bits = loader.getBits();
      bitsConsumed = loader.getBitsConsumed();
      currentAddress = loader.getCurrentAddress();
      if (done) {
        break;
      }

      bitsConsumed = decodeSymbol(outputBase, output, bits, bitsConsumed, tableLog, table);
      bitsConsumed = decodeSymbol(outputBase, output + 1, bits, bitsConsumed, tableLog, table);
      bitsConsumed = decodeSymbol(outputBase, output + 2, bits, bitsConsumed, tableLog, table);
      bitsConsumed = decodeSymbol(outputBase, output + 3, bits, bitsConsumed, tableLog, table);
      output += SIZE_OF_INT;
    }

    decodeTail(inputBase, inputAddress, currentAddress, bitsConsumed, bits, outputBase, output,
      outputLimit);
  }

  @SuppressWarnings("checkstyle:MethodLength")
  public void decode4Streams(final Object inputBase, final long inputAddress, final long inputLimit,
    final Object outputBase, final long outputAddress, final long outputLimit) {
    // jump table + 1 byte per stream
    verify(inputLimit - inputAddress >= 10, inputAddress, "Input is corrupted");
    // four streams hold at least MIN_LITERALS_FOR_4_STREAMS literals, as the literals header is
    // checked for; the layout of the streams relies on it: the outputs of the first three streams
    // are (size + 3) / 4 bytes each, and for every size of at least 6 the three fit the output, so
    // the output of the fourth stream starts within it
    long outputSize = outputLimit - outputAddress;
    verify(outputSize >= MIN_LITERALS_FOR_4_STREAMS, inputAddress,
      "Not enough literals for four streams");

    long start1 = inputAddress + 3 * SIZE_OF_SHORT; // for the shorts we read below
    long start2 = start1 + (MEM.getShort(inputBase, inputAddress) & 0xFFFF);
    long start3 = start2 + (MEM.getShort(inputBase, inputAddress + 2) & 0xFFFF);
    long start4 = start3 + (MEM.getShort(inputBase, inputAddress + 4) & 0xFFFF);

    verify(start2 < start3 && start3 < start4 && start4 < inputLimit, inputAddress,
      "Input is corrupted");

    BitInputStream.Initializer initializer =
      new BitInputStream.Initializer(inputBase, start1, start2);
    initializer.initialize();
    int stream1bitsConsumed = initializer.getBitsConsumed();
    long stream1currentAddress = initializer.getCurrentAddress();
    long stream1bits = initializer.getBits();

    initializer = new BitInputStream.Initializer(inputBase, start2, start3);
    initializer.initialize();
    int stream2bitsConsumed = initializer.getBitsConsumed();
    long stream2currentAddress = initializer.getCurrentAddress();
    long stream2bits = initializer.getBits();

    initializer = new BitInputStream.Initializer(inputBase, start3, start4);
    initializer.initialize();
    int stream3bitsConsumed = initializer.getBitsConsumed();
    long stream3currentAddress = initializer.getCurrentAddress();
    long stream3bits = initializer.getBits();

    initializer = new BitInputStream.Initializer(inputBase, start4, inputLimit);
    initializer.initialize();
    int stream4bitsConsumed = initializer.getBitsConsumed();
    long stream4currentAddress = initializer.getCurrentAddress();
    long stream4bits = initializer.getBits();

    int segmentSize = (int) ((outputLimit - outputAddress + 3) / 4);

    long outputStart2 = outputAddress + segmentSize;
    long outputStart3 = outputStart2 + segmentSize;
    long outputStart4 = outputStart3 + segmentSize;

    long output1 = outputAddress;
    long output2 = outputStart2;
    long output3 = outputStart3;
    long output4 = outputStart4;

    long fastOutputLimit = outputLimit - 7;
    int tableLog = this.tableLog;
    short[] table = this.table;

    while (output4 < fastOutputLimit) {
      stream1bitsConsumed =
        decodeSymbol(outputBase, output1, stream1bits, stream1bitsConsumed, tableLog, table);
      stream2bitsConsumed =
        decodeSymbol(outputBase, output2, stream2bits, stream2bitsConsumed, tableLog, table);
      stream3bitsConsumed =
        decodeSymbol(outputBase, output3, stream3bits, stream3bitsConsumed, tableLog, table);
      stream4bitsConsumed =
        decodeSymbol(outputBase, output4, stream4bits, stream4bitsConsumed, tableLog, table);

      stream1bitsConsumed =
        decodeSymbol(outputBase, output1 + 1, stream1bits, stream1bitsConsumed, tableLog, table);
      stream2bitsConsumed =
        decodeSymbol(outputBase, output2 + 1, stream2bits, stream2bitsConsumed, tableLog, table);
      stream3bitsConsumed =
        decodeSymbol(outputBase, output3 + 1, stream3bits, stream3bitsConsumed, tableLog, table);
      stream4bitsConsumed =
        decodeSymbol(outputBase, output4 + 1, stream4bits, stream4bitsConsumed, tableLog, table);

      stream1bitsConsumed =
        decodeSymbol(outputBase, output1 + 2, stream1bits, stream1bitsConsumed, tableLog, table);
      stream2bitsConsumed =
        decodeSymbol(outputBase, output2 + 2, stream2bits, stream2bitsConsumed, tableLog, table);
      stream3bitsConsumed =
        decodeSymbol(outputBase, output3 + 2, stream3bits, stream3bitsConsumed, tableLog, table);
      stream4bitsConsumed =
        decodeSymbol(outputBase, output4 + 2, stream4bits, stream4bitsConsumed, tableLog, table);

      stream1bitsConsumed =
        decodeSymbol(outputBase, output1 + 3, stream1bits, stream1bitsConsumed, tableLog, table);
      stream2bitsConsumed =
        decodeSymbol(outputBase, output2 + 3, stream2bits, stream2bitsConsumed, tableLog, table);
      stream3bitsConsumed =
        decodeSymbol(outputBase, output3 + 3, stream3bits, stream3bitsConsumed, tableLog, table);
      stream4bitsConsumed =
        decodeSymbol(outputBase, output4 + 3, stream4bits, stream4bitsConsumed, tableLog, table);

      output1 += SIZE_OF_INT;
      output2 += SIZE_OF_INT;
      output3 += SIZE_OF_INT;
      output4 += SIZE_OF_INT;

      BitInputStream.Loader loader = new BitInputStream.Loader(inputBase, start1,
        stream1currentAddress, stream1bits, stream1bitsConsumed);
      boolean done = loader.load();
      stream1bitsConsumed = loader.getBitsConsumed();
      stream1bits = loader.getBits();
      stream1currentAddress = loader.getCurrentAddress();

      if (done) {
        break;
      }

      loader = new BitInputStream.Loader(inputBase, start2, stream2currentAddress, stream2bits,
        stream2bitsConsumed);
      done = loader.load();
      stream2bitsConsumed = loader.getBitsConsumed();
      stream2bits = loader.getBits();
      stream2currentAddress = loader.getCurrentAddress();

      if (done) {
        break;
      }

      loader = new BitInputStream.Loader(inputBase, start3, stream3currentAddress, stream3bits,
        stream3bitsConsumed);
      done = loader.load();
      stream3bitsConsumed = loader.getBitsConsumed();
      stream3bits = loader.getBits();
      stream3currentAddress = loader.getCurrentAddress();
      if (done) {
        break;
      }

      loader = new BitInputStream.Loader(inputBase, start4, stream4currentAddress, stream4bits,
        stream4bitsConsumed);
      done = loader.load();
      stream4bitsConsumed = loader.getBitsConsumed();
      stream4bits = loader.getBits();
      stream4currentAddress = loader.getCurrentAddress();
      if (done) {
        break;
      }
    }

    verify(output1 <= outputStart2 && output2 <= outputStart3 && output3 <= outputStart4,
      inputAddress, "Input is corrupted");

    /// finish streams one by one
    decodeTail(inputBase, start1, stream1currentAddress, stream1bitsConsumed, stream1bits,
      outputBase, output1, outputStart2);
    decodeTail(inputBase, start2, stream2currentAddress, stream2bitsConsumed, stream2bits,
      outputBase, output2, outputStart3);
    decodeTail(inputBase, start3, stream3currentAddress, stream3bitsConsumed, stream3bits,
      outputBase, output3, outputStart4);
    decodeTail(inputBase, start4, stream4currentAddress, stream4bitsConsumed, stream4bits,
      outputBase, output4, outputLimit);
  }

  private void decodeTail(final Object inputBase, final long startAddress, long currentAddress,
    int bitsConsumed, long bits, final Object outputBase, long outputAddress,
    final long outputLimit) {
    int tableLog = this.tableLog;
    short[] table = this.table;

    // closer to the end
    while (outputAddress < outputLimit) {
      BitInputStream.Loader loader =
        new BitInputStream.Loader(inputBase, startAddress, currentAddress, bits, bitsConsumed);
      boolean done = loader.load();
      bitsConsumed = loader.getBitsConsumed();
      bits = loader.getBits();
      currentAddress = loader.getCurrentAddress();
      if (done) {
        break;
      }

      bitsConsumed = decodeSymbol(outputBase, outputAddress++, bits, bitsConsumed, tableLog, table);
    }

    // not more data in bit stream, so no need to reload
    while (outputAddress < outputLimit) {
      bitsConsumed = decodeSymbol(outputBase, outputAddress++, bits, bitsConsumed, tableLog, table);
    }

    verify(isEndOfStream(startAddress, currentAddress, bitsConsumed), startAddress,
      "Bit stream is not fully consumed");
  }

  private static int decodeSymbol(Object outputBase, long outputAddress, long bitContainer,
    int bitsConsumed, int tableLog, short[] table) {
    int entry = table[(int) peekBitsFast(bitsConsumed, bitContainer, tableLog)];
    MEM.putByte(outputBase, outputAddress, (byte) (entry >>> 8));
    return bitsConsumed + (entry & 0xFF);
  }
}
