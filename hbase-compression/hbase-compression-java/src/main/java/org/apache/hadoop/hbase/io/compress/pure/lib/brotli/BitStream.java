/* Copyright 2014 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit 028fb5a23661f123017c060daa546b55cf4bde29 (v1.2.0),
   files c/enc/brotli_bit_stream.c, c/enc/block_encoder_inc.h and c/enc/write_bits.h.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Brotli bit stream writing: meta-block headers, Huffman codes, block switches, context maps and
 * meta-block data. One instance holds the output storage of the current meta-block and all scratch
 * memory, kept from one meta-block to the next.
 */
@InterfaceAudience.Private
final class BitStream {

  private static final int CODE_LENGTH_CODES = 18;
  private static final int NUM_BLOCK_LEN_SYMBOLS = 26;
  private static final int MAX_NUMBER_OF_BLOCK_TYPES = 256;
  private static final int MAX_BLOCK_TYPE_SYMBOLS = MAX_NUMBER_OF_BLOCK_TYPES + 2;
  private static final int MAX_CONTEXT_MAP_SYMBOLS = MAX_NUMBER_OF_BLOCK_TYPES + 16;
  static final int LITERAL_CONTEXT_BITS = 6;
  static final int DISTANCE_CONTEXT_BITS = 2;
  private static final int MAX_HUFFMAN_TREE_SIZE = 2 * MetaBlockSplit.NUM_COMMAND_SYMBOLS + 1;
  private static final int SYMBOL_BITS = 9;

  /** Offsets and extra bit counts of the block length prefix codes. */
  private static final int[] PREFIX_CODE_OFFSET = { 1, 5, 9, 13, 17, 25, 33, 41, 49, 65, 81, 97,
    113, 145, 177, 209, 241, 305, 369, 497, 753, 1265, 2289, 4337, 8433, 16625 };
  private static final int[] PREFIX_CODE_NBITS =
    { 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 7, 8, 9, 10, 11, 12, 13, 24 };

  private static final int[] STORAGE_ORDER =
    { 1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15 };
  // The bit lengths of the Huffman code over the code length alphabet are compressed with the
  // following static Huffman code: 0 -> 00, 1 -> 1110, 2 -> 110, 3 -> 01, 4 -> 10, 5 -> 1111.
  private static final int[] HUFFMAN_BIT_LENGTH_HUFFMAN_CODE_SYMBOLS = { 0, 7, 3, 2, 1, 15 };
  private static final int[] HUFFMAN_BIT_LENGTH_HUFFMAN_CODE_BIT_LENGTHS = { 2, 4, 3, 2, 2, 4 };

  /** Output storage; the bit position is {@link #ix}. */
  byte[] storage = new byte[0];
  int ix;

  // Scratch memory.
  private final long[] tree = new long[MAX_HUFFMAN_TREE_SIZE];
  private final int[] stack = new int[16];
  private final int[] convertScratch = new int[32];
  private final byte[] huffmanTree = new byte[MetaBlockSplit.NUM_COMMAND_SYMBOLS];
  private final byte[] huffmanTreeExtraBits = new byte[MetaBlockSplit.NUM_COMMAND_SYMBOLS];
  private final byte[] codeLengthBitdepth = new byte[CODE_LENGTH_CODES];
  private final short[] codeLengthBitdepthSymbols = new short[CODE_LENGTH_CODES];
  private final int[] huffmanTreeHistogram = new int[CODE_LENGTH_CODES];
  private final int[] s4 = new int[4];
  private final int[] typeHisto = new int[MAX_BLOCK_TYPE_SYMBOLS];
  private final int[] lengthHisto = new int[NUM_BLOCK_LEN_SYMBOLS];
  private final int[] contextMapHistogram = new int[MAX_CONTEXT_MAP_SYMBOLS];
  private final byte[] contextMapDepths = new byte[MAX_CONTEXT_MAP_SYMBOLS];
  private final short[] contextMapBits = new short[MAX_CONTEXT_MAP_SYMBOLS];
  private final byte[] mtf = new byte[256];
  private int[] rleSymbols = new int[0];
  private final BlockEncoder literalEnc = new BlockEncoder();
  private final BlockEncoder commandEnc = new BlockEncoder();
  private final BlockEncoder distanceEnc = new BlockEncoder();

