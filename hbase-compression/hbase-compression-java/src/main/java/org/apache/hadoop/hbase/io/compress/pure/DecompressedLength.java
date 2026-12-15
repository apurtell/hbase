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

import java.io.IOException;
import java.nio.ByteBuffer;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Computes how many bytes a compressed chunk decompresses to, from the chunk's own format, without
 * decompressing it.
 * <p>
 * The Hadoop block stream framing used by these codecs records the uncompressed length of a block
 * but not of each compressed chunk within it, and a chunk can be larger than the reader's
 * configured buffer when the writer was configured with a larger buffer. {@link HadoopDecompressor}
 * uses these methods to size its output buffer for such a chunk. Each method reads the chunk
 * between the buffer's position and limit with absolute reads, so the buffer is not changed,
 * validates the format as it goes, and throws an {@link IOException} if the chunk is malformed.
 */
@InterfaceAudience.Private
final class DecompressedLength {

  /** The largest array most JVMs will allocate. */
  private static final int MAX_ARRAY_LENGTH = Integer.MAX_VALUE - 8;

  private static final int LZ4_MIN_MATCH = 4;

  private static final int SNAPPY_MAX_EXPANSION = 22;

  private static final int ZSTD_MAGIC = 0xFD2FB528;
  private static final int ZSTD_SKIPPABLE_MAGIC = 0x184D2A50;
  private static final int ZSTD_SKIPPABLE_MAGIC_MASK = 0xFFFFFFF0;
  private static final int ZSTD_MAX_BLOCK_SIZE = 128 * 1024;
  private static final int[] ZSTD_DICTIONARY_ID_SIZES = { 0, 1, 2, 4 };

  private DecompressedLength() {
  }

  /**
   * Returns the decompressed length of an LZO1X chunk, which may hold more than one LZO1X block.
   * The commands are parsed as the decompressor parses them, summing literal and match lengths.
   */
  static int lzo(ByteBuffer in) throws IOException {
    int pos = in.position();
    final int limit = in.limit();
    long output = 0;
    while (pos < limit) {
      boolean firstCommand = true;
      int lastLiteralLength = 0;
      while (true) {
        require(pos, 1, limit, "LZO");
        final int command = in.get(pos++) & 0xFF;
        long matchLength;
        long matchOffset;
        long literalLength;
        if ((command & 0xF0) == 0) {
          if (lastLiteralLength == 0) {
            // 0b0000_LLLL (0bLLLL_LLLL)*: four or more literals only
            matchLength = 0;
            matchOffset = 0;
            literalLength = command & 0x0F;
            if (literalLength == 0) {
              literalLength = 0x0F;
              int nextByte = 0;
              while (pos < limit && (nextByte = in.get(pos++) & 0xFF) == 0) {
                literalLength += 0xFF;
              }
              literalLength += nextByte;
            }
            literalLength += 3;
          } else {
            // 0b0000_DDLL 0bHHHH_HHHH: a two or three byte match
            require(pos, 1, limit, "LZO");
            matchLength = lastLiteralLength <= 3 ? 2 : 3;
            matchOffset = ((command & 0x0C) >>> 2) | ((in.get(pos++) & 0xFF) << 2);
            if (lastLiteralLength > 3) {
              matchOffset |= 0x800;
            }
            literalLength = command & 0x03;
          }
        } else if (firstCommand) {
          // The first command has special handling when the high nibble is set
          matchLength = 0;
          matchOffset = 0;
          literalLength = command - 17;
        } else if ((command & 0xF0) == 0x10) {
          // 0b0001_HMMM (0bMMMM_MMMM)* 0bDDDD_DDDD_DDDD_DDLL
          matchLength = command & 0x07;
          if (matchLength == 0) {
            matchLength = 0x07;
            int nextByte = 0;
            while (pos < limit && (nextByte = in.get(pos++) & 0xFF) == 0) {
              matchLength += 0xFF;
            }
            matchLength += nextByte;
          }
          matchLength += 2;
          require(pos, 2, limit, "LZO");
          final int trailer = shortLE(in, pos);
          pos += 2;
          matchOffset = ((command & 0x08) << 11) + (trailer >> 2);
          if (matchOffset == 0) {
            // A match offset of zero marks the end of the block
            break;
          }
          matchOffset += 0x3FFF;
          literalLength = trailer & 0x03;
        } else if ((command & 0xE0) == 0x20) {
          // 0b001M_MMMM (0bMMMM_MMMM)* 0bDDDD_DDDD_DDDD_DDLL
          matchLength = command & 0x1F;
          if (matchLength == 0) {
            matchLength = 0x1F;
            int nextByte = 0;
            while (pos < limit && (nextByte = in.get(pos++) & 0xFF) == 0) {
              matchLength += 0xFF;
            }
            matchLength += nextByte;
          }
          matchLength += 2;
          require(pos, 2, limit, "LZO");
          final int trailer = shortLE(in, pos);
          pos += 2;
          matchOffset = trailer >>> 2;
          literalLength = trailer & 0x03;
        } else {
          // 0bMMMD_DDLL 0bHHHH_HHHH, command is at least 0x40 here
          matchLength = ((command & 0xE0) >>> 5) + 1;
          require(pos, 1, limit, "LZO");
          matchOffset = ((command & 0x1C) >>> 2) | ((in.get(pos++) & 0xFF) << 3);
          literalLength = command & 0x03;
        }
        firstCommand = false;
        if (matchLength != 0) {
          // LZO encodes the match offset minus one
          matchOffset++;
          if (matchOffset > output) {
            throw malformed("LZO", "match offset before the start of the output");
          }
          output = add(output, matchLength, "LZO");
        }
        if (literalLength < 0) {
          throw malformed("LZO", "invalid literal length");
        }
        require(pos, literalLength, limit, "LZO");
        pos += (int) literalLength;
        output = add(output, literalLength, "LZO");
        lastLiteralLength = (int) literalLength;
      }
    }
    return (int) output;
  }

