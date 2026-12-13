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
   * the codec's buffer size and {@link #INITIAL_BUFFER_SIZE}.
   */
  static CompressionInputStream create(InputStream in, Decompressor decompressor, int bufferSize)
    throws IOException {
    return new BlockDecompressorStream(in, decompressor, Math.min(bufferSize, INITIAL_BUFFER_SIZE));
  }
}