  /** Data needed to encode each block switch command of one block category. */
  private static final class BlockSplitCode {
    int lastType;
    int secondLastType;
    final byte[] typeDepths = new byte[MAX_BLOCK_TYPE_SYMBOLS];
    final short[] typeBits = new short[MAX_BLOCK_TYPE_SYMBOLS];
    final byte[] lengthDepths = new byte[NUM_BLOCK_LEN_SYMBOLS];
    final short[] lengthBits = new short[NUM_BLOCK_LEN_SYMBOLS];
  }

  /** Manages the encoding of one block category (literal, command or distance). */
  private static final class BlockEncoder {
    int histogramLength;
    int numBlockTypes;
    byte[] blockTypes;
    int[] blockLengths;
    int numBlocks;
    final BlockSplitCode blockSplitCode = new BlockSplitCode();
    int blockIx;
    int blockLen;
    int entropyIx;
    byte[] depths = new byte[0];
    short[] bits = new short[0];

    void init(int histogramLength, int numBlockTypes, byte[] blockTypes, int[] blockLengths,
      int numBlocks) {
      this.histogramLength = histogramLength;
      this.numBlockTypes = numBlockTypes;
      this.blockTypes = blockTypes;
      this.blockLengths = blockLengths;
      this.numBlocks = numBlocks;
      blockSplitCode.lastType = 1;
      blockSplitCode.secondLastType = 0;
      blockIx = 0;
      blockLen = numBlocks == 0 ? 0 : blockLengths[0];
      entropyIx = 0;
    }

    void ensureTables(int tableSize) {
      if (depths.length < tableSize) {
        depths = new byte[tableSize];
        bits = new short[tableSize];
      }
    }
  }

  /** Makes sure the storage holds at least {@code size} bytes plus slack for the bit writer. */
  void ensureStorage(int size) {
    if (storage.length < size + 8) {
      storage = new byte[size + 8];
    }
  }

  /** Writes {@code nBits} (at most 56) bits; the bits above them must be zero. */
  void writeBits(int nBits, long bits) {
    int p = ix >>> 3;
    long v = (storage[p] & 0xFFL) | (bits << (ix & 7));
    storage[p] = (byte) v;
    storage[p + 1] = (byte) (v >>> 8);
    storage[p + 2] = (byte) (v >>> 16);
    storage[p + 3] = (byte) (v >>> 24);
    storage[p + 4] = (byte) (v >>> 32);
    storage[p + 5] = (byte) (v >>> 40);
    storage[p + 6] = (byte) (v >>> 48);
    storage[p + 7] = (byte) (v >>> 56);
    ix += nBits;
  }

  void prepareStorage() {
    storage[ix >>> 3] = 0;
  }

  void jumpToByteBoundary() {
    ix = (ix + 7) & ~7;
    storage[ix >>> 3] = 0;
  }

  private static int blockLengthPrefixCode(int len) {
    int code = (len >= 177) ? (len >= 753 ? 20 : 14) : (len >= 41 ? 7 : 0);
    while (code < (NUM_BLOCK_LEN_SYMBOLS - 1) && len >= PREFIX_CODE_OFFSET[code + 1]) {
      ++code;
    }
    return code;
  }

  private static int nextBlockTypeCode(BlockSplitCode calculator, int type) {
    int typeCode =
      (type == calculator.lastType + 1) ? 1 : (type == calculator.secondLastType) ? 0 : type + 2;
    calculator.secondLastType = calculator.lastType;
    calculator.lastType = type;
    return typeCode;
  }

  /** Writes MNIBBLES and MLEN-1 of a meta-block of the given length, in (0, 1 << 24]. */
  private void encodeMlen(int length) {
    int lg = (length == 1) ? 1 : FastLog.log2FloorNonZero(length - 1) + 1;
    int mnibbles = (lg < 16 ? 16 : (lg + 3)) / 4;
    writeBits(2, mnibbles - 4);
    writeBits(mnibbles * 4, length - 1);
  }

