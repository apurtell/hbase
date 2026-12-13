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

import static org.apache.hadoop.hbase.io.compress.pure.TestAircompressorUpstreamEquivalence.attempt;
import static org.apache.hadoop.hbase.io.compress.pure.TestAircompressorUpstreamEquivalence.generate;
import static org.apache.hadoop.hbase.io.compress.pure.TestAircompressorUpstreamEquivalence.readStream;
import static org.apache.hadoop.hbase.io.compress.pure.TestAircompressorUpstreamEquivalence.upstreamStreams;
import static org.apache.hadoop.hbase.io.compress.pure.TestAircompressorUpstreamEquivalence.writeStream;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import org.apache.hadoop.hbase.io.compress.pure.TestAircompressorUpstreamEquivalence.DataKind;
import org.apache.hadoop.hbase.io.compress.pure.TestAircompressorUpstreamEquivalence.Outcome;
import org.apache.hadoop.hbase.io.compress.pure.TestAircompressorUpstreamEquivalence.StreamFactory;
import org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2HadoopStreams;
import org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.CBZip2InputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.CBZip2OutputStream;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks that the bzip2 sources maintained in HBase read and write the same format as the upstream
 * aircompressor library they were derived from.
 * <p>
 * The HBase copy sorts blocks differently, as libbz2 does, so its compressed bytes can differ from
 * upstream's and are not compared. Every input is compressed by both implementations and each
 * implementation decompresses the output of the other. The decompressed data must equal the input.
 * The HBase copy also reads streams that follow one another in the same input, as Hadoop's codec
 * does.
 * <p>
 * The upstream bzip2 code is byte oriented and runs on any platform.
 */
@Tag(MediumTests.TAG)
public class TestBZip2UpstreamEquivalence {

  private static final long SEED = 0x425a6831L;

  private static final int[] STREAM_SIZES =
    { 0, 1, 17, 1000, 9999, 10000, 65537, 900_000, (1 << 20) + 13 };

  private static final BZip2HadoopStreams HBASE = new BZip2HadoopStreams();

  /** The HBase streams, with an encoder and decoder that one stream after another reuses. */
  private static StreamFactory hbaseStreams(int blockSize, CBZip2OutputStream encoder,
    CBZip2InputStream decoder) {
    return new StreamFactory() {
      @Override
      public OutputStream output(OutputStream out) {
        return HBASE.createOutputStream(out, encoder, blockSize);
      }

      @Override
      public InputStream input(InputStream in) {
        return HBASE.createInputStream(in, decoder);
      }
    };
  }

  @Test
  public void testBzip2Streams() {
    StreamFactory hbase = hbaseStreams(9, new CBZip2OutputStream(), new CBZip2InputStream());
    StreamFactory upstream = upstreamStreams(new io.airlift.compress.bzip2.BZip2HadoopStreams());
    for (DataKind kind : DataKind.values()) {
      for (int size : STREAM_SIZES) {
        long seed = SEED + 17L * size + kind.ordinal();
        byte[] data = generate(kind, size, seed);
        String what = "bzip2 stream " + kind + " size=" + size;
        Outcome h = attempt(() -> writeStream(hbase, data, seed));
        Outcome u = attempt(() -> writeStream(upstream, data, seed));
        assertEquals(true, h.ok(), what + " HBase compression: " + h);
        assertEquals(true, u.ok(), what + " upstream compression: " + u);
        assertEquals(Outcome.of(data), attempt(() -> readStream(upstream, h.bytes, seed)),
          what + " upstream reading HBase output");
        assertEquals(Outcome.of(data), attempt(() -> readStream(hbase, u.bytes, seed)),
          what + " HBase reading upstream output");
        assertEquals(Outcome.of(data), attempt(() -> readStream(hbase, h.bytes, seed)),
          what + " HBase round trip");

        // Two complete compressed streams back to back: the HBase copy reads both
        byte[] twice = new byte[h.bytes.length + u.bytes.length];
        System.arraycopy(h.bytes, 0, twice, 0, h.bytes.length);
        System.arraycopy(u.bytes, 0, twice, h.bytes.length, u.bytes.length);
        byte[] doubled = new byte[data.length * 2];
        System.arraycopy(data, 0, doubled, 0, data.length);
        System.arraycopy(data, 0, doubled, data.length, data.length);
        assertEquals(Outcome.of(doubled), attempt(() -> readStream(hbase, twice, seed)),
          what + " concatenated");
      }
    }
  }

  /**
   * Every block size writes a stream that upstream reads, and the encoder and decoder carry no
   * state from one stream to the next: a reused encoder writes the same bytes as a new one.
   */
  @Test
  public void testBlockSizesAndReuse() throws IOException {
    CBZip2OutputStream encoder = new CBZip2OutputStream();
    CBZip2InputStream decoder = new CBZip2InputStream();
    StreamFactory upstream = upstreamStreams(new io.airlift.compress.bzip2.BZip2HadoopStreams());
    int[] sizes = { 250_000, 0, 3000, 1, 120_000 };
    for (int blockSize = 9; blockSize >= 1; blockSize--) {
      for (int size : sizes) {
        for (DataKind kind : DataKind.values()) {
          long seed = SEED + 31L * size + 7L * blockSize + kind.ordinal();
          byte[] data = generate(kind, size, seed);
          String what = "bzip2 block size " + blockSize + " " + kind + " size=" + size;
          byte[] reused = writeStream(hbaseStreams(blockSize, encoder, decoder), data, seed);
          byte[] fresh = writeStream(
            hbaseStreams(blockSize, new CBZip2OutputStream(), new CBZip2InputStream()), data, seed);
          assertArrayEquals(fresh, reused, what + " reused encoder");
          assertEquals((byte) ('0' + blockSize), reused[3], what + " block size in header");
          assertArrayEquals(data, readStream(upstream, reused, seed), what + " upstream reading");
          assertArrayEquals(data,
            readStream(hbaseStreams(blockSize, encoder, decoder), reused, seed),
            what + " reused decoder");
        }
      }
    }
  }

  /** Streams written with different block sizes, one after another, are read as one input. */
  @Test
  public void testConcatenatedBlockSizes() throws IOException {
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    ByteArrayOutputStream expected = new ByteArrayOutputStream();
    CBZip2OutputStream encoder = new CBZip2OutputStream();
    int[] blockSizes = { 1, 9, 2, 5 };
    for (int i = 0; i < blockSizes.length; i++) {
      byte[] data = generate(DataKind.RECORDS, 150_000 + 1000 * i, SEED + i);
      expected.write(data);
      compressed.write(writeStream(hbaseStreams(blockSizes[i], encoder, null), data, SEED + i));
    }
    // An empty stream at the end
    compressed.write(writeStream(hbaseStreams(3, encoder, null), new byte[0], SEED));
    assertArrayEquals(expected.toByteArray(),
      readStream(hbaseStreams(9, null, new CBZip2InputStream()), compressed.toByteArray(), SEED));
  }
}
