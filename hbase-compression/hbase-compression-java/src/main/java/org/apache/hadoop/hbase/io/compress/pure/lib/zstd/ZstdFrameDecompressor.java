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

import static java.lang.String.format;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.BitInputStream.peekBits;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.COMPRESSED_BLOCK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.COMPRESSED_LITERALS_BLOCK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.DEFAULT_MAX_OFFSET_CODE_SYMBOL;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.LITERALS_LENGTH_BITS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.LITERAL_LENGTH_TABLE_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.LONG_NUMBER_OF_SEQUENCES;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MAGIC_NUMBER;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MATCH_LENGTH_BITS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MATCH_LENGTH_TABLE_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MAX_BLOCK_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MAX_LITERALS_LENGTH_SYMBOL;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MAX_MATCH_LENGTH_SYMBOL;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MIN_BLOCK_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MIN_LITERALS_FOR_4_STREAMS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MIN_SEQUENCES_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MIN_WINDOW_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.OFFSET_TABLE_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.RAW_BLOCK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.RAW_LITERALS_BLOCK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.RLE_BLOCK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.RLE_LITERALS_BLOCK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SEQUENCE_ENCODING_BASIC;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SEQUENCE_ENCODING_COMPRESSED;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SEQUENCE_ENCODING_REPEAT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SEQUENCE_ENCODING_RLE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_BLOCK_HEADER;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_BYTE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_INT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_LONG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_SHORT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.TREELESS_LITERALS_BLOCK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.fail;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.get24BitLittleEndian;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.mask;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.verify;

import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
class ZstdFrameDecompressor {
  /** The memory access of the selected tier, held here so that its accessors inline. */
  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  private static final int[] DEC_32_TABLE = { 4, 1, 2, 1, 4, 4, 4, 4 };
  private static final int[] DEC_64_TABLE = { 0, 0, 0, -1, 0, 1, 2, 3 };

  private static final int V07_MAGIC_NUMBER = 0xFD2FB527;

  /**
   * The largest window this decoder accepts, 2^27 (128 MiB), the default limit of the reference
   * decoder (ZSTD_WINDOWLOG_LIMIT_DEFAULT). The reference compressor writes windows up to this size
   * at levels 20 to 22 when the content size is not known in advance, as when Hadoop's codec
   * streams. Every decoder checks the window when it reads the frame header, before it sizes
   * anything: the window descriptor's window, or for a single segment frame the content size, must
   * be at most this size. The decoding of a whole frame into its output buffer needs no window
   * buffer; the streaming decoder grows its window buffer with the data it decodes, within a bound
   * derived from this size.
   */
  static final int MAX_WINDOW_SIZE = 1 << 27;

  /** The reserved bit of the frame header descriptor, which must be zero. */
  private static final int RESERVED_DESCRIPTOR_BIT = 0b1000;

  /** Skippable frames: magic numbers 0x184D2A50 to 0x184D2A5F, then a four byte content size. */
  static final int SKIPPABLE_MAGIC_NUMBER = 0x184D2A50;
  static final int SKIPPABLE_MAGIC_MASK = 0xFFFF_FFF0;
  static final int SKIPPABLE_FRAME_HEADER_SIZE = 8;

  static final int[] LITERALS_LENGTH_BASE =
    { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 20, 22, 24, 28, 32, 40, 48, 64,
      0x80, 0x100, 0x200, 0x400, 0x800, 0x1000, 0x2000, 0x4000, 0x8000, 0x10000 };

  static final int[] MATCH_LENGTH_BASE = { 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18,
    19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 37, 39, 41, 43, 47, 51, 59,
    67, 83, 99, 0x83, 0x103, 0x203, 0x403, 0x803, 0x1003, 0x2003, 0x4003, 0x8003, 0x10003 };

  static final int[] OFFSET_CODES_BASE = { 0, 1, 1, 5, 0xD, 0x1D, 0x3D, 0x7D, 0xFD, 0x1FD, 0x3FD,
    0x7FD, 0xFFD, 0x1FFD, 0x3FFD, 0x7FFD, 0xFFFD, 0x1FFFD, 0x3FFFD, 0x7FFFD, 0xFFFFD, 0x1FFFFD,
    0x3FFFFD, 0x7FFFFD, 0xFFFFFD, 0x1FFFFFD, 0x3FFFFFD, 0x7FFFFFD, 0xFFFFFFD };

