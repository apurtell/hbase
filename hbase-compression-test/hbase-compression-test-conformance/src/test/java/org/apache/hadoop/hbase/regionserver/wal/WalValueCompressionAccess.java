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
package org.apache.hadoop.hbase.regionserver.wal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.apache.hadoop.hbase.io.compress.Compression;

/**
 * Runs WAL value compression, {@link CompressionContext.ValueCompressor}, the class the WAL writer
 * and reader use, from the conformance tests, which live in another package.
 */
public final class WalValueCompressionAccess {

  private WalValueCompressionAccess() {
  }

  /**
   * Compresses each value, given as the records of the data, with one value compressor, as the WAL
   * writer compresses the values of the cells it appends.
   * @return the compressed bytes of each value
   */
  public static byte[][] compress(Compression.Algorithm algorithm, byte[] data, int[] records)
    throws IOException {
    CompressionContext.ValueCompressor compressor =
      new CompressionContext.ValueCompressor(algorithm);
    try {
      byte[][] out = new byte[records.length - 1][];
      for (int i = 0; i < out.length; i++) {
        out[i] = compressor.compress(data, records[i], records[i + 1] - records[i]);
      }
      return out;
    } finally {
      compressor.clear();
    }
  }

  /**
   * Decompresses the values with one value compressor, from one input that holds the compressed
   * values one after another, as the WAL reader reads them from a WAL file.
   */
  public static byte[] decompress(Compression.Algorithm algorithm, byte[][] compressed,
    int[] records) throws IOException {
    ByteArrayOutputStream all = new ByteArrayOutputStream();
    for (byte[] c : compressed) {
      all.write(c);
    }
    ByteArrayInputStream in = new ByteArrayInputStream(all.toByteArray());
    CompressionContext.ValueCompressor compressor =
      new CompressionContext.ValueCompressor(algorithm);
    try {
      byte[] out = new byte[records[records.length - 1]];
      for (int i = 0; i < compressed.length; i++) {
        compressor.decompress(in, compressed[i].length, out, records[i],
          records[i + 1] - records[i]);
      }
      if (in.available() != 0) {
        throw new IOException(in.available() + " compressed bytes left after the last value");
      }
      return out;
    } finally {
      compressor.clear();
    }
  }
}