  private void storeCommandExtra(int[] cmds, int i) {
    int insertLen = Commands.insertLen(cmds, i);
    int copylenCode = Commands.copyLenCode(cmds, i);
    int inscode = Commands.getInsertLengthCode(insertLen);
    int copycode = Commands.getCopyLengthCode(copylenCode);
    int insnumextra = Commands.getInsertExtra(inscode);
    long insextraval = insertLen - Commands.getInsertBase(inscode);
    long copyextraval = copylenCode - Commands.getCopyBase(copycode);
    long bits = (copyextraval << insnumextra) | insextraval;
    writeBits(insnumextra + Commands.getCopyExtra(copycode), bits);
  }

  /** Stores a number between 0 and 255. */
  private void storeVarLenUint8(int n) {
    if (n == 0) {
      writeBits(1, 0);
    } else {
      int nbits = FastLog.log2FloorNonZero(n);
      writeBits(1, 1);
      writeBits(3, nbits);
      writeBits(nbits, n - (1 << nbits));
    }
  }

  /** Stores the compressed meta-block header; length is in (0, 1 << 24]. */
  private void storeCompressedMetaBlockHeader(boolean isFinalBlock, int length) {
    // Write ISLAST bit.
    writeBits(1, isFinalBlock ? 1 : 0);
    // Write ISEMPTY bit.
    if (isFinalBlock) {
      writeBits(1, 0);
    }
    encodeMlen(length);
    if (!isFinalBlock) {
      // Write ISUNCOMPRESSED bit.
      writeBits(1, 0);
    }
  }

  /** Stores the uncompressed meta-block header; length is in (0, 1 << 24]. */
  private void storeUncompressedMetaBlockHeader(int length) {
    // Write ISLAST bit. Uncompressed block cannot be the last one, so set to 0.
    writeBits(1, 0);
    encodeMlen(length);
    // Write ISUNCOMPRESSED bit.
    writeBits(1, 1);
  }

  private void storeHuffmanTreeOfHuffmanTreeToBitMask(int numCodes, byte[] bitdepth) {
    int skipSome = 0; // skips none.
    // Throw away trailing zeros:
    int codesToStore = CODE_LENGTH_CODES;
    if (numCodes > 1) {
      for (; codesToStore > 0; --codesToStore) {
        if (bitdepth[STORAGE_ORDER[codesToStore - 1]] != 0) {
          break;
        }
      }
    }
    if (bitdepth[STORAGE_ORDER[0]] == 0 && bitdepth[STORAGE_ORDER[1]] == 0) {
      skipSome = 2; // skips two.
      if (bitdepth[STORAGE_ORDER[2]] == 0) {
        skipSome = 3; // skips three.
      }
    }
    writeBits(2, skipSome);
    for (int i = skipSome; i < codesToStore; ++i) {
      int l = bitdepth[STORAGE_ORDER[i]];
      writeBits(HUFFMAN_BIT_LENGTH_HUFFMAN_CODE_BIT_LENGTHS[l],
        HUFFMAN_BIT_LENGTH_HUFFMAN_CODE_SYMBOLS[l]);
    }
  }

  private void storeHuffmanTreeToBitMask(int huffmanTreeSize) {
    for (int i = 0; i < huffmanTreeSize; ++i) {
      int ix = huffmanTree[i];
      writeBits(codeLengthBitdepth[ix], codeLengthBitdepthSymbols[ix] & 0xFFFF);
      // Extra bits
      if (ix == EntropyEncode.REPEAT_PREVIOUS_CODE_LENGTH) {
        writeBits(2, huffmanTreeExtraBits[i]);
      } else if (ix == EntropyEncode.REPEAT_ZERO_CODE_LENGTH) {
        writeBits(3, huffmanTreeExtraBits[i]);
      }
    }
  }

  private void storeSimpleHuffmanTree(byte[] depths, int depthsOffset, int[] symbols,
    int numSymbols, int maxBits) {
    // value of 1 indicates a simple Huffman code
    writeBits(2, 1);
    writeBits(2, numSymbols - 1); // NSYM - 1
    // Sort
    for (int i = 0; i < numSymbols; i++) {
      for (int j = i + 1; j < numSymbols; j++) {
        if (depths[depthsOffset + symbols[j]] < depths[depthsOffset + symbols[i]]) {
          int t = symbols[j];
          symbols[j] = symbols[i];
          symbols[i] = t;
        }
      }
    }
    if (numSymbols == 2) {
      writeBits(maxBits, symbols[0]);
      writeBits(maxBits, symbols[1]);
    } else if (numSymbols == 3) {
      writeBits(maxBits, symbols[0]);
      writeBits(maxBits, symbols[1]);
      writeBits(maxBits, symbols[2]);
    } else {
      writeBits(maxBits, symbols[0]);
      writeBits(maxBits, symbols[1]);
      writeBits(maxBits, symbols[2]);
      writeBits(maxBits, symbols[3]);
      // tree-select
      writeBits(1, depths[depthsOffset + symbols[0]] == 1 ? 1 : 0);
    }
  }

