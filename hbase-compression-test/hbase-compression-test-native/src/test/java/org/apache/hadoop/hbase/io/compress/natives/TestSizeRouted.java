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

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import org.apache.hadoop.hbase.io.compress.pure.lib.Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Compressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Decompressor;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * {@link SizeRoutedCompressor} and {@link SizeRoutedDecompressor}: each input goes to the small or
 * the large kernel by its length, through the array and the buffer methods, and the output is the
 * kernel's. Runs without the native library.
 */
@Tag(SmallTests.TAG)
public class TestSizeRouted {

  private static final int MIN_LARGE = 100;

  /** A Java LZ4 compressor that counts its calls. */
  private static final class CountingCompressor extends Lz4Compressor {
    int calls;

    @Override
    public int compress(byte[] input, int inputOffset, int inputLength, byte[] output,
      int outputOffset, int maxOutputLength) {
      calls++;
      return super.compress(input, inputOffset, inputLength, output, outputOffset, maxOutputLength);
    }

    @Override
    public void compress(ByteBuffer input, ByteBuffer output) {
      calls++;
      super.compress(input, output);
    }
  }

  /** A Java LZ4 decompressor that counts its calls. */
  private static final class CountingDecompressor extends Lz4Decompressor {
    int calls;

    @Override
    public int decompress(byte[] input, int inputOffset, int inputLength, byte[] output,
      int outputOffset, int maxOutputLength) {
      calls++;
      return super.decompress(input, inputOffset, inputLength, output, outputOffset,
        maxOutputLength);
    }

    @Override
    public void decompress(ByteBuffer input, ByteBuffer output) {
      calls++;
      super.decompress(input, output);
    }
  }

  @Test
  public void testRoutesByInputLength() {
    CountingCompressor smallC = new CountingCompressor();
    CountingCompressor largeC = new CountingCompressor();
    CountingDecompressor smallD = new CountingDecompressor();
    CountingDecompressor largeD = new CountingDecompressor();
    Compressor c = new SizeRoutedCompressor(smallC, largeC, MIN_LARGE);
    Decompressor d = new SizeRoutedDecompressor(smallD, largeD, MIN_LARGE);
    Random r = new Random(1);
    for (int n : new int[] { 0, 1, MIN_LARGE - 1, MIN_LARGE, MIN_LARGE + 1, 4096 }) {
      // random bytes do not compress, so the compressed length is above the input length
      byte[] data = new byte[n];
      r.nextBytes(data);
      byte[] comp = new byte[c.maxCompressedLength(n) + 3];
      int smallBefore = smallC.calls;
      int clen = c.compress(data, 0, n, comp, 3, comp.length - 3);
      assertEquals(n < MIN_LARGE ? 1 : 0, smallC.calls - smallBefore, "compress n=" + n);
      byte[] out = new byte[n + 5];
      smallBefore = smallD.calls;
      assertEquals(n, d.decompress(comp, 3, clen, out, 5, n));
      assertEquals(clen < MIN_LARGE ? 1 : 0, smallD.calls - smallBefore, "decompress n=" + n);
      assertArrayEquals(data, Arrays.copyOfRange(out, 5, 5 + n));

      ByteBuffer in = ByteBuffer.wrap(data);
      ByteBuffer cbuf = ByteBuffer.allocateDirect(c.maxCompressedLength(n));
      smallBefore = smallC.calls;
      c.compress(in, cbuf);
      assertEquals(n < MIN_LARGE ? 1 : 0, smallC.calls - smallBefore, "compress buffer n=" + n);
      assertEquals(0, in.position());
      cbuf.flip();
      ByteBuffer obuf = ByteBuffer.allocate(n);
      smallBefore = smallD.calls;
      int remaining = cbuf.remaining();
      d.decompress(cbuf, obuf);
      assertEquals(remaining < MIN_LARGE ? 1 : 0, smallD.calls - smallBefore,
        "decompress buffer n=" + n);
      assertEquals(n, obuf.position());
      assertArrayEquals(data, obuf.array());
    }
    // three lengths below the threshold and three at or above it, each through both methods
    assertEquals(6, smallC.calls);
    assertEquals(6, largeC.calls);
  }
}
