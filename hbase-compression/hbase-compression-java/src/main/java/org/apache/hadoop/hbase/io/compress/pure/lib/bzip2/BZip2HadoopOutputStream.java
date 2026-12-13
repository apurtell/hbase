/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.hadoop.hbase.io.compress.pure.lib.bzip2;

import static java.util.Objects.requireNonNull;

import java.io.IOException;
import java.io.OutputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.hadoop.HadoopOutputStream;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Writes bzip2 streams, each starting with "BZh". Data written after {@link #finish()} starts a new
 * stream.
 */
// forked from Apache Hadoop
@InterfaceAudience.Private
class BZip2HadoopOutputStream extends HadoopOutputStream {
  private static final byte[] SIGNATURE = { 'B', 'Z' };
  static final int DEFAULT_BLOCK_SIZE = 9;

  private final OutputStream rawOutput;
  private final CBZip2OutputStream encoder;
  private final int blockSize100k;
  private boolean initialized;
  // Whether this stream has started a bzip2 stream and not finished it
  private boolean streamOpen;

  BZip2HadoopOutputStream(OutputStream out) {
    this(out, new CBZip2OutputStream(), DEFAULT_BLOCK_SIZE);
  }

  /**
   * Writes to the given output with the given encoder, which this stream uses until it is closed,
   * and the given block size, in units of 100 KB, from 1 to 9.
   */
  BZip2HadoopOutputStream(OutputStream out, CBZip2OutputStream encoder, int blockSize100k) {
    if (blockSize100k < 1 || blockSize100k > 9) {
      throw new IllegalArgumentException(
        "bzip2 block size must be between 1 and 9, not " + blockSize100k);
    }
    this.rawOutput = requireNonNull(out, "out is null");
    this.encoder = requireNonNull(encoder, "encoder is null");
    this.blockSize100k = blockSize100k;
  }

  @Override
  public void write(int b) throws IOException {
    openStreamIfNecessary();
    encoder.write(b);
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    openStreamIfNecessary();
    encoder.write(b, off, len);
  }

  @Override
  public void finish() throws IOException {
    if (streamOpen) {
      streamOpen = false;
      encoder.finish();
    }
  }

  @Override
  public void flush() throws IOException {
    if (streamOpen) {
      encoder.flush();
    }
    rawOutput.flush();
  }

  @Override
  public void close() throws IOException {
    try {
      // it the stream has never been initialized, create an empty block
      if (!initialized) {
        openStreamIfNecessary();
      }
      finish();
    } finally {
      rawOutput.close();
    }
  }

  private void openStreamIfNecessary() throws IOException {
    if (!streamOpen) {
      initialized = true;
      // write magic
      rawOutput.write(SIGNATURE);
      // open new block
      encoder.start(rawOutput, blockSize100k);
      streamOpen = true;
    }
  }
}
