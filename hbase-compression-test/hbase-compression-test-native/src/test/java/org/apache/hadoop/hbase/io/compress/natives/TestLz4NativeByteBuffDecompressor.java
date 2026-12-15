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
package org.apache.hadoop.hbase.io.compress.natives;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.Lz4Codec;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.nio.MultiByteBuff;
import org.apache.hadoop.hbase.nio.SingleByteBuff;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.IOUtils;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The ByteBuff decompressor of {@link Lz4NativeCodec}: data written by the LZ4 codecs must
 * decompress through it to the bytes the codec's decompressor stream returns, from and into single
 * and multi-buffer ByteBuffs on the heap and in direct memory. With the native kernel, chunks
 * between direct single buffers are decompressed in place, and malformed chunks are rejected there
 * with an IOException as on the array path. Runs the Java kernel cases without the native library.
 */
@Tag(SmallTests.TAG)
public class TestLz4NativeByteBuffDecompressor {

  private static final long SEED = 0x4c7a344e61746976L;
  private static final int INPUT_PAD = 3;
  private static final int OUTPUT_PAD = 7;

  /** The kinds of ByteBuff the decompressor is tested with. */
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

  private static Lz4NativeCodec nativeCodec(boolean nativeKernels) {
    Configuration conf = new Configuration(false);
    conf.setBoolean(NativeKernels.COMPRESS_KEY, nativeKernels);
    conf.setBoolean(NativeKernels.DECOMPRESS_KEY, nativeKernels);
    if (nativeKernels) {
      NativeTestSupport.requireNative(conf);
    }
    Lz4NativeCodec codec = new Lz4NativeCodec();
    codec.setConf(conf);
    return codec;
  }

  private static byte[] text(int size, long seed) {
    StringBuilder sb = new StringBuilder();
    Random rnd = new Random(seed);
    String[] words = { "row", "family", "qualifier", "value", "timestamp", "region", "store" };
    while (sb.length() < size) {
      sb.append(words[rnd.nextInt(words.length)]).append('-').append(rnd.nextInt(1000))
        .append(rnd.nextBoolean() ? ' ' : '/');
    }
    return Arrays.copyOf(sb.toString().getBytes(StandardCharsets.UTF_8), size);
  }

  private static List<byte[]> inputs() {
    List<byte[]> inputs = new ArrayList<>();
    inputs.add(new byte[0]);
    inputs.add(new byte[] { 42 });
    // Shorter than the native decompression threshold once compressed
    inputs.add(text(200, SEED));
    inputs.add(text(4000, SEED + 1));
    inputs.add(text(64 * 1024, SEED + 2));
    byte[] random = new byte[64 * 1024];
    new Random(SEED + 3).nextBytes(random);
    inputs.add(random);
    // More than one chunk of the default buffer size
    inputs.add(text(300 * 1024, SEED + 4));
    return inputs;
  }

