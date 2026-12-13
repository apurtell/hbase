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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.commons.io.IOUtils;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.nio.MultiByteBuff;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;

/**
 * Helpers for the ByteBuff decompression tests: compression and decompression through the codec
 * streams, and ByteBuffs of every kind holding given bytes at a given position.
 */
final class ByteBuffDecompressionTestUtil {

  /** Bytes placed in front of the data in input buffers, so the data is not at index zero. */
  static final int INPUT_PAD = 3;
  /** Position of the output in output buffers. */
  static final int OUTPUT_PAD = 7;

  /** The kinds of ByteBuff the decompressors are tested with. */
  enum Kind {
    HEAP,
    DIRECT,
    MULTI_HEAP,
    MULTI_DIRECT;

    boolean isMulti() {
      return this == MULTI_HEAP || this == MULTI_DIRECT;
    }

    boolean isDirect() {
      return this == DIRECT || this == MULTI_DIRECT;
    }
  }

  private ByteBuffDecompressionTestUtil() {
  }

  /** Compresses through the codec's output stream, writing at most writeSize bytes per call. */
  static byte[] compress(CompressionCodec codec, byte[] data, int writeSize) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    Compressor compressor = codec.createCompressor();
    try (CompressionOutputStream out = codec.createOutputStream(baos, compressor)) {
      for (int off = 0; off < data.length; off += writeSize) {
        out.write(data, off, Math.min(writeSize, data.length - off));
      }
    }
    return baos.toByteArray();
  }

  /** Decompresses through the codec's input stream. */
  static byte[] streamDecompress(CompressionCodec codec, byte[] compressed, int length)
    throws IOException {
    byte[] plain = new byte[length];
    Decompressor decompressor = codec.createDecompressor();
    try (CompressionInputStream in =
      codec.createInputStream(new ByteArrayInputStream(compressed), decompressor)) {
      IOUtils.readFully(in, plain, 0, plain.length);
      assertEquals(-1, in.read(), "Stream has more data than expected");
    }
    return plain;
  }

  /**
   * Returns a ByteBuff of the given kind whose bytes from {@code pad} on are {@code content},
   * followed by {@code tail} more bytes, with its position at {@code pad} and its limit after the
   * content. Bytes outside the content are filled with a marker. Multi-buffer ByteBuffs are split
   * into pieces whose sizes are derived from {@code split}, so that piece boundaries fall at
   * different places in the framing.
   */
  static ByteBuff buff(Kind kind, byte[] content, int pad, int tail, int split) {
    int total = pad + content.length + tail;
    byte[] all = new byte[total];
    Arrays.fill(all, (byte) 0x5a);
    System.arraycopy(content, 0, all, pad, content.length);
    ByteBuff buff;
    if (kind.isMulti()) {
      List<ByteBuffer> pieces = new ArrayList<>();
      int[] sizes = { 1 + split % 5, 2 + split % 11, 3 + split % 7, 1 + split % 3 };
      int off = 0;
      int i = 0;
      while (off < total) {
        int size = Math.min(total - off, i < sizes.length ? sizes[i] : 1 + (split + i) % 4099);
        ByteBuffer bb =
          kind.isDirect() ? ByteBuffer.allocateDirect(size) : ByteBuffer.allocate(size);
        bb.put(all, off, size);
        bb.flip();
        pieces.add(bb);
        off += size;
        i++;
      }
      if (pieces.isEmpty()) {
        pieces.add(kind.isDirect() ? ByteBuffer.allocateDirect(0) : ByteBuffer.allocate(0));
      }
      buff = new MultiByteBuff(pieces.toArray(new ByteBuffer[0]));
    } else {
      ByteBuffer bb =
        kind.isDirect() ? ByteBuffer.allocateDirect(total) : ByteBuffer.allocate(total);
      bb.put(all);
      bb.clear();
      buff = new SingleByteBuff(bb);
    }
    buff.limit(pad + content.length);
    buff.position(pad);
    return buff;
  }

  /** Returns the bytes of a ByteBuff between the given indexes, not changing it. */
  static byte[] bytes(ByteBuff buff, int from, int to) {
    byte[] b = new byte[to - from];
    buff.get(from, b, 0, b.length);
    return b;
  }

  /**
   * Decompresses with the ByteBuff decompressor from an input of the given kind into an output of
   * the given kind with {@code extraSpace} bytes more room than needed, and checks the result, the
   * returned length, and the positions of both buffers afterwards.
   */
  static void checkDecompress(ByteBuffDecompressor decompressor, byte[] compressed, byte[] expected,
    Kind inKind, Kind outKind, int extraSpace, int split, String what) throws IOException {
    ByteBuff input = buff(inKind, compressed, INPUT_PAD, 5, split);
    ByteBuff output =
      buff(outKind, new byte[expected.length + extraSpace], OUTPUT_PAD, 9, split + 1);
    assertTrue(decompressor.canDecompress(output, input), what);
    int n = decompressor.decompress(output, input, compressed.length);
    assertEquals(expected.length, n, what);
    assertEquals(INPUT_PAD + compressed.length, input.position(), what + ": input position");
    assertEquals(OUTPUT_PAD + expected.length, output.position(), what + ": output position");
    assertArrayEquals(expected, bytes(output, OUTPUT_PAD, OUTPUT_PAD + n), what);
  }
}