  /** Stores a Huffman code given by its symbol depths; num is the alphabet size. */
  private void storeHuffmanTree(byte[] depths, int depthsOffset, int num) {
    int numCodes = 0;
    int code = 0;
    int huffmanTreeSize =
      EntropyEncode.writeHuffmanTree(depths, depthsOffset, num, huffmanTree, huffmanTreeExtraBits);
    // Calculate the statistics of the Huffman tree in brotli-representation.
    Arrays.fill(huffmanTreeHistogram, 0);
    for (int i = 0; i < huffmanTreeSize; ++i) {
      ++huffmanTreeHistogram[huffmanTree[i]];
    }
    for (int i = 0; i < CODE_LENGTH_CODES; ++i) {
      if (huffmanTreeHistogram[i] != 0) {
        if (numCodes == 0) {
          code = i;
          numCodes = 1;
        } else if (numCodes == 1) {
          numCodes = 2;
          break;
        }
      }
    }
    // Calculate another Huffman tree to use for compressing both the earlier Huffman tree with.
    Arrays.fill(codeLengthBitdepth, (byte) 0);
    EntropyEncode.createHuffmanTree(huffmanTreeHistogram, 0, CODE_LENGTH_CODES, 5, tree,
      codeLengthBitdepth, 0, stack);
    EntropyEncode.convertBitDepthsToSymbols(codeLengthBitdepth, 0, CODE_LENGTH_CODES,
      codeLengthBitdepthSymbols, 0, convertScratch);
    // Now, we have all the data, let's start storing it
    storeHuffmanTreeOfHuffmanTreeToBitMask(numCodes, codeLengthBitdepth);
    if (numCodes == 1) {
      codeLengthBitdepth[code] = 0;
    }
    // Store the real Huffman tree now.
    storeHuffmanTreeToBitMask(huffmanTreeSize);
  }

  /**
   * Builds a Huffman tree from histogram[0:length] into depth[0:length] and bits[0:length] and
   * stores the encoded tree to the bit stream.
   */
  private void buildAndStoreHuffmanTree(int[] histogram, int histogramOffset, int histogramLength,
    int alphabetSize, byte[] depth, int depthOffset, short[] bits, int bitsOffset) {
    int count = 0;
    int maxBits = 0;
    Arrays.fill(s4, 0);
    for (int i = 0; i < histogramLength; i++) {
      if (histogram[histogramOffset + i] != 0) {
        if (count < 4) {
          s4[count] = i;
        } else if (count > 4) {
          break;
        }
        count++;
      }
    }
    {
      int maxBitsCounter = alphabetSize - 1;
      while (maxBitsCounter != 0) {
        maxBitsCounter >>>= 1;
        ++maxBits;
      }
    }
    if (count <= 1) {
      writeBits(4, 1);
      writeBits(maxBits, s4[0]);
      depth[depthOffset + s4[0]] = 0;
      bits[bitsOffset + s4[0]] = 0;
      return;
    }
    Arrays.fill(depth, depthOffset, depthOffset + histogramLength, (byte) 0);
    EntropyEncode.createHuffmanTree(histogram, histogramOffset, histogramLength, 15, tree, depth,
      depthOffset, stack);
    EntropyEncode.convertBitDepthsToSymbols(depth, depthOffset, histogramLength, bits, bitsOffset,
      convertScratch);
    if (count <= 4) {
      storeSimpleHuffmanTree(depth, depthOffset, s4, count, maxBits);
    } else {
      storeHuffmanTree(depth, depthOffset, histogramLength);
    }
  }