  private static byte[] compress(CompressionCodec codec, byte[] data) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (OutputStream out = codec.createOutputStream(bytes)) {
      out.write(data);
    }
    return bytes.toByteArray();
  }

  private static byte[] streamDecompress(CompressionCodec codec, byte[] compressed, int length)
    throws IOException {
    byte[] plain = new byte[length];
    try (InputStream in = codec.createInputStream(new ByteArrayInputStream(compressed))) {
      IOUtils.readFully(in, plain, 0, plain.length);
      assertEquals(-1, in.read(), "Stream has more data than expected");
    }
    return plain;
  }

  /**
   * Returns a ByteBuff of the given kind holding {@code content} from {@code pad} on, followed by
   * {@code tail} more bytes, with its position at {@code pad} and its limit after the content.
   */
  private static ByteBuff buff(Kind kind, byte[] content, int pad, int tail, int split) {
    int total = pad + content.length + tail;
    byte[] all = new byte[total];
    Arrays.fill(all, (byte) 0x5a);
    System.arraycopy(content, 0, all, pad, content.length);
    ByteBuff buff;
    if (kind.isMulti()) {
      List<ByteBuffer> pieces = new ArrayList<>();
      int off = 0;
      for (int i = 0; off < total; i++) {
        int size = Math.min(total - off, 1 + (split + 7 * i) % 4099);
        ByteBuffer bb =
          kind.isDirect() ? ByteBuffer.allocateDirect(size) : ByteBuffer.allocate(size);
        bb.put(all, off, size);
        bb.flip();
        pieces.add(bb);
        off += size;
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

  private static void checkDecompress(ByteBuffDecompressor decompressor, byte[] compressed,
    byte[] expected, Kind inKind, Kind outKind, int split, String what) throws IOException {
    ByteBuff input = buff(inKind, compressed, INPUT_PAD, 5, split);
    ByteBuff output = buff(outKind, new byte[expected.length], OUTPUT_PAD, 9, split + 1);
    assertTrue(decompressor.canDecompress(output, input), what);
    int n = decompressor.decompress(output, input, compressed.length);
    assertEquals(expected.length, n, what);
    assertEquals(INPUT_PAD + compressed.length, input.position(), what + ": input position");
    assertEquals(OUTPUT_PAD + expected.length, output.position(), what + ": output position");
    byte[] got = new byte[n];
    output.get(OUTPUT_PAD, got, 0, n);
    assertArrayEquals(expected, got, what);
  }

  private static void checkAllKinds(boolean nativeKernels) throws IOException {
    Lz4NativeCodec codec = nativeCodec(nativeKernels);
    Lz4Codec java = new Lz4Codec();
    ByteBuffDecompressor decompressor = codec.createByteBuffDecompressor();
    int split = 0;
    for (byte[] data : inputs()) {
      for (CompressionCodec writer : new CompressionCodec[] { codec, java }) {
        byte[] compressed = compress(writer, data);
        byte[] expected = streamDecompress(java, compressed, data.length);
        assertArrayEquals(data, expected);
        for (Kind in : Kind.values()) {
          for (Kind out : Kind.values()) {
            checkDecompress(decompressor, compressed, expected, in, out, split++,
              writer.getClass().getSimpleName() + " " + data.length + " bytes, native "
                + nativeKernels + ", " + in + " to " + out);
          }
        }
      }
    }
  }

  @Test
  public void testNativeKernel() throws IOException {
    NativeTestSupport.assumeNative();
    checkAllKinds(true);
  }

  @Test
  public void testJavaKernel() throws IOException {
    checkAllKinds(false);
  }

  @Test
  public void testMalformedChunkBetweenDirectBuffers() throws IOException {
    NativeTestSupport.assumeNative();
    ByteBuffDecompressor decompressor = nativeCodec(true).createByteBuffDecompressor();
    byte[] data = text(64 * 1024, SEED + 5);
    byte[] compressed = compress(nativeCodec(true), data);
    // The framing is the uncompressed length, then the compressed length, then the block. Break
    // the block in several ways while keeping the framing.
    int blockStart = 8;
    List<byte[]> broken = new ArrayList<>();
    byte[] zeroOffset = compressed.clone();
    // A token of all literals is followed by literals; a match offset of zero is invalid. Find the
    // first sequence's offset field by decoding the first token's literal length.
    int token = zeroOffset[blockStart] & 0xff;
    int literals = token >>> 4;
    int pos = blockStart + 1;
    if (literals == 15) {
      int b;
      do {
        b = zeroOffset[pos++] & 0xff;
        literals += b;
      } while (b == 255);
    }
    pos += literals;
    zeroOffset[pos] = 0;
    zeroOffset[pos + 1] = 0;
    broken.add(zeroOffset);
    byte[] longLiterals = compressed.clone();
    longLiterals[blockStart] = (byte) 0xf0;
    longLiterals[blockStart + 1] = (byte) 0xff;
    longLiterals[blockStart + 2] = (byte) 0xff;
    broken.add(longLiterals);
    for (byte[] b : broken) {
      ByteBuff input = buff(Kind.DIRECT, b, INPUT_PAD, 5, 0);
      ByteBuff output = buff(Kind.DIRECT, new byte[data.length], OUTPUT_PAD, 9, 1);
      assertThrows(IOException.class, () -> decompressor.decompress(output, input, b.length));
    }
  }

  @Test
  public void testAllowSetting() {
    Configuration conf = new Configuration(false);
    conf.setBoolean(NativeKernels.COMPRESS_KEY, false);
    conf.setBoolean(NativeKernels.DECOMPRESS_KEY, false);
    conf.setBoolean(Lz4Codec.LZ4_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY, false);
    Lz4NativeCodec codec = new Lz4NativeCodec();
    codec.setConf(conf);
    ByteBuff in = buff(Kind.DIRECT, new byte[16], 0, 0, 0);
    ByteBuff out = buff(Kind.DIRECT, new byte[16], 0, 0, 0);
    assertFalse(codec.createByteBuffDecompressor().canDecompress(out, in));
    conf.setBoolean(Lz4Codec.LZ4_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY, true);
    codec.setConf(conf);
    assertTrue(codec.createByteBuffDecompressor().canDecompress(out, in));
  }
}
