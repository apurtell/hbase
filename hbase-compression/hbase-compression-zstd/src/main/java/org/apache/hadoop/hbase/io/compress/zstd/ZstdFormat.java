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
package org.apache.hadoop.hbase.io.compress.zstd;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * The two formats of Zstandard data that Hadoop and HBase codecs write, and how {@link ZstdCodec}
 * tells them apart when it reads.
 * <p>
 * <b>Block format.</b> This codec, like HBase's Java Zstandard codec by default, frames its output
 * with Hadoop's block compressor stream: each block starts with its uncompressed length as a four
 * byte big-endian integer, followed by chunks, each a four byte big-endian compressed length and
 * that many bytes holding one Zstandard frame. This is the only format this codec writes.
 * <p>
 * <b>Frame format.</b> A plain Zstandard stream, frames one after another as RFC 8878 defines them,
 * as Hadoop's native ZStandardCodec writes it, and HBase's Java codec when configured to. Every
 * frame starts with the magic number 0xFD2FB528, stored little-endian, so with the bytes
 * {@code 28 B5 2F FD}; a skippable frame starts with one of the magic numbers 0x184D2A50 to
 * 0x184D2A5F, stored little-endian, so with the bytes {@code 5X 2A 4D 18}.
 * <p>
 * <b>Detection.</b> A reader looks at the first four bytes of the data. If they are a frame or
 * skippable frame magic number, the data is read as frames; otherwise it is read as the block
 * format, and the four bytes are its first block length. Read as a big-endian block length, the
 * magic numbers are 0x28B52FFD = 682,962,941 and 0x502A4D18 = 1,344,949,528 to 0x5F2A4D18 =
 * 1,596,607,768, all more than 2^29 = 536,870,912. A block holds at most the codec's buffer size of
 * data, 256 KiB by default, or the data of one larger write to the block compressor stream. The
 * codec's block compressor stream refuses a write of {@link #MAX_BLOCK_LENGTH} bytes or more, and a
 * buffer size larger than that, so every block length it writes is less than 2^29. HBase writes far
 * less than that at once: an HFile block is about the configured block size, 64 KiB by default, or
 * one cell if that is larger; a WAL value is one cell value; an RPC cell block is written cell by
 * cell; and a cell is limited by {@code hbase.server.keyvalue.maxsize}, 10 MiB by default, and must
 * arrive in an RPC no larger than {@code hbase.ipc.max.request.size}, 256 MiB by default.
 */
@InterfaceAudience.Private
final class ZstdFormat {

  /**
   * The first four bytes of a Zstandard frame, the magic number 0xFD2FB528 stored little-endian,
   * read as a big-endian integer.
   */
  static final int FRAME_MAGIC_BIG_ENDIAN = 0x28B52FFD;

  /** The skippable frame magic numbers, 0x184D2A50 to 0x184D2A5F, without their low four bits. */
  static final int SKIPPABLE_MAGIC = 0x184D2A50;
  static final int SKIPPABLE_MAGIC_MASK = 0xFFFFFFF0;

  /** The length of the smallest block the codec does not write, 2^29 bytes. */
  static final int MAX_BLOCK_LENGTH = 1 << 29;

  /**
   * The base two logarithm of the largest window a frame may declare when it is read by the
   * streaming decoder, 2^27 bytes, the reference decoder's default limit.
   */
  static final int MAX_WINDOW_LOG = 27;

  /** The frame magic number, 0xFD2FB528, as read little-endian. */
  static final int FRAME_MAGIC = 0xFD2FB528;

  /**
   * The longest frame header: the magic number, the frame header descriptor, the window descriptor,
   * a dictionary id of four bytes and a content size of eight bytes.
   */
  static final int MAX_FRAME_HEADER = 18;

  /** The length of a skippable frame header: the magic number and the content length. */
  static final int SKIPPABLE_HEADER = 8;

  /** The lengths of the dictionary id field, by the dictionary id flag of the descriptor. */
  private static final int[] DICTIONARY_ID_LENGTH = { 0, 1, 2, 4 };

  private ZstdFormat() {
  }

  /** Whether the four bytes, read little-endian, are a skippable frame magic number. */
  static boolean isSkippableMagic(int littleEndian) {
    return (littleEndian & SKIPPABLE_MAGIC_MASK) == SKIPPABLE_MAGIC;
  }

  /**
   * The length of a frame header, from the magic number to the end of the content size field, given
   * its frame header descriptor, the byte after the magic number.
   */
  static int frameHeaderLength(byte descriptor) {
    int d = descriptor & 0xFF;
    boolean singleSegment = (d & 0x20) != 0;
    int contentSizeFlag = d >>> 6;
    int contentSizeLength = contentSizeFlag == 0 ? (singleSegment ? 1 : 0) : 1 << contentSizeFlag;
    return 5 + (singleSegment ? 0 : 1) + DICTIONARY_ID_LENGTH[d & 3] + contentSizeLength;
  }

  /**
   * The window a complete frame header declares, bounded by the content size where the header
   * declares one; a single segment frame's window is its content size. This is what the reference
   * streaming decoder sizes its window buffer by. A content size of 2^63 bytes or more is returned
   * as {@link Long#MAX_VALUE}.
   * @param header a frame header, of at least {@link #frameHeaderLength(byte)} bytes
   */
  static long frameWindow(byte[] header) {
    int d = header[4] & 0xFF;
    boolean singleSegment = (d & 0x20) != 0;
    int pos = 5;
    long window = Long.MAX_VALUE;
    if (!singleSegment) {
      int descriptor = header[pos++] & 0xFF;
      long base = 1L << (10 + (descriptor >>> 3));
      window = base + (base >>> 3) * (descriptor & 7);
    }
    pos += DICTIONARY_ID_LENGTH[d & 3];
    int contentSizeFlag = d >>> 6;
    int length = contentSizeFlag == 0 ? (singleSegment ? 1 : 0) : 1 << contentSizeFlag;
    if (length > 0) {
      long contentSize = 0;
      for (int i = length - 1; i >= 0; i--) {
        contentSize = (contentSize << 8) | (header[pos + i] & 0xFF);
      }
      if (length == 2) {
        contentSize += 256;
      }
      window = Math.min(window, contentSize < 0 ? Long.MAX_VALUE : contentSize);
    }
    return window;
  }

  static int readIntLE(byte[] b, int off) {
    return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16)
      | ((b[off + 3] & 0xFF) << 24);
  }

  /**
   * Whether data whose first four bytes, read as a big-endian integer, are the given value is read
   * as frames: whether the bytes are a Zstandard frame or skippable frame magic number.
   */
  static boolean isFrameFormat(int firstFourBytesBigEndian) {
    return firstFourBytesBigEndian == FRAME_MAGIC_BIG_ENDIAN
      || (Integer.reverseBytes(firstFourBytesBigEndian) & SKIPPABLE_MAGIC_MASK) == SKIPPABLE_MAGIC;
  }

  static int readIntBE(byte[] b, int off) {
    return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8)
      | (b[off + 3] & 0xFF);
  }
}