  private static int indexOf(byte[] v, int vSize, int value) {
    int i = 0;
    for (; i < vSize; ++i) {
      if ((v[i] & 0xFF) == value) {
        return i;
      }
    }
    return i;
  }

  private static void moveToFront(byte[] v, int index) {
    byte value = v[index];
    for (int i = index; i != 0; --i) {
      v[i] = v[i - 1];
    }
    v[0] = value;
  }

  private void moveToFrontTransform(int[] vIn, int vSize, int[] vOut) {
    if (vSize == 0) {
      return;
    }
    int maxValue = vIn[0];
    for (int i = 1; i < vSize; ++i) {
      if (vIn[i] > maxValue) {
        maxValue = vIn[i];
      }
    }
    for (int i = 0; i <= maxValue; ++i) {
      mtf[i] = (byte) i;
    }
    int mtfSize = maxValue + 1;
    for (int i = 0; i < vSize; ++i) {
      int index = indexOf(mtf, mtfSize, vIn[i] & 0xFF);
      vOut[i] = index;
      moveToFront(mtf, index);
    }
  }

  /**
   * Finds runs of zeros in v[0..inSize) and replaces them with a prefix code of the run length plus
   * extra bits (lower 9 bits is the prefix code and the rest are the extra bits). Non-zero values
   * in v[] are shifted by the max run length prefix. Will not create prefix codes bigger than the
   * initial value of maxRunLengthPrefix. Returns the output size in the low 32 bits and the max run
   * length prefix used in the high 32 bits.
   */
  private static long runLengthCodeZeros(int inSize, int[] v, int maxRunLengthPrefix) {
    int maxReps = 0;
    for (int i = 0; i < inSize;) {
      int reps = 0;
      // Skip non-zero values.
      while (i < inSize && v[i] != 0) {
        ++i;
      }
      for (; i < inSize && v[i] == 0; ++i) {
        ++reps;
      }
      maxReps = Math.max(reps, maxReps);
    }
    int maxPrefix = maxReps > 0 ? FastLog.log2FloorNonZero(maxReps) : 0;
    maxPrefix = Math.min(maxPrefix, maxRunLengthPrefix);
    int outSize = 0;
    for (int i = 0; i < inSize;) {
      if (v[i] != 0) {
        v[outSize] = v[i] + maxPrefix;
        ++i;
        ++outSize;
      } else {
        int reps = 1;
        for (int k = i + 1; k < inSize && v[k] == 0; ++k) {
          ++reps;
        }
        i += reps;
        while (reps != 0) {
          if (reps < (2 << maxPrefix)) {
            int runLengthPrefix = FastLog.log2FloorNonZero(reps);
            int extraBits = reps - (1 << runLengthPrefix);
            v[outSize] = runLengthPrefix + (extraBits << 9);
            ++outSize;
            break;
          } else {
            int extraBits = (1 << maxPrefix) - 1;
            v[outSize] = maxPrefix + (extraBits << 9);
            reps -= (2 << maxPrefix) - 1;
            ++outSize;
          }
        }
      }
    }
    return ((long) maxPrefix << 32) | outSize;
  }

  private void encodeContextMap(int[] contextMap, int contextMapSize, int numClusters) {
    final int symbolMask = (1 << SYMBOL_BITS) - 1;
    storeVarLenUint8(numClusters - 1);
    if (numClusters == 1) {
      return;
    }
    if (rleSymbols.length < contextMapSize) {
      rleSymbols = new int[contextMapSize];
    }
    int[] rle = rleSymbols;
    moveToFrontTransform(contextMap, contextMapSize, rle);
    long r = runLengthCodeZeros(contextMapSize, rle, 6);
    int numRleSymbols = (int) r;
    int maxRunLengthPrefix = (int) (r >>> 32);
    Arrays.fill(contextMapHistogram, 0);
    for (int i = 0; i < numRleSymbols; ++i) {
      ++contextMapHistogram[rle[i] & symbolMask];
    }
    boolean useRle = maxRunLengthPrefix > 0;
    writeBits(1, useRle ? 1 : 0);
    if (useRle) {
      writeBits(4, maxRunLengthPrefix - 1);
    }
    buildAndStoreHuffmanTree(contextMapHistogram, 0, numClusters + maxRunLengthPrefix,
      numClusters + maxRunLengthPrefix, contextMapDepths, 0, contextMapBits, 0);
    for (int i = 0; i < numRleSymbols; ++i) {
      int rleSymbol = rle[i] & symbolMask;
      int extraBitsVal = rle[i] >>> SYMBOL_BITS;
      writeBits(contextMapDepths[rleSymbol], contextMapBits[rleSymbol] & 0xFFFF);
      if (rleSymbol > 0 && rleSymbol <= maxRunLengthPrefix) {
        writeBits(rleSymbol, extraBitsVal);
      }
    }
    writeBits(1, 1); // use move-to-front
  }