  /**
   * Returns the decompressed length of an LZ4 block. The sequences are parsed as the decompressor
   * parses them, summing literal and match lengths.
   */
  static int lz4(ByteBuffer in) throws IOException {
    int pos = in.position();
    final int limit = in.limit();
    if (pos >= limit) {
      throw malformed("LZ4", "empty input");
    }
    long output = 0;
    while (pos < limit) {
      final int token = in.get(pos++) & 0xFF;
      long literalLength = token >>> 4;
      if (literalLength == 0x0F) {
        int value;
        do {
          require(pos, 1, limit, "LZ4");
          value = in.get(pos++) & 0xFF;
          literalLength += value;
        } while (value == 0xFF);
      }
      require(pos, literalLength, limit, "LZ4");
      pos += (int) literalLength;
      output = add(output, literalLength, "LZ4");
      if (pos == limit) {
        // The last sequence has literals only
        break;
      }
      require(pos, 2, limit, "LZ4");
      final int offset = shortLE(in, pos);
      pos += 2;
      if (offset == 0 || offset > output) {
        throw malformed("LZ4", "match offset outside the output");
      }
      long matchLength = token & 0x0F;
      if (matchLength == 0x0F) {
        int value;
        do {
          require(pos, 1, limit, "LZ4");
          value = in.get(pos++) & 0xFF;
          matchLength += value;
        } while (value == 0xFF);
      }
      output = add(output, matchLength + LZ4_MIN_MATCH, "LZ4");
    }
    return (int) output;
  }

  /**
   * Returns the decompressed length of a Snappy block, which the block records at its start as a
   * variable length integer. The recorded length is checked against what the rest of the block can
   * encode.
   */
  static int snappy(ByteBuffer in) throws IOException {
    int pos = in.position();
    final int limit = in.limit();
    int result = 0;
    for (int i = 0; i < 5; i++) {
      require(pos, 1, limit, "Snappy");
      final int b = in.get(pos++) & 0xFF;
      if (i == 4 && (b & 0xF0) != 0) {
        throw malformed("Snappy", "invalid uncompressed length");
      }
      result |= (b & 0x7F) << (7 * i);
      if ((b & 0x80) == 0) {
        // Each element of a block produces at most 64 bytes from at least 3 bytes of input (a copy
        // with a two byte offset), so the recorded length must be consistent with the input.
        if (result < 0 || result > (long) (limit - pos) * SNAPPY_MAX_EXPANSION) {
          throw malformed("Snappy", "uncompressed length " + Integer.toUnsignedString(result)
            + " is more than " + (limit - pos) + " bytes of input can encode");
        }
        return result;
      }
    }
    throw malformed("Snappy", "invalid uncompressed length");
  }

  /**
   * Returns the decompressed length of a chunk of one or more Zstandard frames.
   * <p>
   * A frame that records its content size, as every frame HBase's Zstandard codecs write does,
   * contributes exactly that size. Its block headers are still read, to find where the frame ends
   * and to check that its blocks can hold the content size, but their contents are not examined.
   * <p>
   * Only for a frame without a content size, which other writers may produce, are the blocks
   * counted instead: raw and RLE blocks give their sizes, and a compressed block counts as the
   * largest size a block may have, so the result is never less than what the frame decompresses to.
   */
  static int zstd(ByteBuffer in) throws IOException {
    return zstd(in, null);
  }

