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

import java.util.Locale;
import org.apache.hadoop.conf.Configuration;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The two stream formats of Zstandard data that Hadoop and HBase codecs write, and how
 * {@link ZstdCodec} tells them apart when it reads.
 * <p>
 * <b>Frame format.</b> Hadoop's native ZStandardCodec writes a plain Zstandard stream: a sequence
 * of Zstandard frames, as the Zstandard format specification (RFC 8878) defines it. Every frame
 * starts with the four byte magic number 0xFD2FB528, stored little-endian, so the stream starts
 * with the bytes {@code 28 B5 2F FD}. A stream may also contain skippable frames, which start with
 * one of the sixteen magic numbers 0x184D2A50 to 0x184D2A5F, stored little-endian, so with the
 * bytes {@code 5X 2A 4D 18}; readers skip them.
 * <p>
 * <b>Block format.</b> HBase's Zstandard codecs, this codec and the zstd-jni codec in
 * hbase-compression-zstd, frame their output with Hadoop's block compressor stream: each block
 * starts with its uncompressed length as a four byte big-endian integer, followed by chunks, each a
 * four byte big-endian compressed length and that many bytes holding one Zstandard frame. A block
 * of length zero ends the data. This is the format this codec writes by default.
 * <p>
 * <b>Detection.</b> A reader looks at the first four bytes of the data. If they are the frame magic
 * number or a skippable frame magic number, the data is in the frame format; otherwise it is in the
 * block format, and the four bytes are the length of its first block. This is exact for all data
 * this codec accepts, because the block format reader of this codec rejects a block length of
 * {@link #MAX_BLOCK_LENGTH} (2^29, 536,870,912) or more, and both kinds of magic number, read as a
 * big-endian block length, are larger:
 * <ul>
 * <li>{@code 28 B5 2F FD} is the block length 0x28B52FFD = 682,962,941;</li>
 * <li>{@code 50 2A 4D 18} to {@code 5F 2A 4D 18} are the block lengths 0x502A4D18 = 1,344,949,528
 * to 0x5F2A4D18 = 1,596,607,768.</li>
 * </ul>
 * So no block format data this codec reads starts with a magic number, and data that starts with
 * one is read as frames. The limit costs nothing in practice: a block holds at most the codec's
 * buffer size of data, 256 KiB by default, or the data of one larger write to the block compressor
 * stream, and HBase writes far less than the limit at once. An HFile block is about the configured
 * block size, 64 KiB by default, or one cell if that is larger; a WAL value is one cell value; an
 * RPC cell block is written cell by cell; and a cell is limited by
 * {@code hbase.server.keyvalue.maxsize}, 10 MiB by default, and must arrive in an RPC no larger
 * than {@code hbase.ipc.max.request.size}, 256 MiB by default. The block format writer of this
 * codec never writes a block of the limit or more: it splits larger writes into several blocks. The
 * limit applies to every block length this codec reads, in streams and in the ByteBuff
 * decompression of HFile blocks.
 * <p>
 * Data of fewer than four bytes is in neither format, except empty data, which decompresses to
 * nothing in both. Detection costs one comparison of a four byte integer the block format reader
 * reads anyway.
 */
@InterfaceAudience.Private
public final class ZstdFormat {

  /**
   * The configuration key that selects the format {@link ZstdCodec} writes: {@code block}, the
   * default, for Hadoop's block stream framing, the format of HBase's Zstandard codecs, or
   * {@code frame}, for plain Zstandard frames, to interoperate with data written by Hadoop's
   * ZStandardCodec. Nothing else changes the format written. Reading detects the format and needs
   * no setting. Select {@code frame} only when every reader of the data, servers, clients that
   * decode RPC cell blocks, replication peers and tools, reads both formats; data written as frames
   * is read only by software that reads the frame format.
   */
  public static final String ZSTD_FORMAT_KEY = "hbase.io.compress.zstd.format";

  /** The value of {@link #ZSTD_FORMAT_KEY} for plain Zstandard frames. */
  public static final String FRAME = "frame";

  /** The value of {@link #ZSTD_FORMAT_KEY} for Hadoop's block stream framing. */
  public static final String BLOCK = "block";

  /** The default value of {@link #ZSTD_FORMAT_KEY}. */
  public static final String ZSTD_FORMAT_DEFAULT = BLOCK;

  /**
   * The first four bytes of a Zstandard frame, the magic number 0xFD2FB528 stored little-endian,
   * read as a big-endian integer, as the block format reader reads a block length.
   */
  public static final int FRAME_MAGIC_BIG_ENDIAN = 0x28B52FFD;

  /** The skippable frame magic numbers, 0x184D2A50 to 0x184D2A5F, without their low four bits. */
  static final int SKIPPABLE_MAGIC = 0x184D2A50;
  static final int SKIPPABLE_MAGIC_MASK = 0xFFFFFFF0;

  /**
   * Block lengths in the block format must be less than this, 2^29. See the class comment for why
   * this makes detection exact.
   */
  public static final int MAX_BLOCK_LENGTH = 1 << 29;

  private ZstdFormat() {
  }

  /**
   * Whether data whose first four bytes, read as a big-endian integer, are the given value is in
   * the frame format: whether the bytes are a Zstandard frame or skippable frame magic number.
   */
  public static boolean isFrameFormat(int firstFourBytesBigEndian) {
    return firstFourBytesBigEndian == FRAME_MAGIC_BIG_ENDIAN
      || (Integer.reverseBytes(firstFourBytesBigEndian) & SKIPPABLE_MAGIC_MASK) == SKIPPABLE_MAGIC;
  }

  /** Whether a block length read from block format data is one this codec accepts. */
  static boolean isValidBlockLength(int length) {
    return length >= 0 && length < MAX_BLOCK_LENGTH;
  }

  /**
   * Whether the configuration selects the frame format for writing.
   * @throws IllegalArgumentException if {@link #ZSTD_FORMAT_KEY} has a value other than
   *                                  {@value #FRAME} or {@value #BLOCK}
   */
  static boolean writesFrames(Configuration conf) {
    String value = conf.getTrimmed(ZSTD_FORMAT_KEY, ZSTD_FORMAT_DEFAULT).toLowerCase(Locale.ROOT);
    if (FRAME.equals(value)) {
      return true;
    }
    if (BLOCK.equals(value)) {
      return false;
    }
    throw new IllegalArgumentException("Invalid value '" + value + "' for " + ZSTD_FORMAT_KEY
      + ", expected '" + FRAME + "' or '" + BLOCK + "'");
  }
}
