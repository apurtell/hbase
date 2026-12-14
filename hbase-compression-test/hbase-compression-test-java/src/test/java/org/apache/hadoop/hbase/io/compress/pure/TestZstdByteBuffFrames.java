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

import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.INPUT_PAD;
import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.OUTPUT_PAD;
import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.buff;
import static org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.checkDecompress;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.concat;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.data;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.skippable;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.zstdJniStream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.luben.zstd.Zstd;
import java.io.IOException;
import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.ByteBuffDecompressionTestUtil.Kind;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The Zstandard ByteBuff decompressor reads both formats of {@link ZstdFormat}: the block format,
 * which the codec writes by default, and plain frames, as Hadoop's native codec writes them and the
 * codec writes them when configured to, from and into single and multi-buffer ByteBuffs on the heap
 * and in direct memory.
 */
@Tag(SmallTests.TAG)
public class TestZstdByteBuffFrames {

  private static final int[] SIZES = { 0, 1, 4000, 65536, 262144, 700_000 };

  private static ByteBuffDecompressor decompressor() {
    return ZstdFormatTestUtil.frameCodec().createByteBuffDecompressor();
  }

  private static void checkAllKinds(ByteBuffDecompressor d, byte[] compressed, byte[] expected,
    String what) throws IOException {
    int split = 0;
    for (Kind in : Kind.values()) {
      for (Kind out : Kind.values()) {
        checkDecompress(d, compressed, expected, in, out, 0, split++,
          what + " from " + in + " to " + out);
      }
    }
  }

  private static void assertRejected(ByteBuffDecompressor d, byte[] compressed, int outputSpace,
    String what) {
    for (Kind kind : Kind.values()) {
      ByteBuff input = buff(kind, compressed, INPUT_PAD, 4, 3);
      ByteBuff output = buff(kind, new byte[outputSpace], OUTPUT_PAD, 0, 4);
      assertThrows(IOException.class, () -> d.decompress(output, input, compressed.length),
        what + " " + kind);
      assertEquals(INPUT_PAD, input.position(), what + " " + kind + ": input position");
      assertEquals(OUTPUT_PAD, output.position(), what + " " + kind + ": output position");
    }
  }

  @Test
  public void testBothFormats() throws Exception {
    ByteBuffDecompressor d = decompressor();
    for (int n : SIZES) {
      byte[] in = data(n, n);
      checkAllKinds(d, ZstdFormatTestUtil.compress(ZstdFormatTestUtil.frameCodec(), in), in,
        "frames of " + n);
      checkAllKinds(d, ZstdFormatTestUtil.compress(ZstdFormatTestUtil.blockCodec(), in), in,
        "blocks of " + n);
      // As Hadoop's native codec writes: one streamed frame, no content size
      checkAllKinds(d, zstdJniStream(in, 3, false), in, "streamed frame of " + n);
    }
    d.close();
  }

  @Test
  public void testLevelsAndWindows() throws Exception {
    ByteBuffDecompressor d = decompressor();
    byte[] in = data(200_000, 3);
    for (int level : new int[] { -5, 1, 9, 19, 20, 22 }) {
      checkDecompress(d, zstdJniStream(in, level, true), in, Kind.DIRECT, Kind.MULTI_HEAP, 0,
        level + 10, "streamed level " + level);
      checkDecompress(d, Zstd.compress(in, level), in, Kind.HEAP, Kind.MULTI_DIRECT, 0, level + 10,
        "one-shot level " + level);
    }
  }

  @Test
  public void testConcatenatedAndSkippableFrames() throws Exception {
    ByteBuffDecompressor d = decompressor();
    byte[] a = data(5000, 1);
    byte[] b = data(9000, 2);
    byte[] fa = Zstd.compress(a, 3);
    byte[] fb = zstdJniStream(b, 1, true);
    byte[] empty = ZstdFrameCompressorStream.emptyFrame();
    byte[] s = skippable(3, new byte[100]);
    byte[] ab = concat(a, b);
    checkAllKinds(d, concat(fa, fb), ab, "concatenated");
    checkAllKinds(d, concat(s, fa, s, fb, s), ab, "with skippable frames");
    checkAllKinds(d, concat(empty, fa, empty, fb), ab, "with empty frames");
    checkAllKinds(d, empty, new byte[0], "empty frame");
    checkAllKinds(d, s, new byte[0], "only a skippable frame");
  }

  @Test
  public void testMalformedFrames() throws Exception {
    ByteBuffDecompressor d = decompressor();
    byte[] a = data(5000, 1);
    byte[] fa = Zstd.compress(a, 3);
    // The frames must fill the output
    assertRejected(d, fa, a.length + 1, "output larger than the data");
    assertRejected(d, fa, a.length - 1, "output smaller than the data");
    // Truncations, from the magic number on
    for (int len : new int[] { 4, 5, 8, fa.length / 2, fa.length - 1 }) {
      assertRejected(d, Arrays.copyOf(fa, len), a.length, "truncated to " + len);
    }
    // Bytes after the last frame
    assertRejected(d, concat(fa, new byte[] { 1, 2, 3 }), a.length, "short trailing bytes");
    assertRejected(d, concat(fa, new byte[8]), a.length, "trailing bytes");
    // A frame that needs a dictionary
    assertRejected(d, Zstd.compressUsingDict(a, ZstdFormatTestUtil.trainedDictionary(), 3),
      a.length, "dictionary");
  }

  @Test
  public void testBlockLengthLimit() throws Exception {
    ByteBuffDecompressor d = decompressor();
    byte[] chunk = Zstd.compress(data(100, 1), 3);
    // Lengths that are neither a frame nor a valid block length are refused, at the start and
    // after a first block
    for (int length : new int[] { ZstdFormat.MAX_BLOCK_LENGTH, 0x28B52FFC, 0x7FFFFFFF }) {
      byte[] in = new byte[8 + chunk.length];
      in[0] = (byte) (length >>> 24);
      in[1] = (byte) (length >>> 16);
      in[2] = (byte) (length >>> 8);
      in[3] = (byte) length;
      in[7] = (byte) chunk.length;
      System.arraycopy(chunk, 0, in, 8, chunk.length);
      assertRejected(d, in, 100, "block length " + Integer.toHexString(length));
    }
  }
}
