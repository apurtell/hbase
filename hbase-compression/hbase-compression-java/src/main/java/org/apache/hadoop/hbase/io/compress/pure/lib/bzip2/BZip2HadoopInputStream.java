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
import java.io.InputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.hadoop.HadoopInputStream;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Reads bzip2 streams from an input, with or without the leading "BZ". Streams that follow one
 * another in the input are read one after another. See {@link CBZip2InputStream}.
 */
// forked from Apache Hadoop
@InterfaceAudience.Private
class BZip2HadoopInputStream extends HadoopInputStream {
  private final InputStream in;
  private final CBZip2InputStream decoder;
  private final byte[] oneByte = new byte[1];

  BZip2HadoopInputStream(InputStream in) {
    this(in, new CBZip2InputStream());
  }

  /**
   * Reads from the given input with the given decoder, which this stream uses until it is closed.
   */
  BZip2HadoopInputStream(InputStream in, CBZip2InputStream decoder) {
    this.in = requireNonNull(in, "in is null");
    this.decoder = requireNonNull(decoder, "decoder is null");
    decoder.start(in);
  }

  @Override
  public int read(byte[] buffer, int offset, int length) throws IOException {
    return decoder.read(buffer, offset, length);
  }

  @Override
  public int read() throws IOException {
    int result = read(oneByte, 0, 1);
    if (result < 0) {
      return result;
    }
    return oneByte[0] & 0xff;
  }

  @Override
  public int available() {
    return decoder.available();
  }

  /**
   * Drops the stream being read and any input buffered from it. The next read expects the start of
   * a stream.
   */
  @Override
  public void resetState() {
    decoder.start(in);
  }

  @Override
  public void close() throws IOException {
    decoder.release();
    in.close();
  }
}