  /** Stores the block switch command with index blockIx to the bit stream. */
  private void storeBlockSwitch(BlockSplitCode code, int blockLen, int blockType,
    boolean isFirstBlock) {
    int typecode = nextBlockTypeCode(code, blockType);
    if (!isFirstBlock) {
      writeBits(code.typeDepths[typecode], code.typeBits[typecode] & 0xFFFF);
    }
    int lencode = blockLengthPrefixCode(blockLen);
    writeBits(code.lengthDepths[lencode], code.lengthBits[lencode] & 0xFFFF);
    writeBits(PREFIX_CODE_NBITS[lencode], blockLen - PREFIX_CODE_OFFSET[lencode]);
  }

  /**
   * Builds a BlockSplitCode data structure from the block split given by the vector of block types
   * and block lengths and stores it to the bit stream.
   */
  private void buildAndStoreBlockSplitCode(byte[] types, int[] lengths, int numBlocks, int numTypes,
    BlockSplitCode code) {
    Arrays.fill(typeHisto, 0, numTypes + 2, 0);
    Arrays.fill(lengthHisto, 0);
    int lastType = 1;
    int secondLastType = 0;
    for (int i = 0; i < numBlocks; ++i) {
      int type = types[i] & 0xFF;
      int typeCode = (type == lastType + 1) ? 1 : (type == secondLastType) ? 0 : type + 2;
      secondLastType = lastType;
      lastType = type;
      if (i != 0) {
        ++typeHisto[typeCode];
      }
      ++lengthHisto[blockLengthPrefixCode(lengths[i])];
    }
    storeVarLenUint8(numTypes - 1);
    if (numTypes > 1) {
      buildAndStoreHuffmanTree(typeHisto, 0, numTypes + 2, numTypes + 2, code.typeDepths, 0,
        code.typeBits, 0);
      buildAndStoreHuffmanTree(lengthHisto, 0, NUM_BLOCK_LEN_SYMBOLS, NUM_BLOCK_LEN_SYMBOLS,
        code.lengthDepths, 0, code.lengthBits, 0);
      storeBlockSwitch(code, lengths[0], types[0] & 0xFF, true);
    }
  }

  /** Stores a context map where the histogram type is always the block type. */
  private void storeTrivialContextMap(int numTypes, int contextBits) {
    storeVarLenUint8(numTypes - 1);
    if (numTypes > 1) {
      int repeatCode = contextBits - 1;
      int repeatBits = (1 << repeatCode) - 1;
      int alphabetSize = numTypes + repeatCode;
      int[] histogram = contextMapHistogram;
      Arrays.fill(histogram, 0, alphabetSize, 0);
      // Write RLEMAX.
      writeBits(1, 1);
      writeBits(4, repeatCode - 1);
      histogram[repeatCode] = numTypes;
      histogram[0] = 1;
      for (int i = contextBits; i < alphabetSize; ++i) {
        histogram[i] = 1;
      }
      buildAndStoreHuffmanTree(histogram, 0, alphabetSize, alphabetSize, contextMapDepths, 0,
        contextMapBits, 0);
      for (int i = 0; i < numTypes; ++i) {
        int code = (i == 0 ? 0 : i + contextBits - 1);
        writeBits(contextMapDepths[code], contextMapBits[code] & 0xFFFF);
        writeBits(contextMapDepths[repeatCode], contextMapBits[repeatCode] & 0xFFFF);
        writeBits(repeatCode, repeatBits);
      }
      // Write IMTF (inverse-move-to-front) bit.
      writeBits(1, 1);
    }
  }

