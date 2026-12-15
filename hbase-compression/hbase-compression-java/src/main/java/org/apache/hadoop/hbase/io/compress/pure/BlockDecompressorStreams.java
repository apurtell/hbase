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
   * the codec's buffer size and {@link #INITIAL_BUFFER_SIZE} and is replaced by one of the length
   * of the first longer chunk. A chunk may be as long as {@link ChunkLimits} allows for the buffer
   * size.
   * @param bufferSizeKey the configuration key of the codec's buffer size, for error messages
   */
  static CompressionInputStream create(InputStream in, Decompressor decompressor, int bufferSize,
    String bufferSizeKey) throws IOException {
    return new Stream(in, decompressor, bufferSize, bufferSizeKey);
  }

  /**
   * A block decompressor stream that reads a compressed chunk as {@link ChunkLimits} reads it: a
   * chunk no longer than a writer with the codec's buffer size produces into a buffer of its
   * length, allocated once and kept for the chunks that follow, and a longer one into a buffer that
   * grows with the bytes read. A chunk length that is negative, or more than the limit on a
   * compressed chunk, is rejected with an IOException before any of the chunk is read.
   */
  static final class Stream extends BlockDecompressorStream {

    private final int codecBufferSize;
    private final int maxChunkLength;
    private final String bufferSizeKey;

    Stream(InputStream in, Decompressor decompressor, int bufferSize, String bufferSizeKey)
      throws IOException {
      super(in, decompressor, Math.min(bufferSize, INITIAL_BUFFER_SIZE));
      this.codecBufferSize = bufferSize;
      this.maxChunkLength = ChunkLimits.maxCompressedLength(bufferSize);
      this.bufferSizeKey = bufferSizeKey;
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
      ChunkLimits.checkCompressedLength(len, maxChunkLength, bufferSizeKey);
      buffer = ChunkLimits.read(in, buffer, len, codecBufferSize);
      return len;
    }
  }
}
