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

import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.blockCodec;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.compress;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.data;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.frameCodec;
import static org.apache.hadoop.hbase.io.compress.pure.ZstdFormatTestUtil.readAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdStreamDecoder;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Reads of the Java Zstandard codec's streams always make progress: an underlying stream that
 * returns no data, neither data nor its end, a few times in a row is read on, and one that keeps
 * doing so fails the read, in both formats and wherever the codec reads.
 */
@Tag(SmallTests.TAG)
public class TestZstdReadProgress {

  private static final Duration TIMEOUT = Duration.ofSeconds(60);

  /**
   * A stream over the data that returns no data the given number of times before each read that
   * returns data, at most seven bytes at a time, and at the end of the data either reports the end
   * or returns no data forever.
   */
  static final class StallingStream extends InputStream {
    private final byte[] data;
    private final int emptyReadsBeforeData;
    private final boolean stallAtEnd;
    private int pos;
    private int emptyReads;

    StallingStream(byte[] data, int emptyReadsBeforeData, boolean stallAtEnd) {
      this.data = data;
      this.emptyReadsBeforeData = emptyReadsBeforeData;
      this.stallAtEnd = stallAtEnd;
    }

    @Override
    public int read() {
      // A single byte read cannot return no data; it returns a byte or reports the end
      return pos < data.length ? data[pos++] & 0xFF : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (len == 0) {
        return 0;
      }
      if (pos >= data.length) {
        return stallAtEnd ? 0 : -1;
      }
      if (emptyReads < emptyReadsBeforeData) {
        emptyReads++;
        return 0;
      }
      emptyReads = 0;
      int n = Math.min(Math.min(len, 7), data.length - pos);
      System.arraycopy(data, pos, b, off, n);
      pos += n;
      return n;
    }
  }

  private static byte[] read(ZstdCodec codec, InputStream in) throws IOException {
    try (CompressionInputStream cin = codec.createInputStream(in, codec.createDecompressor())) {
      return readAll(cin);
    }
  }

  private static void assertFailsWithoutProgress(byte[] prefix, String what) {
    assertTimeoutPreemptively(TIMEOUT, () -> {
      IOException e = assertThrows(IOException.class,
        () -> read(frameCodec(), new StallingStream(prefix, 0, true)), what);
      assertTrue(String.valueOf(e.getMessage()).contains("consecutive reads"), what + ": " + e);
    }, what);
  }

  @Test
  public void testFewEmptyReadsAreReadOn() throws Exception {
    byte[] in = data(300_000, 1);
    for (ZstdCodec writer : new ZstdCodec[] { frameCodec(), blockCodec() }) {
      byte[] c = compress(writer, in);
      for (int empty : new int[] { 1, ZstdStreamDecoder.MAX_EMPTY_READS - 1 }) {
        assertTimeoutPreemptively(TIMEOUT,
          () -> assertArrayEquals(in, read(frameCodec(), new StallingStream(c, empty, false))),
          "frames " + writer.isWritingFrames() + ", empty reads " + empty);
      }
    }
  }

  @Test
  public void testNoProgressFails() throws Exception {
    byte[] frames = compress(frameCodec(), data(300_000, 2));
    byte[] blocks = compress(blockCodec(), data(300_000, 2));
    // Before the format is detected
    assertFailsWithoutProgress(new byte[0], "no data");
    assertFailsWithoutProgress(Arrays.copyOf(frames, 2), "part of the first four bytes");
    // In a frame, and between frames
    assertFailsWithoutProgress(Arrays.copyOf(frames, 10), "in a frame");
    assertFailsWithoutProgress(Arrays.copyOf(frames, frames.length / 2), "in a later frame");
    // In a block format chunk, after its length
    assertFailsWithoutProgress(Arrays.copyOf(blocks, 8), "at the start of a chunk");
    assertFailsWithoutProgress(Arrays.copyOf(blocks, 20), "in a chunk");
  }
}