  private void buildAndStoreBlockSwitchEntropyCodes(BlockEncoder self) {
    buildAndStoreBlockSplitCode(self.blockTypes, self.blockLengths, self.numBlocks,
      self.numBlockTypes, self.blockSplitCode);
  }

  /**
   * Stores the next symbol with the entropy code of the current block type. Updates the block type
   * and block length at block boundaries.
   */
  private void storeSymbol(BlockEncoder self, int symbol) {
    if (self.blockLen == 0) {
      int blockIx = ++self.blockIx;
      int blockLen = self.blockLengths[blockIx];
      int blockType = self.blockTypes[blockIx] & 0xFF;
      self.blockLen = blockLen;
      self.entropyIx = blockType * self.histogramLength;
      storeBlockSwitch(self.blockSplitCode, blockLen, blockType, false);
    }
    --self.blockLen;
    int ix = self.entropyIx + symbol;
    writeBits(self.depths[ix], self.bits[ix] & 0xFFFF);
  }

  /**
   * Stores the next symbol with the entropy code of the current block type and context value.
   * Updates the block type and block length at block boundaries.
   */
  private void storeSymbolWithContext(BlockEncoder self, int symbol, int context, int[] contextMap,
    int contextBits) {
    if (self.blockLen == 0) {
      int blockIx = ++self.blockIx;
      int blockLen = self.blockLengths[blockIx];
      int blockType = self.blockTypes[blockIx] & 0xFF;
      self.blockLen = blockLen;
      self.entropyIx = blockType << contextBits;
      storeBlockSwitch(self.blockSplitCode, blockLen, blockType, false);
    }
    --self.blockLen;
    int histoIx = contextMap[self.entropyIx + context];
    int ix = histoIx * self.histogramLength + symbol;
    writeBits(self.depths[ix], self.bits[ix] & 0xFFFF);
  }

  private void buildAndStoreEntropyCodes(BlockEncoder self, int[] histograms, int histogramStride,
    int histogramsSize, int alphabetSize) {
    int tableSize = histogramsSize * self.histogramLength;
    self.ensureTables(tableSize);
    for (int i = 0; i < histogramsSize; ++i) {
      int ix = i * self.histogramLength;
      buildAndStoreHuffmanTree(histograms, i * histogramStride, self.histogramLength, alphabetSize,
        self.depths, ix, self.bits, ix);
    }
  }

