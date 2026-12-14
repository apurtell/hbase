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
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * A Zstandard compressor that writes one frame in chunks, for data whose size is not known when the
 * frame starts and that is not held in memory all at once. The frame header records no content
 * size; its window is that of the compressor's level for the chunk size. Each chunk is compressed
 * into blocks of the frame, the blocks of the last chunk ending it, followed by the checksum of the
 * frame's data if the compressor's frame options give one. Matches are found within each chunk.
 * <p>
 * {@link #beginFrame} starts a frame, discarding any frame not completed, then
 * {@link #compressChunk} is called for each chunk, of at most the chunk size, until the last.
 */
@InterfaceAudience.Private
public interface ZstdChunkedFrameCompressor {

  /**
   * Writes the magic number and header of a new frame whose chunks hold at most chunkSize bytes.
   * Returns the bytes written, at most 6.
   */
  int beginFrame(byte[] output, int outputOffset, int maxOutputLength, int chunkSize);

  /**
   * Compresses a chunk of at most the chunk size into blocks of the frame, followed, for the last
   * chunk, by the frame's checksum if it has one. A buffer of
   * {@link org.apache.hadoop.hbase.io.compress.pure.lib.Compressor#maxCompressedLength} of the
   * chunk size holds the output. Returns the bytes written.
   */
  int compressChunk(byte[] input, int inputOffset, int inputLength, byte[] output, int outputOffset,
    int maxOutputLength, boolean lastChunk);
}