  /**
   * As {@link #zstd(ByteBuffer)}, and sets the first element of the given array, if there is one,
   * to whether every frame of the chunk records its content size, so that the result is the length
   * the chunk must decompress to and not a bound.
   */
  static int zstd(ByteBuffer in, boolean[] recorded) throws IOException {
    boolean allRecorded = true;
    int pos = in.position();
    final int limit = in.limit();
    if (pos >= limit) {
      throw malformed("Zstandard", "empty input");
    }
    long total = 0;
    while (pos < limit) {
      require(pos, 4, limit, "Zstandard");
      final int magic = intLE(in, pos);
      pos += 4;
      if ((magic & ZSTD_SKIPPABLE_MAGIC_MASK) == ZSTD_SKIPPABLE_MAGIC) {
        require(pos, 4, limit, "Zstandard");
        final long size = intLE(in, pos) & 0xFFFFFFFFL;
        pos += 4;
        require(pos, size, limit, "Zstandard");
        pos += (int) size;
        continue;
      }
      if (magic != ZSTD_MAGIC) {
        throw malformed("Zstandard", "invalid frame magic");
      }
      require(pos, 1, limit, "Zstandard");
      final int descriptor = in.get(pos++) & 0xFF;
      if ((descriptor & 0x08) != 0) {
        throw malformed("Zstandard", "reserved frame header bit is set");
      }
      final int contentSizeFlag = descriptor >>> 6;
      final boolean singleSegment = (descriptor & 0x20) != 0;
      final boolean checksum = (descriptor & 0x04) != 0;
      int headerRest = ZSTD_DICTIONARY_ID_SIZES[descriptor & 0x03] + (singleSegment ? 0 : 1);
      require(pos, headerRest, limit, "Zstandard");
      pos += headerRest;
      final int contentSizeBytes =
        contentSizeFlag == 0 ? (singleSegment ? 1 : 0) : (1 << contentSizeFlag);
      long contentSize = -1;
      if (contentSizeBytes > 0) {
        require(pos, contentSizeBytes, limit, "Zstandard");
        contentSize = 0;
        for (int i = contentSizeBytes - 1; i >= 0; i--) {
          contentSize = (contentSize << 8) | (in.get(pos + i) & 0xFF);
        }
        pos += contentSizeBytes;
        if (contentSizeBytes == 2) {
          contentSize += 256;
        }
        if (contentSize < 0) {
          throw malformed("Zstandard", "invalid content size");
        }
      }
      // The most the frame's blocks can decompress to. This is the frame's length when it records
      // no content size, and otherwise a check of the content size it records.
      long blocksSize = 0;
      boolean lastBlock;
      do {
        require(pos, 3, limit, "Zstandard");
        final int header =
          (in.get(pos) & 0xFF) | ((in.get(pos + 1) & 0xFF) << 8) | ((in.get(pos + 2) & 0xFF) << 16);
        pos += 3;
        lastBlock = (header & 1) != 0;
        final int blockSize = header >>> 3;
        if (blockSize > ZSTD_MAX_BLOCK_SIZE) {
          throw malformed("Zstandard", "block size " + blockSize + " is larger than allowed");
        }
        switch ((header >>> 1) & 0x03) {
          case 0:
            // Raw block, stored as is
            require(pos, blockSize, limit, "Zstandard");
            pos += blockSize;
            blocksSize += blockSize;
            break;
          case 1:
            // RLE block, one byte repeated
            require(pos, 1, limit, "Zstandard");
            pos += 1;
            blocksSize += blockSize;
            break;
          case 2:
            // Compressed block
            require(pos, blockSize, limit, "Zstandard");
            pos += blockSize;
            blocksSize += ZSTD_MAX_BLOCK_SIZE;
            break;
          default:
            throw malformed("Zstandard", "reserved block type");
        }
      } while (!lastBlock);
      if (checksum) {
        require(pos, 4, limit, "Zstandard");
        pos += 4;
      }
      final long frameSize;
      if (contentSize >= 0) {
        if (contentSize > blocksSize) {
          throw malformed("Zstandard",
            "frame content size " + contentSize + " is more than its blocks can hold");
        }
        frameSize = contentSize;
      } else {
        frameSize = blocksSize;
        allRecorded = false;
      }
      total = add(total, frameSize, "Zstandard");
    }
    if (recorded != null && recorded.length > 0) {
      recorded[0] = allRecorded;
    }
    return (int) total;
  }

  private static void require(int pos, long length, int limit, String format) throws IOException {
    if (length < 0 || pos + length > limit) {
      throw malformed(format, "input ends within a sequence");
    }
  }

  private static long add(long output, long length, String format) throws IOException {
    long sum = output + length;
    if (sum > MAX_ARRAY_LENGTH) {
      throw malformed(format, "decompressed length " + sum + " cannot be held in an array");
    }
    return sum;
  }

  private static int shortLE(ByteBuffer in, int pos) {
    return (in.get(pos) & 0xFF) | ((in.get(pos + 1) & 0xFF) << 8);
  }

  private static int intLE(ByteBuffer in, int pos) {
    return (in.get(pos) & 0xFF) | ((in.get(pos + 1) & 0xFF) << 8) | ((in.get(pos + 2) & 0xFF) << 16)
      | ((in.get(pos + 3) & 0xFF) << 24);
  }

  private static IOException malformed(String format, String reason) {
    return new IOException("Malformed " + format + " input: " + reason);
  }
}