  /**
   * Stores a compressed meta-block with the given block splits, context maps and histograms.
   * Distances use no postfix bits and no direct codes.
   */
  void storeMetaBlock(byte[] input, int startPos, int length, int mask, int prevByte, int prevByte2,
    boolean isLast, int[] contextLut, int literalContextMode, int[] cmds, int nCommands,
    MetaBlockSplit mb) {
    int pos = startPos;
    final int numDistanceSymbols = MetaBlockSplit.NUM_DISTANCE_SYMBOLS;
    final int numEffectiveDistanceSymbols = MetaBlockSplit.NUM_DISTANCE_SYMBOLS;
    final int lutOffset = literalContextMode << 9;
    storeCompressedMetaBlockHeader(isLast, length);
    literalEnc.init(MetaBlockSplit.NUM_LITERAL_SYMBOLS, mb.literalSplit.numTypes,
      mb.literalSplit.types, mb.literalSplit.lengths, mb.literalSplit.numBlocks);
    commandEnc.init(MetaBlockSplit.NUM_COMMAND_SYMBOLS, mb.commandSplit.numTypes,
      mb.commandSplit.types, mb.commandSplit.lengths, mb.commandSplit.numBlocks);
    distanceEnc.init(numEffectiveDistanceSymbols, mb.distanceSplit.numTypes, mb.distanceSplit.types,
      mb.distanceSplit.lengths, mb.distanceSplit.numBlocks);
    buildAndStoreBlockSwitchEntropyCodes(literalEnc);
    buildAndStoreBlockSwitchEntropyCodes(commandEnc);
    buildAndStoreBlockSwitchEntropyCodes(distanceEnc);
    // Distance postfix bits and direct codes, both zero.
    writeBits(2, 0);
    writeBits(4, 0);
    for (int i = 0; i < mb.literalSplit.numTypes; ++i) {
      writeBits(2, literalContextMode);
    }
    if (mb.literalContextMapSize == 0) {
      storeTrivialContextMap(mb.literalHistogramsSize, LITERAL_CONTEXT_BITS);
    } else {
      encodeContextMap(mb.literalContextMap, mb.literalContextMapSize, mb.literalHistogramsSize);
    }
    if (mb.distanceContextMapSize == 0) {
      storeTrivialContextMap(mb.distanceHistogramsSize, DISTANCE_CONTEXT_BITS);
    } else {
      encodeContextMap(mb.distanceContextMap, mb.distanceContextMapSize, mb.distanceHistogramsSize);
    }
    buildAndStoreEntropyCodes(literalEnc, mb.literalHistograms, MetaBlockSplit.NUM_LITERAL_SYMBOLS,
      mb.literalHistogramsSize, MetaBlockSplit.NUM_LITERAL_SYMBOLS);
    buildAndStoreEntropyCodes(commandEnc, mb.commandHistograms, MetaBlockSplit.NUM_COMMAND_SYMBOLS,
      mb.commandHistogramsSize, MetaBlockSplit.NUM_COMMAND_SYMBOLS);
    buildAndStoreEntropyCodes(distanceEnc, mb.distanceHistograms,
      MetaBlockSplit.NUM_DISTANCE_SYMBOLS, mb.distanceHistogramsSize, numDistanceSymbols);
    for (int i = 0; i < nCommands; ++i) {
      int cmdCode = Commands.cmdPrefix(cmds, i);
      int insertLen = Commands.insertLen(cmds, i);
      storeSymbol(commandEnc, cmdCode);
      storeCommandExtra(cmds, i);
      if (mb.literalContextMapSize == 0) {
        for (int j = insertLen; j != 0; --j) {
          storeSymbol(literalEnc, input[pos & mask] & 0xFF);
          ++pos;
        }
      } else {
        for (int j = insertLen; j != 0; --j) {
          int context = contextLut[lutOffset + prevByte] | contextLut[lutOffset + 256 + prevByte2];
          int literal = input[pos & mask] & 0xFF;
          storeSymbolWithContext(literalEnc, literal, context, mb.literalContextMap,
            LITERAL_CONTEXT_BITS);
          prevByte2 = prevByte;
          prevByte = literal;
          ++pos;
        }
      }
      int copyLen = Commands.copyLen(cmds, i);
      pos += copyLen;
      if (copyLen != 0) {
        prevByte2 = input[(pos - 2) & mask] & 0xFF;
        prevByte = input[(pos - 1) & mask] & 0xFF;
        if (cmdCode >= 128) {
          int distPrefix = Commands.distPrefix(cmds, i);
          int distCode = distPrefix & 0x3FF;
          int distnumextra = distPrefix >>> 10;
          long distextra = Commands.distExtra(cmds, i) & 0xFFFFFFFFL;
          if (mb.distanceContextMapSize == 0) {
            storeSymbol(distanceEnc, distCode);
          } else {
            int context = Commands.distanceContext(cmds, i);
            storeSymbolWithContext(distanceEnc, distCode, context, mb.distanceContextMap,
              DISTANCE_CONTEXT_BITS);
          }
          writeBits(distnumextra, distextra);
        }
      }
    }
    if (isLast) {
      jumpToByteBoundary();
    }
  }

  /** Stores an uncompressed meta-block, followed by an empty last one if isFinalBlock. */
  void storeUncompressedMetaBlock(boolean isFinalBlock, byte[] input, int position, int mask,
    int len) {
    int maskedPos = position & mask;
    storeUncompressedMetaBlockHeader(len);
    jumpToByteBoundary();
    if (maskedPos + len > mask + 1) {
      int len1 = mask + 1 - maskedPos;
      System.arraycopy(input, maskedPos, storage, ix >>> 3, len1);
      ix += len1 << 3;
      len -= len1;
      maskedPos = 0;
    }
    System.arraycopy(input, maskedPos, storage, ix >>> 3, len);
    ix += len << 3;
    // We need to clear the next 4 bytes to continue to be compatible with writeBits.
    prepareStorage();
    // Since the uncompressed block itself may not be the final block, add an empty one after this.
    if (isFinalBlock) {
      writeBits(1, 1); // islast
      writeBits(1, 1); // isempty
      jumpToByteBoundary();
    }
  }
}
