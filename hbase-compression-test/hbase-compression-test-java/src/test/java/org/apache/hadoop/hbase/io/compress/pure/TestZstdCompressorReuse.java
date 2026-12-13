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

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import org.apache.hadoop.hbase.io.compress.pure.ZstdLevelTestInputs.InputClass;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdDecompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A {@link ZstdCompressor} reused for many inputs, as codec pools reuse compressors, must produce
 * for each input the same bytes as a new compressor.
 */
@Tag(SmallTests.TAG)
public class TestZstdCompressorReuse {

  private static byte[] compressNew(byte[] input) {
    return compress(new ZstdCompressor(), input);
  }

  private static byte[] compress(ZstdCompressor compressor, byte[] input) {
    byte[] out = new byte[compressor.maxCompressedLength(input.length)];
    int n = compressor.compress(input, 0, input.length, out, 0, out.length);
    return Arrays.copyOf(out, n);
  }

  private static List<byte[]> inputs() {
    List<byte[]> inputs = new ArrayList<>();
    SplittableRandom rnd = new SplittableRandom(19);
    byte[] text = ZstdLevelTestInputs.get(InputClass.WAL_VALUES).getData();
    byte[] large = new byte[3 * 128 * 1024 + 5];
    for (int p = 0; p < large.length; p += text.length) {
      System.arraycopy(text, 0, large, p, Math.min(text.length, large.length - p));
      large[p] ^= 1;
    }
    for (InputClass c : InputClass.values()) {
      inputs.add(ZstdLevelTestInputs.get(c).getData());
    }
    inputs.add(new byte[0]);
    inputs.add(large);
    inputs.add(new byte[] { 1, 2, 3 });
    inputs.add(Arrays.copyOf(large, 128 * 1024));
    inputs.add(Arrays.copyOf(large, 128 * 1024 + 1));
    for (int i = 0; i < 8; i++) {
      int length = rnd.nextInt(large.length);
      int offset = rnd.nextInt(large.length - length + 1);
      inputs.add(Arrays.copyOfRange(large, offset, offset + length));
    }
    inputs.add(ZstdLevelTestInputs.get(InputClass.BLOCK_KV).getData());
    return inputs;
  }

  @Test
  public void testReusedCompressorMatchesNewCompressor() {
    ZstdCompressor compressor = new ZstdCompressor();
    List<byte[]> inputs = inputs();
    for (int i = 0; i < inputs.size(); i++) {
      byte[] input = inputs.get(i);
      byte[] compressed = compress(compressor, input);
      assertArrayEquals(compressNew(input), compressed,
        "input " + i + " of " + input.length + " bytes");
      byte[] decoded = new byte[input.length];
      new ZstdDecompressor().decompress(compressed, 0, compressed.length, decoded, 0,
        decoded.length);
      assertArrayEquals(input, decoded, "input " + i + " decoded");
    }
  }

  @Test
  public void testReusedCompressorWithByteBuffers() {
    ZstdCompressor compressor = new ZstdCompressor();
    for (byte[] input : inputs()) {
      ByteBuffer in = ByteBuffer.allocateDirect(Math.max(1, input.length));
      in.put(input).flip();
      ByteBuffer out = ByteBuffer.allocateDirect(compressor.maxCompressedLength(input.length));
      compressor.compress(in, out);
      out.flip();
      byte[] got = new byte[out.remaining()];
      out.get(got);
      assertArrayEquals(compressNew(input), got, input.length + " bytes in direct buffers");
    }
  }

  /**
   * Over a GiB of input through one compressor moves its table indexes through their whole range,
   * so that they start again from the beginning; outputs before and after must not change.
   */
  @Test
  public void testReusedCompressorOverManyInputs() {
    byte[] filler = new byte[4 << 20];
    Arrays.fill(filler, (byte) 0x61);
    byte[] input = ZstdLevelTestInputs.get(InputClass.BLOCK_KV).getData();
    byte[] expected = compressNew(input);
    ZstdCompressor compressor = new ZstdCompressor();
    byte[] out = new byte[compressor.maxCompressedLength(filler.length)];
    for (int i = 0; i < 300; i++) {
      compressor.compress(filler, 0, filler.length, out, 0, out.length);
      if (i % 25 == 0) {
        assertArrayEquals(expected, compress(compressor, input), "after " + i + " inputs");
      }
    }
    assertArrayEquals(expected, compress(compressor, input), "after all inputs");
  }
}
