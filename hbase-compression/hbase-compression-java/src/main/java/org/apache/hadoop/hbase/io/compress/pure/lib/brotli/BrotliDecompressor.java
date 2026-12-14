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
package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.io.IOException;
import java.nio.ByteBuffer;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The Brotli decoder as a {@link Decompressor}: each call decodes one complete Brotli stream into
 * the output range given, which bounds the decompressed size. Malformed input, and a stream that
 * would decompress to more than the output range holds, end in a {@link MalformedInputException}.
 * The decoder's working memory is kept from one call to the next. Not safe for use by more than one
 * thread at a time.
 */
@InterfaceAudience.Private
public final class BrotliDecompressor implements Decompressor {

  private final BrotliDecoder decoder = new BrotliDecoder();

  @Override
  public int decompress(byte[] input, int inputOffset, int inputLength, byte[] output,
    int outputOffset, int maxOutputLength) throws MalformedInputException {
    try {
      return decoder.decompress(input, inputOffset, inputLength, output, outputOffset,
        maxOutputLength);
    } catch (IOException e) {
      throw malformed(e);
    }
  }

  @Override
  public void decompress(ByteBuffer input, ByteBuffer output) throws MalformedInputException {
    try {
      decoder.decompress(input, output);
    } catch (IOException e) {
      throw malformed(e);
    }
  }

  private static MalformedInputException malformed(IOException e) {
    MalformedInputException m = new MalformedInputException(0, e.getMessage());
    m.initCause(e);
    return m;
  }
}
