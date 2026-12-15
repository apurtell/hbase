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

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdStreamDecoder;
import org.apache.hadoop.io.compress.BlockDecompressorStream;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Creates the decompressor streams of the Java codecs.
 */
@InterfaceAudience.Private
final class BlockDecompressorStreams {

  /**
   * The size the buffer of a decompressor stream starts at, when the codec's buffer size is larger.
   * The stream holds one compressed chunk at a time in this buffer and grows it to fit a larger
   * chunk, so starting small costs one reallocation for a large chunk, and saves allocating and
   * zeroing a buffer of the full size for every stream over small data, such as the cell blocks of
   * an RPC, which are a few KB.
   */
  static final int INITIAL_BUFFER_SIZE = 4 * 1024;

  private BlockDecompressorStreams() {
  }

  /**
   * Returns a block decompressor stream over the given input, whose buffer starts at the smaller of
   * the codec's buffer size and {@link #INITIAL_BUFFER_SIZE} and grows with the data of a chunk as
   * it is read.
   */
  static CompressionInputStream create(InputStream in, Decompressor decompressor, int bufferSize)
    throws IOException {
    return new Stream(in, decompressor, Math.min(bufferSize, INITIAL_BUFFER_SIZE));
  }

  /**
   * A block decompressor stream that reads a compressed chunk into a buffer that grows with the
   * bytes read, at most doubling for each part of the chunk that arrived, so that the buffer is
   * never larger than twice the data the input supplied, whatever length the chunk declares. A
   * negative chunk length is rejected with an IOException.
   */
  static final class Stream extends BlockDecompressorStream {

    Stream(InputStream in, Decompressor decompressor, int bufferSize) throws IOException {
      super(in, decompressor, bufferSize);
    }

    @Override
    protected int getCompressedData() throws IOException {
      checkStream();
      final int b1 = in.read();
      final int b2 = in.read();
      final int b3 = in.read();
      final int b4 = in.read();
      if ((b1 | b2 | b3 | b4) < 0) {
        throw new EOFException();
      }
      final int len = (b1 << 24) | (b2 << 16) | (b3 << 8) | b4;
      if (len < 0) {
        throw new IOException("Invalid compressed chunk length " + len);
      }
      int n = 0;
      int emptyReads = 0;
      while (n < len) {
        if (n == buffer.length) {
          buffer = Arrays.copyOf(buffer, (int) Math.min(len, 2L * n));
        }
        int count = in.read(buffer, n, Math.min(len, buffer.length) - n);
        if (count < 0) {
          throw new EOFException("Unexpected end of block in input stream");
        }
        if (count == 0) {
          ZstdStreamDecoder.checkEmptyReads(++emptyReads);
          continue;
        }
        emptyReads = 0;
        n += count;
      }
      return len;
    }
  }
}
