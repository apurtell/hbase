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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The detection rule of {@link ZstdFormat} and the facts its proof rests on: every magic number
 * that marks the frame format, read as a big-endian block length, is at least the block length
 * limit, so no block format data the codec accepts is mistaken for frames.
 */
@Tag(SmallTests.TAG)
public class TestZstdFormat {

  /** The first four bytes of data, as written, read as the block format reads a length. */
  private static int bigEndian(int littleEndianMagic) {
    return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0, littleEndianMagic)
      .order(ByteOrder.BIG_ENDIAN).getInt(0);
  }

  @Test
  public void testFrameMagic() {
    assertEquals(0x28B52FFD, bigEndian(0xFD2FB528));
    assertEquals(ZstdFormat.FRAME_MAGIC_BIG_ENDIAN, bigEndian(0xFD2FB528));
    assertEquals(682_962_941, ZstdFormat.FRAME_MAGIC_BIG_ENDIAN);
    assertTrue(ZstdFormat.isFrameFormat(ZstdFormat.FRAME_MAGIC_BIG_ENDIAN));
    assertFalse(ZstdFormat.isValidBlockLength(ZstdFormat.FRAME_MAGIC_BIG_ENDIAN));
  }

  @Test
  public void testSkippableMagics() {
    for (int i = 0; i < 16; i++) {
      int be = bigEndian(0x184D2A50 + i);
      assertTrue(ZstdFormat.isFrameFormat(be), "skippable magic " + i);
      assertFalse(ZstdFormat.isValidBlockLength(be), "skippable magic " + i);
      assertTrue(be >= 1_344_949_528 && be <= 1_596_607_768, Integer.toHexString(be));
    }
    // Neighbours of the skippable magics are not frames
    assertFalse(ZstdFormat.isFrameFormat(bigEndian(0x184D2A60)));
    assertFalse(ZstdFormat.isFrameFormat(bigEndian(0x184D2A4F)));
  }

  @Test
  public void testBlockLengthLimit() {
    assertEquals(536_870_912, ZstdFormat.MAX_BLOCK_LENGTH);
    assertTrue(ZstdFormat.isValidBlockLength(0));
    assertTrue(ZstdFormat.isValidBlockLength(ZstdFormat.MAX_BLOCK_LENGTH - 1));
    assertFalse(ZstdFormat.isValidBlockLength(ZstdFormat.MAX_BLOCK_LENGTH));
    assertFalse(ZstdFormat.isValidBlockLength(-1));
    assertFalse(ZstdFormat.isValidBlockLength(Integer.MIN_VALUE));
    // Every valid block length is in the block format
    for (int length : new int[] { 0, 1, 4, 65536, 0x0028B52F, 0x28B52F, 0x1FFFFFFF }) {
      assertTrue(ZstdFormat.isValidBlockLength(length));
      assertFalse(ZstdFormat.isFrameFormat(length), Integer.toHexString(length));
    }
    // The writer's pieces and buffers stay below the limit
    assertTrue(ZstdBlockCompressorStream.MAX_WRITE < ZstdFormat.MAX_BLOCK_LENGTH);
    assertTrue(ZstdCodec.MAX_BUFFER_SIZE < ZstdFormat.MAX_BLOCK_LENGTH);
  }

  @Test
  public void testLegacyMagicIsRejectedAsBlockLength() {
    // Zstandard v0.5 to v0.7 frames, which the codec does not read, are not frames to it either
    for (int magic : new int[] { 0xFD2FB525, 0xFD2FB526, 0xFD2FB527 }) {
      int be = bigEndian(magic);
      assertFalse(ZstdFormat.isFrameFormat(be));
      assertFalse(ZstdFormat.isValidBlockLength(be));
    }
  }

  @Test
  public void testWriteFormatSetting() {
    Configuration conf = new Configuration(false);
    // The block format is the default
    assertEquals(ZstdFormat.BLOCK, ZstdFormat.ZSTD_FORMAT_DEFAULT);
    assertFalse(ZstdFormat.writesFrames(conf));
    assertFalse(ZstdFormat.writesFrames(new Configuration()));
    conf.set(ZstdFormat.ZSTD_FORMAT_KEY, "frame");
    assertTrue(ZstdFormat.writesFrames(conf));
    conf.set(ZstdFormat.ZSTD_FORMAT_KEY, " Frame ");
    assertTrue(ZstdFormat.writesFrames(conf));
    conf.set(ZstdFormat.ZSTD_FORMAT_KEY, " Block ");
    assertFalse(ZstdFormat.writesFrames(conf));
    conf.set(ZstdFormat.ZSTD_FORMAT_KEY, "BLOCK");
    assertFalse(ZstdFormat.writesFrames(conf));
    conf.set(ZstdFormat.ZSTD_FORMAT_KEY, "hadoop");
    assertThrows(IllegalArgumentException.class, () -> ZstdFormat.writesFrames(conf));
    ZstdCodec codec = new ZstdCodec();
    assertFalse(codec.isWritingFrames());
    codec.setConf(new Configuration(false));
    assertFalse(codec.isWritingFrames());
    assertThrows(IllegalArgumentException.class, () -> codec.setConf(conf));
    conf.set(ZstdFormat.ZSTD_FORMAT_KEY, "frame");
    codec.setConf(conf);
    assertTrue(codec.isWritingFrames());
    conf.set(ZstdFormat.ZSTD_FORMAT_KEY, "block");
    codec.setConf(conf);
    assertFalse(codec.isWritingFrames());
  }

  @Test
  public void testByteBuffBlockLengthBoundary() throws Exception {
    // The ByteBuff decompressor's check of a block length, at the limit, with no buffer of that
    // size
    int max = FramedByteBuffDecompressor.maxBlockLength(true);
    assertEquals(ZstdFormat.MAX_BLOCK_LENGTH - 1, max);
    assertEquals(Integer.MAX_VALUE, FramedByteBuffDecompressor.maxBlockLength(false));
    FramedByteBuffDecompressor.checkBlockLength(ZstdFormat.MAX_BLOCK_LENGTH - 1, Integer.MAX_VALUE,
      max);
    FramedByteBuffDecompressor.checkBlockLength(0, 0, max);
    assertThrows(IOException.class, () -> FramedByteBuffDecompressor
      .checkBlockLength(ZstdFormat.MAX_BLOCK_LENGTH, Integer.MAX_VALUE, max));
    assertThrows(IOException.class,
      () -> FramedByteBuffDecompressor.checkBlockLength(-1, Integer.MAX_VALUE, max));
    // and never more than the output space left
    FramedByteBuffDecompressor.checkBlockLength(1000, 1000, max);
    assertThrows(IOException.class,
      () -> FramedByteBuffDecompressor.checkBlockLength(1001, 1000, max));
    // Other kernels accept any block length the output holds
    FramedByteBuffDecompressor.checkBlockLength(ZstdFormat.MAX_BLOCK_LENGTH, Integer.MAX_VALUE,
      FramedByteBuffDecompressor.maxBlockLength(false));
  }
}
