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

import static java.util.Collections.singletonList;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import org.apache.hadoop.hbase.io.compress.pure.lib.hadoop.HadoopInputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.hadoop.HadoopOutputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.hadoop.HadoopStreams;
import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
public class BZip2HadoopStreams implements HadoopStreams {
  @Override
  public String getDefaultFileExtension() {
    return ".bz2";
  }

  @Override
  public List<String> getHadoopCodecName() {
    return singletonList("org.apache.hadoop.io.compress.BZip2Codec");
  }

  @Override
  public HadoopInputStream createInputStream(InputStream in) {
    return new BZip2HadoopInputStream(in);
  }

  @Override
  public HadoopOutputStream createOutputStream(OutputStream out) {
    return new BZip2HadoopOutputStream(out);
  }

  /**
   * Creates a stream that reads bzip2 streams from the given input with the given decoder. The
   * decoder must not be used for anything else until the stream is closed.
   */
  public HadoopInputStream createInputStream(InputStream in, CBZip2InputStream decoder) {
    return new BZip2HadoopInputStream(in, decoder);
  }

  /**
   * Creates a stream that writes bzip2 streams of the given block size, in units of 100 KB from 1
   * to 9, to the given output with the given encoder. The encoder must not be used for anything
   * else until the stream is closed.
   */
  public HadoopOutputStream createOutputStream(OutputStream out, CBZip2OutputStream encoder,
    int blockSize100k) {
    return new BZip2HadoopOutputStream(out, encoder, blockSize100k);
  }
}
