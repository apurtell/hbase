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

import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;
import org.apache.hadoop.io.compress.BlockCompressorStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Writes the block format of {@link ZstdFormat}, as Hadoop's block compressor stream writes it, but
 * never a block of {@link ZstdFormat#MAX_BLOCK_LENGTH} or more. The block compressor stream writes
 * one write larger than its buffer as one block of that length, so a larger write is given to it in
 * pieces of at most {@link #MAX_WRITE}, each of which becomes a block of its own. Readers of the
 * block format read a sequence of blocks as the concatenation of their data.
 * <p>
 * The codec writes with this stream for a compressor other than its own. For its own compressor it
 * writes with {@link BlockCompressorStreams}, given the same largest piece, which writes the same
 * bytes.
 */
@InterfaceAudience.Private
final class ZstdBlockCompressorStream extends BlockCompressorStream {

  /** The largest piece of a write given to the block compressor stream at once. */
  static final int MAX_WRITE = ZstdFormat.MAX_BLOCK_LENGTH / 2;

  private final int maxWrite;

  ZstdBlockCompressorStream(OutputStream out, Compressor compressor, int bufferSize,
    int compressionOverhead) {
    this(out, compressor, bufferSize, compressionOverhead, MAX_WRITE);
  }

  /**
   * With a smaller largest piece, for tests.
   * @throws IllegalArgumentException if the buffer size is not positive, or a block holds no input
   *                                  or more than {@link Integer#MAX_VALUE} bytes
   */
  ZstdBlockCompressorStream(OutputStream out, Compressor compressor, int bufferSize,
    int compressionOverhead, int maxWrite) {
    super(out, compressor, checkBufferSize(bufferSize, compressionOverhead), compressionOverhead);
    if (maxWrite <= 0 || maxWrite > MAX_WRITE) {
      throw new IllegalArgumentException("Illegal largest write " + maxWrite);
    }
    this.maxWrite = maxWrite;
  }

  /** Returns the buffer size, after checking that a block holds at least one byte of input. */
  private static int checkBufferSize(int bufferSize, int compressionOverhead) {
    BlockCompressorStreams.maxInputSize(bufferSize, compressionOverhead);
    return bufferSize;
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    Objects.requireNonNull(b, "b");
    if (off < 0 || len < 0 || len > b.length - off) {
      throw new IndexOutOfBoundsException();
    }
    while (len > maxWrite) {
      super.write(b, off, maxWrite);
      off += maxWrite;
      len -= maxWrite;
    }
    super.write(b, off, len);
  }
}