  // the number of extra bits of an offset code is the code
  private static final int[] OFFSET_CODES_BITS = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14,
    15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28 };

  private static final long[] LITERALS_LENGTH_CODES =
    FseTableReader.packCodes(LITERALS_LENGTH_BASE, LITERALS_LENGTH_BITS);
  private static final long[] MATCH_LENGTH_CODES =
    FseTableReader.packCodes(MATCH_LENGTH_BASE, MATCH_LENGTH_BITS);
  private static final long[] OFFSET_CODES_CODES =
    FseTableReader.packCodes(OFFSET_CODES_BASE, OFFSET_CODES_BITS);

  private static final FiniteStateEntropy.Table DEFAULT_LITERALS_LENGTH_TABLE =
    new FiniteStateEntropy.Table(6,
      new int[] { 0, 16, 32, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 32, 0, 0, 0, 0, 32, 0, 0, 32,
        0, 32, 0, 32, 0, 0, 32, 0, 32, 0, 32, 0, 0, 16, 32, 0, 0, 48, 16, 32, 32, 32, 32, 32, 32,
        32, 32, 0, 32, 32, 32, 32, 32, 32, 0, 0, 0, 0 },
      new byte[] { 0, 0, 1, 3, 4, 6, 7, 9, 10, 12, 14, 16, 18, 19, 21, 22, 24, 25, 26, 27, 29, 31,
        0, 1, 2, 4, 5, 7, 8, 10, 11, 13, 16, 17, 19, 20, 22, 23, 25, 25, 26, 28, 30, 0, 1, 2, 3, 5,
        6, 8, 9, 11, 12, 15, 17, 18, 20, 21, 23, 24, 35, 34, 33, 32 },
      new byte[] { 4, 4, 5, 5, 5, 5, 5, 5, 5, 5, 6, 5, 5, 5, 5, 5, 5, 5, 5, 6, 6, 6, 4, 4, 5, 5, 5,
        5, 5, 5, 5, 6, 5, 5, 5, 5, 5, 5, 4, 4, 5, 6, 6, 4, 4, 5, 5, 5, 5, 5, 5, 5, 5, 6, 5, 5, 5, 5,
        5, 5, 6, 6, 6, 6 });

  private static final FiniteStateEntropy.Table DEFAULT_OFFSET_CODES_TABLE =
    new FiniteStateEntropy.Table(5,
      new int[] { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 0, 0, 0, 0, 16, 0, 0, 0, 16, 0,
        0, 0, 0, 0, 0, 0 },
      new byte[] { 0, 6, 9, 15, 21, 3, 7, 12, 18, 23, 5, 8, 14, 20, 2, 7, 11, 17, 22, 4, 8, 13, 19,
        1, 6, 10, 16, 28, 27, 26, 25, 24 },
      new byte[] { 5, 4, 5, 5, 5, 5, 4, 5, 5, 5, 5, 4, 5, 5, 5, 4, 5, 5, 5, 5, 4, 5, 5, 5, 4, 5, 5,
        5, 5, 5, 5, 5 });

  private static final FiniteStateEntropy.Table DEFAULT_MATCH_LENGTH_TABLE =
    new FiniteStateEntropy.Table(6,
      new int[] { 0, 0, 32, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 16, 0, 32, 0,
        32, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 32, 48, 16, 32, 32, 32, 32, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0 },
      new byte[] { 0, 1, 2, 3, 5, 6, 8, 10, 13, 16, 19, 22, 25, 28, 31, 33, 35, 37, 39, 41, 43, 45,
        1, 2, 3, 4, 6, 7, 9, 12, 15, 18, 21, 24, 27, 30, 32, 34, 36, 38, 40, 42, 44, 1, 1, 2, 4, 5,
        7, 8, 11, 14, 17, 20, 23, 26, 29, 52, 51, 50, 49, 48, 47, 46 },
      new byte[] { 6, 4, 5, 5, 5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 4, 4, 5, 5, 5,
        5, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 4, 4, 4, 5, 5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 6,
        6, 6, 6, 6, 6, 6 });

  // extra space to allow for long-at-a-time copy
  private final byte[] literals = new byte[MAX_BLOCK_SIZE + SIZE_OF_LONG];

  // current buffer containing literals
  private Object literalsBase;
  private long literalsAddress;
  private long literalsLimit;

  private final int[] previousOffsets = new int[3];

  private final FiniteStateEntropy.Table literalsLengthTable =
    new FiniteStateEntropy.Table(LITERAL_LENGTH_TABLE_LOG);
  private final FiniteStateEntropy.Table offsetCodesTable =
    new FiniteStateEntropy.Table(OFFSET_TABLE_LOG);
  private final FiniteStateEntropy.Table matchLengthTable =
    new FiniteStateEntropy.Table(MATCH_LENGTH_TABLE_LOG);

  private FiniteStateEntropy.Table currentLiteralsLengthTable;
  private FiniteStateEntropy.Table currentOffsetCodesTable;
  private FiniteStateEntropy.Table currentMatchLengthTable;

  // Decoding tables for byte array input and output, built from the current tables when they
  // change; each records the table it was built from, or null when it must be rebuilt
  private final long[] literalsLengthDecode = new long[1 << LITERAL_LENGTH_TABLE_LOG];
  private final long[] offsetCodesDecode = new long[1 << OFFSET_TABLE_LOG];
  private final long[] matchLengthDecode = new long[1 << MATCH_LENGTH_TABLE_LOG];
  private FiniteStateEntropy.Table literalsLengthDecodeSource;
  private FiniteStateEntropy.Table offsetCodesDecodeSource;
  private FiniteStateEntropy.Table matchLengthDecodeSource;

  private final Huffman huffman = new Huffman();
  private final FseTableReader fse = new FseTableReader();

  /** Decodes the sequences of a block when its input, output and literals are byte arrays. */
  private final ZstdArraySequenceDecoder sequenceDecoder;

  ZstdFrameDecompressor() {
    this(ZstdArraySequenceDecoder.INSTANCE);
  }

  /**
   * A decompressor that decodes the sequences of blocks in byte arrays with the given decoder, for
   * tests that compare decoders.
   */
  ZstdFrameDecompressor(ZstdArraySequenceDecoder sequenceDecoder) {
    this.sequenceDecoder = sequenceDecoder;
  }

  public int decompress(final Object inputBase, final long inputAddress, final long inputLimit,
    final Object outputBase, final long outputAddress, final long outputLimit) {
    // Every frame is read and checked, also when there is no room for output
    long input = inputAddress;
    long output = outputAddress;

    while (input < inputLimit) {
      verify(inputLimit - input >= SIZE_OF_INT, input, "Not enough input bytes");
      if (MEM.getInt(inputBase, input) != MAGIC_NUMBER) {
        // A skippable frame, which is skipped, or not a frame
        input += skipSkippableFrame(inputBase, input, inputLimit);
        continue;
      }
      input += SIZE_OF_INT;
      reset();
      long outputStart = output;

      FrameHeader frameHeader = readFrameHeader(inputBase, input, inputLimit);
      input += frameHeader.headerSize;
      final int blockSizeMax = frameHeader.blockSizeMax();
      final int lookBack = frameHeader.computeRequiredOutputBufferLookBackSize();

      boolean lastBlock;
      do {
        verify(input + SIZE_OF_BLOCK_HEADER <= inputLimit, input, "Not enough input bytes");

        // read block header
        int header = get24BitLittleEndian(inputBase, input);
        input += SIZE_OF_BLOCK_HEADER;

        lastBlock = (header & 1) != 0;
        int blockType = (header >>> 1) & 0b11;
        int blockSize = (header >>> 3) & 0x1F_FFFF; // 21 bits
        // the block size of every block type, and the decoded size of an RLE block
        verify(blockSize <= blockSizeMax, input, "Block size too large");

        int decodedSize;
        switch (blockType) {
          case RAW_BLOCK:
            verify(input + blockSize <= inputLimit, input, "Not enough input bytes");
            decodedSize =
              decodeRawBlock(inputBase, input, blockSize, outputBase, output, outputLimit);
            input += blockSize;
            break;
          case RLE_BLOCK:
            verify(input + 1 <= inputLimit, input, "Not enough input bytes");
            decodedSize =
              decodeRleBlock(blockSize, inputBase, input, outputBase, output, outputLimit);
            input += 1;
            break;
          case COMPRESSED_BLOCK:
            verify(input + blockSize <= inputLimit, input, "Not enough input bytes");
            // Matches may copy from the frame's output, at most the window before the block, as
            // the streaming decoder allows
            decodedSize = decodeCompressedBlock(inputBase, input, blockSize, outputBase, output,
              outputLimit, Math.max(outputStart, output - lookBack));
            verify(decodedSize <= blockSizeMax, input, "Decoded block size too large");
            input += blockSize;
            break;
          default:
            throw fail(input, "Invalid block type");
        }

        output += decodedSize;
      } while (!lastBlock);

      verifyContentSize(frameHeader, output - outputStart, input);

      if (frameHeader.hasChecksum) {
        int decodedFrameSize = (int) (output - outputStart);

        long hash = XxHash64.hash(0, outputBase, outputStart, decodedFrameSize);

        verify(input + SIZE_OF_INT <= inputLimit, input, "Not enough input bytes");
        int checksum = MEM.getInt(inputBase, input);
        if (checksum != (int) hash) {
          throw new MalformedInputException(input, format("Bad checksum. Expected: %s, actual: %s",
            Integer.toHexString(checksum), Integer.toHexString((int) hash)));
        }

        input += SIZE_OF_INT;
      }
    }

    return (int) (output - outputAddress);
  }

  void reset() {
    previousOffsets[0] = 1;
    previousOffsets[1] = 4;
    previousOffsets[2] = 8;

    currentLiteralsLengthTable = null;
    currentOffsetCodesTable = null;
    currentMatchLengthTable = null;
    literalsLengthDecodeSource = null;
    offsetCodesDecodeSource = null;
    matchLengthDecodeSource = null;

    huffman.reset();
  }

  static int decodeRawBlock(Object inputBase, long inputAddress, int blockSize, Object outputBase,
    long outputAddress, long outputLimit) {
    verify(outputAddress + blockSize <= outputLimit, inputAddress, "Output buffer too small");

    MEM.copyMemory(inputBase, inputAddress, outputBase, outputAddress, blockSize);
    return blockSize;
  }

  static int decodeRleBlock(int size, Object inputBase, long inputAddress, Object outputBase,
    long outputAddress, long outputLimit) {
    verify(outputAddress + size <= outputLimit, inputAddress, "Output buffer too small");

    long output = outputAddress;
    long value = MEM.getByte(inputBase, inputAddress) & 0xFFL;

    int remaining = size;
    if (remaining >= SIZE_OF_LONG) {
      long packed = value | (value << 8) | (value << 16) | (value << 24) | (value << 32)
        | (value << 40) | (value << 48) | (value << 56);

      do {
        MEM.putLong(outputBase, output, packed);
        output += SIZE_OF_LONG;
        remaining -= SIZE_OF_LONG;
      } while (remaining >= SIZE_OF_LONG);
    }

    for (int i = 0; i < remaining; i++) {
      MEM.putByte(outputBase, output, (byte) value);
      output++;
    }

    return size;
  }

  /**
   * Fails unless the frame's decoded size is its declared content size, when it declares one.
   */
  static void verifyContentSize(FrameHeader frameHeader, long decodedSize, long input) {
    if (frameHeader.contentSize >= 0 && decodedSize != frameHeader.contentSize) {
      throw new MalformedInputException(input, "Frame decoded to " + decodedSize
        + " bytes, but its header declares " + frameHeader.contentSize);
    }
  }

  /**
   * Decodes a compressed block whose size the caller has checked against the frame's largest block
   * size. The frame's window was checked when its header was read.
   */
  int decodeCompressedBlock(Object inputBase, final long inputAddress, int blockSize,
    Object outputBase, long outputAddress, long outputLimit, long outputAbsoluteBaseAddress) {
    long inputLimit = inputAddress + blockSize;
    long input = inputAddress;

    verify(blockSize <= MAX_BLOCK_SIZE, input, "Expected match length table to be present");
    verify(blockSize >= MIN_BLOCK_SIZE, input, "Compressed block size too small");

    // decode literals
    int literalsBlockType = MEM.getByte(inputBase, input) & 0b11;

    switch (literalsBlockType) {
      case RAW_LITERALS_BLOCK: {
        input += decodeRawLiterals(inputBase, input, inputLimit);
        break;
      }
      case RLE_LITERALS_BLOCK: {
        input += decodeRleLiterals(inputBase, input, blockSize);
        break;
      }
      case TREELESS_LITERALS_BLOCK:
        verify(huffman.isLoaded(), input, "Dictionary is corrupted");
      case COMPRESSED_LITERALS_BLOCK: {
        input += decodeCompressedLiterals(inputBase, input, blockSize, literalsBlockType);
        break;
      }
      default:
        throw fail(input, "Invalid literals block encoding type");
    }

    return decompressSequences(inputBase, input, inputAddress + blockSize, outputBase,
      outputAddress, outputLimit, literalsBase, literalsAddress, literalsLimit,
      outputAbsoluteBaseAddress);
  }

  @SuppressWarnings("checkstyle:MethodLength")
  private int decompressSequences(final Object inputBase, final long inputAddress,
    final long inputLimit, final Object outputBase, final long outputAddress,
    final long outputLimit, final Object literalsBase, final long literalsAddress,
    final long literalsLimit, long outputAbsoluteBaseAddress) {
    final long fastOutputLimit = outputLimit - SIZE_OF_LONG;
    final long fastMatchOutputLimit = fastOutputLimit - SIZE_OF_LONG;

    long input = inputAddress;
    long output = outputAddress;

    long literalsInput = literalsAddress;

    int size = (int) (inputLimit - inputAddress);
    verify(size >= MIN_SEQUENCES_SIZE, input, "Not enough input bytes");

    // decode header
    int sequenceCount = MEM.getByte(inputBase, input++) & 0xFF;
    if (sequenceCount != 0) {
      if (sequenceCount == 255) {
        verify(input + SIZE_OF_SHORT <= inputLimit, input, "Not enough input bytes");
        sequenceCount = (MEM.getShort(inputBase, input) & 0xFFFF) + LONG_NUMBER_OF_SEQUENCES;
        input += SIZE_OF_SHORT;
      } else if (sequenceCount > 127) {
        verify(input < inputLimit, input, "Not enough input bytes");
        sequenceCount = ((sequenceCount - 128) << 8) + (MEM.getByte(inputBase, input++) & 0xFF);
      }

      // the compression modes; each table and the bit stream after them check their own sizes
      verify(input < inputLimit, input, "Not enough input bytes");

      byte type = MEM.getByte(inputBase, input);
      // the low two bits of the compression modes are reserved and must be zero
      verify((type & 0b11) == 0, input, "Reserved bits of the sequence compression modes are set");
      input++;

      int literalsLengthType = (type & 0xFF) >>> 6;
      int offsetCodesType = (type >>> 4) & 0b11;
      int matchLengthType = (type >>> 2) & 0b11;

      // the array kernels decode with tables of their own, which a table read from the input is
      // written to as it is read
      final boolean arrays = inputBase instanceof byte[] && outputBase instanceof byte[]
        && literalsBase instanceof byte[];
      input = computeLiteralsTable(literalsLengthType, inputBase, input, inputLimit, arrays);
      input = computeOffsetsTable(offsetCodesType, inputBase, input, inputLimit, arrays);
      input = computeMatchLengthTable(matchLengthType, inputBase, input, inputLimit, arrays);

      if (arrays) {
        if (literalsLengthDecodeSource != currentLiteralsLengthTable) {
          sequenceDecoder.buildDecodeTable(currentLiteralsLengthTable, LITERALS_LENGTH_BASE,
            LITERALS_LENGTH_BITS, literalsLengthDecode);
          literalsLengthDecodeSource = currentLiteralsLengthTable;
        }
        if (offsetCodesDecodeSource != currentOffsetCodesTable) {
          sequenceDecoder.buildDecodeTable(currentOffsetCodesTable, OFFSET_CODES_BASE,
            OFFSET_CODES_BITS, offsetCodesDecode);
          offsetCodesDecodeSource = currentOffsetCodesTable;
        }
        if (matchLengthDecodeSource != currentMatchLengthTable) {
          sequenceDecoder.buildDecodeTable(currentMatchLengthTable, MATCH_LENGTH_BASE,
            MATCH_LENGTH_BITS, matchLengthDecode);
          matchLengthDecodeSource = currentMatchLengthTable;
        }
        return sequenceDecoder.decode((byte[]) inputBase, (int) input, (int) inputLimit,
          sequenceCount, literalsLengthDecode, currentLiteralsLengthTable.log2Size,
          offsetCodesDecode, currentOffsetCodesTable.log2Size, matchLengthDecode,
          currentMatchLengthTable.log2Size, previousOffsets, (byte[]) outputBase,
          (int) outputAddress, (int) outputLimit, (int) outputAbsoluteBaseAddress,
          (byte[]) literalsBase, (int) literalsAddress, (int) literalsLimit);
      }

      // decompress sequences
      BitInputStream.Initializer initializer =
        new BitInputStream.Initializer(inputBase, input, inputLimit);
      initializer.initialize();
      int bitsConsumed = initializer.getBitsConsumed();
      long bits = initializer.getBits();
      long currentAddress = initializer.getCurrentAddress();

      FiniteStateEntropy.Table currentLiteralsLengthTable = this.currentLiteralsLengthTable;
      FiniteStateEntropy.Table currentOffsetCodesTable = this.currentOffsetCodesTable;
      FiniteStateEntropy.Table currentMatchLengthTable = this.currentMatchLengthTable;

      int literalsLengthState =
        (int) peekBits(bitsConsumed, bits, currentLiteralsLengthTable.log2Size);
      bitsConsumed += currentLiteralsLengthTable.log2Size;

      int offsetCodesState = (int) peekBits(bitsConsumed, bits, currentOffsetCodesTable.log2Size);
      bitsConsumed += currentOffsetCodesTable.log2Size;

      int matchLengthState = (int) peekBits(bitsConsumed, bits, currentMatchLengthTable.log2Size);
      bitsConsumed += currentMatchLengthTable.log2Size;

      int[] previousOffsets = this.previousOffsets;

      byte[] literalsLengthNumbersOfBits = currentLiteralsLengthTable.numberOfBits;
      int[] literalsLengthNewStates = currentLiteralsLengthTable.newState;
      byte[] literalsLengthSymbols = currentLiteralsLengthTable.symbol;

      byte[] matchLengthNumbersOfBits = currentMatchLengthTable.numberOfBits;
      int[] matchLengthNewStates = currentMatchLengthTable.newState;
      byte[] matchLengthSymbols = currentMatchLengthTable.symbol;

      byte[] offsetCodesNumbersOfBits = currentOffsetCodesTable.numberOfBits;
      int[] offsetCodesNewStates = currentOffsetCodesTable.newState;
      byte[] offsetCodesSymbols = currentOffsetCodesTable.symbol;

      while (sequenceCount > 0) {
        sequenceCount--;

        BitInputStream.Loader loader =
          new BitInputStream.Loader(inputBase, input, currentAddress, bits, bitsConsumed);
        loader.load();
        bitsConsumed = loader.getBitsConsumed();
        bits = loader.getBits();
        currentAddress = loader.getCurrentAddress();
        // a stream that has run out has no bits left for this sequence
        verify(!loader.isOverflow(), input, "Not all sequences were consumed");

        // decode sequence
        int literalsLengthCode = literalsLengthSymbols[literalsLengthState];
        int matchLengthCode = matchLengthSymbols[matchLengthState];
        int offsetCode = offsetCodesSymbols[offsetCodesState];

        int literalsLengthBits = LITERALS_LENGTH_BITS[literalsLengthCode];
        int matchLengthBits = MATCH_LENGTH_BITS[matchLengthCode];
        int offsetBits = offsetCode;

        int offset = OFFSET_CODES_BASE[offsetCode];
        if (offsetCode > 0) {
          offset += peekBits(bitsConsumed, bits, offsetBits);
          bitsConsumed += offsetBits;
        }

        if (offsetCode <= 1) {
          if (literalsLengthCode == 0) {
            offset++;
          }

          if (offset != 0) {
            int temp;
            if (offset == 3) {
              temp = previousOffsets[0] - 1;
            } else {
              temp = previousOffsets[offset];
            }

            // a repeat offset of zero is not valid
            verify(temp != 0, input, "Repeat offset is zero");

            if (offset != 1) {
              previousOffsets[2] = previousOffsets[1];
            }
            previousOffsets[1] = previousOffsets[0];
            previousOffsets[0] = temp;

            offset = temp;
          } else {
            offset = previousOffsets[0];
          }
        } else {
          previousOffsets[2] = previousOffsets[1];
          previousOffsets[1] = previousOffsets[0];
          previousOffsets[0] = offset;
        }

        int matchLength = MATCH_LENGTH_BASE[matchLengthCode];
        if (matchLengthCode > 31) {
          matchLength += peekBits(bitsConsumed, bits, matchLengthBits);
          bitsConsumed += matchLengthBits;
        }

        // reload before the literal length bits when the sequence has many extra bits: the offset
        // and match length bits, at most 28 + 16 after the 7 a reload leaves, are within the loaded
        // bits, and so are the literal length bits and the states after it
        int totalBits = literalsLengthBits + matchLengthBits + offsetBits;
        if (
          totalBits
              > 64 - 7 - (LITERAL_LENGTH_TABLE_LOG + MATCH_LENGTH_TABLE_LOG + OFFSET_TABLE_LOG)
        ) {
          BitInputStream.Loader loader1 =
            new BitInputStream.Loader(inputBase, input, currentAddress, bits, bitsConsumed);
          loader1.load();

          bitsConsumed = loader1.getBitsConsumed();
          bits = loader1.getBits();
          currentAddress = loader1.getCurrentAddress();
        }

        int literalsLength = LITERALS_LENGTH_BASE[literalsLengthCode];
        if (literalsLengthCode > 15) {
          literalsLength += peekBits(bitsConsumed, bits, literalsLengthBits);
          bitsConsumed += literalsLengthBits;
        }

        // update the states; none follows the last sequence, whose extra bits end the stream
        if (sequenceCount != 0) {
          int numberOfBits;

          numberOfBits = literalsLengthNumbersOfBits[literalsLengthState];
          literalsLengthState = (int) (literalsLengthNewStates[literalsLengthState]
            + peekBits(bitsConsumed, bits, numberOfBits)); // <= 9 bits
          bitsConsumed += numberOfBits;

          numberOfBits = matchLengthNumbersOfBits[matchLengthState];
          matchLengthState = (int) (matchLengthNewStates[matchLengthState]
            + peekBits(bitsConsumed, bits, numberOfBits)); // <= 9 bits
          bitsConsumed += numberOfBits;

          numberOfBits = offsetCodesNumbersOfBits[offsetCodesState];
          offsetCodesState = (int) (offsetCodesNewStates[offsetCodesState]
            + peekBits(bitsConsumed, bits, numberOfBits)); // <= 8 bits
          bitsConsumed += numberOfBits;
        }

        final long literalOutputLimit = output + literalsLength;
        final long matchOutputLimit = literalOutputLimit + matchLength;

        verify(matchOutputLimit <= outputLimit, input, "Output buffer too small");
        long literalEnd = literalsInput + literalsLength;
        verify(literalEnd <= literalsLimit, input, "Input is corrupted");

        long matchAddress = literalOutputLimit - offset;
        verify(matchAddress >= outputAbsoluteBaseAddress, input, "Input is corrupted");

        if (literalOutputLimit > fastOutputLimit) {
          executeLastSequence(outputBase, output, literalOutputLimit, matchOutputLimit,
            fastOutputLimit, literalsInput, matchAddress);
        } else {
          // copy literals. literalOutputLimit <= fastOutputLimit, so we can copy
          // long at a time with over-copy
          output =
            copyLiterals(outputBase, literalsBase, output, literalsInput, literalOutputLimit);
          copyMatch(outputBase, fastOutputLimit, output, offset, matchOutputLimit, matchAddress,
            matchLength, fastMatchOutputLimit);
        }
        output = matchOutputLimit;
        literalsInput = literalEnd;
      }
      // the bits of the stream not read after the last sequence are none
      verify((int) (currentAddress - input) * 8 + 64 - bitsConsumed == 0, input,
        "Sequence bit stream is not fully consumed");
    } else {
      // a sequences section without sequences is the sequence count alone
      verify(input == inputLimit, input, "Data after a sequence count of zero");
    }

    // last literal segment
    output = copyLastLiteral(input, literalsBase, literalsInput, literalsLimit, outputBase, output,
      outputLimit);

    return (int) (output - outputAddress);
  }

  private static long copyLastLiteral(long input, Object literalsBase, long literalsInput,
    long literalsLimit, Object outputBase, long output, long outputLimit) {
    long lastLiteralsSize = literalsLimit - literalsInput;
    verify(output + lastLiteralsSize <= outputLimit, input, "Output buffer too small");
    MEM.copyMemory(literalsBase, literalsInput, outputBase, output, lastLiteralsSize);
    output += lastLiteralsSize;
    return output;
  }

  private static void copyMatch(Object outputBase, long fastOutputLimit, long output, int offset,
    long matchOutputLimit, long matchAddress, int matchLength, long fastMatchOutputLimit) {
    matchAddress = copyMatchHead(outputBase, output, offset, matchAddress);
    output += SIZE_OF_LONG;
    matchLength -= SIZE_OF_LONG; // first 8 bytes copied above

    copyMatchTail(outputBase, fastOutputLimit, output, matchOutputLimit, matchAddress, matchLength,
      fastMatchOutputLimit);
  }

  private static void copyMatchTail(Object outputBase, long fastOutputLimit, long output,
    long matchOutputLimit, long matchAddress, int matchLength, long fastMatchOutputLimit) {
    // fastMatchOutputLimit is just fastOutputLimit - SIZE_OF_LONG. It needs to be passed in so that
    // it can be computed once for the
    // whole invocation to decompressSequences. Otherwise, we'd just compute it here.
    // If matchOutputLimit is < fastMatchOutputLimit, we know that even after the head (8 bytes) has
    // been copied, the output pointer
    // will be within fastOutputLimit, so it's safe to copy blindly before checking the limit
    // condition
    if (matchOutputLimit < fastMatchOutputLimit) {
      int copied = 0;
      do {
        MEM.putLong(outputBase, output, MEM.getLong(outputBase, matchAddress));
        output += SIZE_OF_LONG;
        matchAddress += SIZE_OF_LONG;
        copied += SIZE_OF_LONG;
      } while (copied < matchLength);
    } else {
      while (output < fastOutputLimit) {
        MEM.putLong(outputBase, output, MEM.getLong(outputBase, matchAddress));
        matchAddress += SIZE_OF_LONG;
        output += SIZE_OF_LONG;
      }

      while (output < matchOutputLimit) {
        MEM.putByte(outputBase, output++, MEM.getByte(outputBase, matchAddress++));
      }
    }
  }

  private static long copyMatchHead(Object outputBase, long output, int offset, long matchAddress) {
    // copy match
    if (offset < 8) {
      // 8 bytes apart so that we can copy long-at-a-time below
      int increment32 = DEC_32_TABLE[offset];
      int decrement64 = DEC_64_TABLE[offset];

      MEM.putByte(outputBase, output, MEM.getByte(outputBase, matchAddress));
      MEM.putByte(outputBase, output + 1, MEM.getByte(outputBase, matchAddress + 1));
      MEM.putByte(outputBase, output + 2, MEM.getByte(outputBase, matchAddress + 2));
      MEM.putByte(outputBase, output + 3, MEM.getByte(outputBase, matchAddress + 3));
      matchAddress += increment32;

      MEM.putInt(outputBase, output + 4, MEM.getInt(outputBase, matchAddress));
      matchAddress -= decrement64;
    } else {
      MEM.putLong(outputBase, output, MEM.getLong(outputBase, matchAddress));
      matchAddress += SIZE_OF_LONG;
    }
    return matchAddress;
  }

  private static long copyLiterals(Object outputBase, Object literalsBase, long output,
    long literalsInput, long literalOutputLimit) {
    long literalInput = literalsInput;
    do {
      MEM.putLong(outputBase, output, MEM.getLong(literalsBase, literalInput));
      output += SIZE_OF_LONG;
      literalInput += SIZE_OF_LONG;
    } while (output < literalOutputLimit);
    output = literalOutputLimit; // correction in case we over-copied
    return output;
  }

  private long computeMatchLengthTable(int matchLengthType, Object inputBase, long input,
    long inputLimit, boolean arrays) {
    switch (matchLengthType) {
      case SEQUENCE_ENCODING_RLE:
        verify(input < inputLimit, input, "Not enough input bytes");

        byte value = MEM.getByte(inputBase, input++);
        verify((value & 0xFF) <= MAX_MATCH_LENGTH_SYMBOL, input,
          "Value exceeds expected maximum value");

        FseTableReader.initializeRleTable(matchLengthTable, value);
        matchLengthDecodeSource = null;
        currentMatchLengthTable = matchLengthTable;
        break;
      case SEQUENCE_ENCODING_BASIC:
        currentMatchLengthTable = DEFAULT_MATCH_LENGTH_TABLE;
        break;
      case SEQUENCE_ENCODING_REPEAT:
        verify(currentMatchLengthTable != null, input, "Expected match length table to be present");
        break;
      case SEQUENCE_ENCODING_COMPRESSED:
        if (arrays) {
          input += fse.readFseTable(matchLengthTable, inputBase, input, inputLimit,
            MAX_MATCH_LENGTH_SYMBOL, MATCH_LENGTH_TABLE_LOG, MATCH_LENGTH_CODES, matchLengthDecode);
          matchLengthDecodeSource = matchLengthTable;
        } else {
          input += fse.readFseTable(matchLengthTable, inputBase, input, inputLimit,
            MAX_MATCH_LENGTH_SYMBOL, MATCH_LENGTH_TABLE_LOG);
          matchLengthDecodeSource = null;
        }
        currentMatchLengthTable = matchLengthTable;
        break;
      default:
        throw fail(input, "Invalid match length encoding type");
    }
    return input;
  }

  private long computeOffsetsTable(int offsetCodesType, Object inputBase, long input,
    long inputLimit, boolean arrays) {
    switch (offsetCodesType) {
      case SEQUENCE_ENCODING_RLE:
        verify(input < inputLimit, input, "Not enough input bytes");

        byte value = MEM.getByte(inputBase, input++);
        verify((value & 0xFF) <= DEFAULT_MAX_OFFSET_CODE_SYMBOL, input,
          "Value exceeds expected maximum value");

        FseTableReader.initializeRleTable(offsetCodesTable, value);
        offsetCodesDecodeSource = null;
        currentOffsetCodesTable = offsetCodesTable;
        break;
      case SEQUENCE_ENCODING_BASIC:
        currentOffsetCodesTable = DEFAULT_OFFSET_CODES_TABLE;
        break;
      case SEQUENCE_ENCODING_REPEAT:
        verify(currentOffsetCodesTable != null, input, "Expected match length table to be present");
        break;
      case SEQUENCE_ENCODING_COMPRESSED:
        if (arrays) {
          input += fse.readFseTable(offsetCodesTable, inputBase, input, inputLimit,
            DEFAULT_MAX_OFFSET_CODE_SYMBOL, OFFSET_TABLE_LOG, OFFSET_CODES_CODES,
            offsetCodesDecode);
          offsetCodesDecodeSource = offsetCodesTable;
        } else {
          input += fse.readFseTable(offsetCodesTable, inputBase, input, inputLimit,
            DEFAULT_MAX_OFFSET_CODE_SYMBOL, OFFSET_TABLE_LOG);
          offsetCodesDecodeSource = null;
        }
        currentOffsetCodesTable = offsetCodesTable;
        break;
      default:
        throw fail(input, "Invalid offset code encoding type");
    }
    return input;
  }

  private long computeLiteralsTable(int literalsLengthType, Object inputBase, long input,
    long inputLimit, boolean arrays) {
    switch (literalsLengthType) {
      case SEQUENCE_ENCODING_RLE:
        verify(input < inputLimit, input, "Not enough input bytes");

        byte value = MEM.getByte(inputBase, input++);
        verify((value & 0xFF) <= MAX_LITERALS_LENGTH_SYMBOL, input,
          "Value exceeds expected maximum value");

        FseTableReader.initializeRleTable(literalsLengthTable, value);
        literalsLengthDecodeSource = null;
        currentLiteralsLengthTable = literalsLengthTable;
        break;
      case SEQUENCE_ENCODING_BASIC:
        currentLiteralsLengthTable = DEFAULT_LITERALS_LENGTH_TABLE;
        break;
      case SEQUENCE_ENCODING_REPEAT:
        verify(currentLiteralsLengthTable != null, input,
          "Expected match length table to be present");
        break;
      case SEQUENCE_ENCODING_COMPRESSED:
        if (arrays) {
          input += fse.readFseTable(literalsLengthTable, inputBase, input, inputLimit,
            MAX_LITERALS_LENGTH_SYMBOL, LITERAL_LENGTH_TABLE_LOG, LITERALS_LENGTH_CODES,
            literalsLengthDecode);
          literalsLengthDecodeSource = literalsLengthTable;
        } else {
          input += fse.readFseTable(literalsLengthTable, inputBase, input, inputLimit,
            MAX_LITERALS_LENGTH_SYMBOL, LITERAL_LENGTH_TABLE_LOG);
          literalsLengthDecodeSource = null;
        }
        currentLiteralsLengthTable = literalsLengthTable;
        break;
      default:
        throw fail(input, "Invalid literals length encoding type");
    }
    return input;
  }

  private void executeLastSequence(Object outputBase, long output, long literalOutputLimit,
    long matchOutputLimit, long fastOutputLimit, long literalInput, long matchAddress) {
    // copy literals
    if (output < fastOutputLimit) {
      // wild copy
      do {
        MEM.putLong(outputBase, output, MEM.getLong(literalsBase, literalInput));
        output += SIZE_OF_LONG;
        literalInput += SIZE_OF_LONG;
      } while (output < fastOutputLimit);

      literalInput -= output - fastOutputLimit;
      output = fastOutputLimit;
    }

    while (output < literalOutputLimit) {
      MEM.putByte(outputBase, output, MEM.getByte(literalsBase, literalInput));
      output++;
      literalInput++;
    }

    // copy match
    while (output < matchOutputLimit) {
      MEM.putByte(outputBase, output, MEM.getByte(outputBase, matchAddress));
      output++;
      matchAddress++;
    }
  }

  private int decodeCompressedLiterals(Object inputBase, final long inputAddress, int blockSize,
    int literalsBlockType) {
    long input = inputAddress;
    verify(blockSize >= 5, input, "Not enough input bytes");

    // compressed
    int compressedSize;
    int uncompressedSize;
    boolean singleStream = false;
    int headerSize;
    int type = (MEM.getByte(inputBase, input) >> 2) & 0b11;
    switch (type) {
      case 0:
        singleStream = true;
      case 1: {
        int header = MEM.getInt(inputBase, input);

        headerSize = 3;
        uncompressedSize = (header >>> 4) & mask(10);
        compressedSize = (header >>> 14) & mask(10);
        break;
      }
      case 2: {
        int header = MEM.getInt(inputBase, input);

        headerSize = 4;
        uncompressedSize = (header >>> 4) & mask(14);
        compressedSize = (header >>> 18) & mask(14);
        break;
      }
      case 3: {
        // read 5 little-endian bytes
        long header = MEM.getByte(inputBase, input) & 0xFF
          | (MEM.getInt(inputBase, input + 1) & 0xFFFF_FFFFL) << 8;

        headerSize = 5;
        uncompressedSize = (int) ((header >>> 4) & mask(18));
        compressedSize = (int) ((header >>> 22) & mask(18));
        break;
      }
      default:
        throw fail(input, "Invalid literals header size type");
    }

    verify(uncompressedSize <= MAX_BLOCK_SIZE, input, "Block exceeds maximum size");
    verify(singleStream || uncompressedSize >= MIN_LITERALS_FOR_4_STREAMS, input,
      "Not enough literals for four streams");
    verify(headerSize + compressedSize <= blockSize, input, "Input is corrupted");

    input += headerSize;

    long inputLimit = input + compressedSize;
    if (literalsBlockType != TREELESS_LITERALS_BLOCK) {
      input += huffman.readTable(inputBase, input, compressedSize);
    }

    literalsBase = literals;
    literalsAddress = 0;
    literalsLimit = uncompressedSize;

    if (inputBase instanceof byte[]) {
      if (singleStream) {
        HuffmanArrayDecoder.INSTANCE.decodeSingleStream(huffman.getTable(), huffman.getTableLog(),
          (byte[]) inputBase, (int) input, (int) inputLimit, literals, 0, uncompressedSize);
      } else {
        HuffmanArrayDecoder.INSTANCE.decode4Streams(huffman.getTable(), huffman.getTableLog(),
          (byte[]) inputBase, (int) input, (int) inputLimit, literals, 0, uncompressedSize);
      }
    } else if (singleStream) {
      huffman.decodeSingleStream(inputBase, input, inputLimit, literals, literalsAddress,
        literalsLimit);
    } else {
      huffman.decode4Streams(inputBase, input, inputLimit, literals, literalsAddress,
        literalsLimit);
    }

    return headerSize + compressedSize;
  }

  private int decodeRleLiterals(Object inputBase, final long inputAddress, int blockSize) {
    long input = inputAddress;
    int outputSize;

    int type = (MEM.getByte(inputBase, input) >> 2) & 0b11;
    switch (type) {
      case 0:
      case 2:
        outputSize = (MEM.getByte(inputBase, input) & 0xFF) >>> 3;
        input++;
        break;
      case 1:
        outputSize = (MEM.getShort(inputBase, input) & 0xFFFF) >>> 4;
        input += 2;
        break;
      case 3:
        // we need at least 4 bytes (3 for the header, 1 for the payload)
        verify(blockSize >= SIZE_OF_INT, input, "Not enough input bytes");
        outputSize = (MEM.getInt(inputBase, input) & 0xFF_FFFF) >>> 4;
        input += 3;
        break;
      default:
        throw fail(input, "Invalid RLE literals header encoding type");
    }

    verify(outputSize <= MAX_BLOCK_SIZE, input, "Output exceeds maximum block size");

    byte value = MEM.getByte(inputBase, input++);
    Arrays.fill(literals, 0, outputSize + SIZE_OF_LONG, value);

    literalsBase = literals;
    literalsAddress = 0;
    literalsLimit = outputSize;

    return (int) (input - inputAddress);
  }

  private int decodeRawLiterals(Object inputBase, final long inputAddress, long inputLimit) {
    long input = inputAddress;
    int type = (MEM.getByte(inputBase, input) >> 2) & 0b11;

    int literalSize;
    switch (type) {
      case 0:
      case 2:
        literalSize = (MEM.getByte(inputBase, input) & 0xFF) >>> 3;
        input++;
        break;
      case 1:
        literalSize = (MEM.getShort(inputBase, input) & 0xFFFF) >>> 4;
        input += 2;
        break;
      case 3:
        // read 3 little-endian bytes
        int header = ((MEM.getByte(inputBase, input) & 0xFF)
          | ((MEM.getShort(inputBase, input + 1) & 0xFFFF) << 8));

        literalSize = header >>> 4;
        input += 3;
        break;
      default:
        throw fail(input, "Invalid raw literals header encoding type");
    }

    verify(input + literalSize <= inputLimit, input, "Not enough input bytes");

    // Set literals pointer to [input, literalSize], but only if we can copy 8 bytes at a time
    // during sequence decoding
    // Otherwise, copy literals into buffer that's big enough to guarantee that
    if (literalSize > (inputLimit - input) - SIZE_OF_LONG) {
      literalsBase = literals;
      literalsAddress = 0;
      literalsLimit = literalSize;

      MEM.copyMemory(inputBase, input, literals, literalsAddress, literalSize);
      Arrays.fill(literals, literalSize, literalSize + SIZE_OF_LONG, (byte) 0);
    } else {
      literalsBase = inputBase;
      literalsAddress = input;
      literalsLimit = literalsAddress + literalSize;
    }
    input += literalSize;

    return (int) (input - inputAddress);
  }

  static FrameHeader readFrameHeader(final Object inputBase, final long inputAddress,
    final long inputLimit) {
    long input = inputAddress;
    verify(input < inputLimit, input, "Not enough input bytes");

    int frameHeaderDescriptor = MEM.getByte(inputBase, input++) & 0xFF;
    boolean singleSegment = (frameHeaderDescriptor & 0b100000) != 0;
    int dictionaryDescriptor = frameHeaderDescriptor & 0b11;
    int contentSizeDescriptor = frameHeaderDescriptor >>> 6;
    verify((frameHeaderDescriptor & RESERVED_DESCRIPTOR_BIT) == 0, input,
      "Reserved frame header bit is set");

    int headerSize = 1 + (singleSegment ? 0 : 1)
      + (dictionaryDescriptor == 0 ? 0 : (1 << (dictionaryDescriptor - 1)))
      + (contentSizeDescriptor == 0 ? (singleSegment ? 1 : 0) : (1 << contentSizeDescriptor));

    verify(headerSize <= inputLimit - inputAddress, input, "Not enough input bytes");

    // decode window size, in long arithmetic: the descriptor can describe windows of up to 2^41 +
    // 7 * 2^38 bytes, which are refused here, before anything is sized from them
    int windowSize = -1;
    if (!singleSegment) {
      int windowDescriptor = MEM.getByte(inputBase, input++) & 0xFF;
      int exponent = windowDescriptor >>> 3;
      int mantissa = windowDescriptor & 0b111;

      long base = 1L << (MIN_WINDOW_LOG + exponent);
      long window = base + (base >>> 3) * mantissa;
      verify(window <= MAX_WINDOW_SIZE, input, "Window size too large");
      windowSize = (int) window;
    }

    // decode dictionary id
    long dictionaryId = -1;
    switch (dictionaryDescriptor) {
      case 1:
        dictionaryId = MEM.getByte(inputBase, input) & 0xFF;
        input += SIZE_OF_BYTE;
        break;
      case 2:
        dictionaryId = MEM.getShort(inputBase, input) & 0xFFFF;
        input += SIZE_OF_SHORT;
        break;
      case 3:
        dictionaryId = MEM.getInt(inputBase, input) & 0xFFFF_FFFFL;
        input += SIZE_OF_INT;
        break;
      default:
        // 0: the frame has no dictionary id
    }
    verify(dictionaryId == -1, input, "Custom dictionaries not supported");

    // decode content size
    long contentSize = -1;
    switch (contentSizeDescriptor) {
      case 0:
        if (singleSegment) {
          contentSize = MEM.getByte(inputBase, input) & 0xFF;
          input += SIZE_OF_BYTE;
        }
        break;
      case 1:
        contentSize = MEM.getShort(inputBase, input) & 0xFFFF;
        contentSize += 256;
        input += SIZE_OF_SHORT;
        break;
      case 2:
        contentSize = MEM.getInt(inputBase, input) & 0xFFFF_FFFFL;
        input += SIZE_OF_INT;
        break;
      case 3:
        contentSize = MEM.getLong(inputBase, input);
        input += SIZE_OF_LONG;
        break;
      default:
        // not reached, the descriptor is two bits
    }

    // an eight byte content size can be too large for a long; no decoder output can be that large
    verify(contentSizeDescriptor != 3 || contentSize >= 0, input, "Content size out of range");
    // a single segment frame has no window descriptor: its window is its content size, which must
    // be within the limit
    verify(!singleSegment || contentSize <= MAX_WINDOW_SIZE, input, "Window size too large");

    boolean hasChecksum = (frameHeaderDescriptor & 0b100) != 0;

    return new FrameHeader(input - inputAddress, windowSize, contentSize, dictionaryId,
      hasChecksum);
  }

  public static long getDecompressedSize(final Object inputBase, final long inputAddress,
    final long inputLimit) {
    long input = inputAddress;
    input += verifyMagic(inputBase, input, inputLimit);
    return readFrameHeader(inputBase, input, inputLimit).contentSize;
  }

  /**
   * Returns the size of the skippable frame at the given address, as the reference decoder skips
   * skippable frames wherever a frame may start.
   * @throws MalformedInputException if there is no skippable frame at the address, or it is
   *                                 truncated
   */
  static long skipSkippableFrame(Object inputBase, long inputAddress, long inputLimit) {
    verify(inputLimit - inputAddress >= SIZE_OF_INT, inputAddress, "Not enough input bytes");
    int magic = MEM.getInt(inputBase, inputAddress);
    if (!isSkippableMagic(magic)) {
      // Fails with the reason
      verifyMagic(inputBase, inputAddress, inputLimit);
    }
    verify(inputLimit - inputAddress >= SKIPPABLE_FRAME_HEADER_SIZE, inputAddress,
      "Not enough input bytes");
    long size = MEM.getInt(inputBase, inputAddress + SIZE_OF_INT) & 0xFFFF_FFFFL;
    verify(size <= inputLimit - inputAddress - SKIPPABLE_FRAME_HEADER_SIZE, inputAddress,
      "Not enough input bytes");
    return SKIPPABLE_FRAME_HEADER_SIZE + size;
  }

  /** Whether the little-endian integer is one of the sixteen skippable frame magic numbers. */
  static boolean isSkippableMagic(int magic) {
    return (magic & SKIPPABLE_MAGIC_MASK) == SKIPPABLE_MAGIC_NUMBER;
  }

  static int verifyMagic(Object inputBase, long inputAddress, long inputLimit) {
    verify(inputLimit - inputAddress >= 4, inputAddress, "Not enough input bytes");

    int magic = MEM.getInt(inputBase, inputAddress);
    if (magic != MAGIC_NUMBER) {
      if (magic == V07_MAGIC_NUMBER) {
        throw new MalformedInputException(inputAddress,
          "Data encoded in unsupported ZSTD v0.7 format");
      }
      throw new MalformedInputException(inputAddress,
        "Invalid magic prefix: " + Integer.toHexString(magic));
    }

    return SIZE_OF_INT;
  }
}
