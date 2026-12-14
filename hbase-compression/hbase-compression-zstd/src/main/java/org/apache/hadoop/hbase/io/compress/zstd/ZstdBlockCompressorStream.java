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
package org.apache.hadoop.hbase.io.compress.zstd;

import java.io.IOException;
import java.io.OutputStream;
import org.apache.hadoop.io.compress.BlockCompressorStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Writes the block format of {@link ZstdFormat} as Hadoop's block compressor stream writes it, and
 * refuses to write a block of {@link ZstdFormat#MAX_BLOCK_LENGTH} bytes or more, whose length a
 * reader could take for the start of the frame format. The block compressor stream writes a write
 * larger than its buffer as one block of that length, and smaller writes into blocks of at most its
 * buffer size, so the stream refuses a write of that length or more, and a buffer size larger than
 * that length.
 */
@InterfaceAudience.Private
final class ZstdBlockCompressorStream extends BlockCompressorStream {

  ZstdBlockCompressorStream(OutputStream out, Compressor compressor, int bufferSize,
    int compressionOverhead) {
    super(out, compressor, checkBufferSize(bufferSize), compressionOverhead);
  }

  private static int checkBufferSize(int bufferSize) {
    if (bufferSize > ZstdFormat.MAX_BLOCK_LENGTH) {
      throw new IllegalArgumentException("A Zstandard buffer size of " + bufferSize
        + " bytes is larger than the largest block, " + ZstdFormat.MAX_BLOCK_LENGTH + " bytes");
    }
    return bufferSize;
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    if (len >= ZstdFormat.MAX_BLOCK_LENGTH) {
      throw new IOException("A write of " + len + " bytes would be a Zstandard block of "
        + ZstdFormat.MAX_BLOCK_LENGTH + " bytes or more, which the block format does not allow");
    }
    super.write(b, off, len);
  }
}
