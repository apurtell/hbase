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
package org.apache.hadoop.hbase.io.compress.conformance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Vector;
import org.apache.hadoop.hbase.io.compress.conformance.Report.Cell;
import org.apache.hadoop.hbase.io.compress.conformance.Report.Outcome;
import org.apache.hadoop.hbase.io.compress.pure.SnappyCodec;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Negative controls: the suite must notice a corrupted golden vector, a reader that returns wrong
 * bytes, and a writer that writes wrong bytes. If any of these passed, a passing matrix would mean
 * nothing.
 */
@Tag(SmallTests.TAG)
public class TestNegativeControl {

  /** A golden vector of each algorithm with its bytes changed must be reported. */
  @Test
  public void testCorruptedGoldenVectorDetected() {
    List<Vector> vectors = GoldenVectors.committed();
    assertFalse(vectors.isEmpty());
    for (Algo algo : Algo.values()) {
      if (TestGoldenVectors.java(algo).unavailableReason() != null) {
        // No reader of the algorithm's vectors here, as for BROTLI without Brotli4j's native
        // library
        continue;
      }
      Vector v = null;
      for (Vector c : vectors) {
        if (
          c.algo.equals(algo.name()) && c.kind.equals("STREAM")
            && c.content.equals("text-hbase-default") && !c.path.contains(".b64k")
        ) {
          v = c;
          break;
        }
      }
      assertNotNull(v, "No text stream vector for " + algo);
      byte[] good = GoldenVectors.bytes(v);
      CodecSpec java = TestGoldenVectors.java(algo);
      assertEquals(null, TestGoldenVectors.verify(v, good, java), v.path);
      // A change in the middle of the compressed data, past any header
      byte[] flipped = good.clone();
      flipped[flipped.length / 2] ^= 0x10;
      assertNotNull(TestGoldenVectors.verify(v, flipped, java), v.path + " flipped");
      // The same change, with the manifest check bypassed: decoding must notice it
      assertNotNull(TestGoldenVectors.read(v, flipped, java), v.path + " flipped, decoded");
      // A truncated vector
      byte[] truncated = Arrays.copyOf(good, good.length - 7);
      assertNotNull(TestGoldenVectors.read(v, truncated, java), v.path + " truncated, decoded");
    }
  }

  /** A reader that returns one wrong byte, and a writer that writes one, must fail their cells. */
  @Test
  public void testWrongCodecsDetected() {
    String format = Codecs.of(Algo.SNAPPY).get(0).getFormat();
    CodecSpec java = Codecs.of(Algo.SNAPPY).get(0);
    CodecSpec badReader = CodecSpec
      .builder(Algo.SNAPPY, "bad-reader", CodecSpec.Role.NEW, CorruptingReaderCodec.class.getName())
      .format(format).library("negative control").build();
    CodecSpec badWriter = CodecSpec
      .builder(Algo.SNAPPY, "bad-writer", CodecSpec.Role.NEW, CorruptingWriterCodec.class.getName())
      .format(format).library("negative control").build();
    Report report = new Report("9-NEGATIVE", "Negative control");
    Matrix.run(Algo.SNAPPY, Surface.STREAM, report, Arrays.asList(java, badReader, badWriter));
    for (Cell c : report.cells()) {
      // The bad reader writes correctly, and the bad writer reads correctly
      boolean bad = c.writer.equals("bad-writer") || c.reader.equals("bad-reader");
      if (bad) {
        assertEquals(Outcome.FAIL, c.getOutcome(), c.toString());
      } else {
        assertEquals(Outcome.PASS, c.getOutcome(), c.toString());
      }
    }
    assertEquals(9, report.cells().size(), "cells: " + report.cells());
  }

  /** The offset of the byte the corrupting reader changes. */
  static final int OFFSET = 1000;

  /** The offset of the byte the corrupting writer changes, apart from the reader's. */
  static final int WRITER_OFFSET = 2000;

  /** The Java Snappy codec, except that its decompression stream changes one byte. */
  public static class CorruptingReaderCodec implements CompressionCodec, Configurable {
    private final SnappyCodec delegate = new SnappyCodec();

    @Override
    public Configuration getConf() {
      return delegate.getConf();
    }

    @Override
    public void setConf(Configuration conf) {
      delegate.setConf(conf);
    }

    @Override
    public CompressionOutputStream createOutputStream(OutputStream out) throws IOException {
      return delegate.createOutputStream(out);
    }

    @Override
    public CompressionOutputStream createOutputStream(OutputStream out, Compressor c)
      throws IOException {
      return delegate.createOutputStream(out, c);
    }

    @Override
    public Class<? extends Compressor> getCompressorType() {
      return delegate.getCompressorType();
    }

    @Override
    public Compressor createCompressor() {
      return delegate.createCompressor();
    }

    @Override
    public CompressionInputStream createInputStream(InputStream in) throws IOException {
      return corrupt(delegate.createInputStream(in));
    }

    @Override
    public CompressionInputStream createInputStream(InputStream in, Decompressor d)
      throws IOException {
      return corrupt(delegate.createInputStream(in, d));
    }

    @Override
    public Class<? extends Decompressor> getDecompressorType() {
      return delegate.getDecompressorType();
    }

    @Override
    public Decompressor createDecompressor() {
      return delegate.createDecompressor();
    }

    @Override
    public String getDefaultExtension() {
      return delegate.getDefaultExtension();
    }

    private static CompressionInputStream corrupt(CompressionInputStream inner) throws IOException {
      return new CompressionInputStream(inner) {
        private long position;

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
          int n = inner.read(b, off, len);
          if (n > 0 && position <= OFFSET && OFFSET < position + n) {
            b[off + (int) (OFFSET - position)] ^= 1;
          }
          position += Math.max(n, 0);
          return n;
        }

        @Override
        public int read() throws IOException {
          byte[] one = new byte[1];
          int n = read(one, 0, 1);
          return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public void resetState() throws IOException {
          inner.resetState();
        }
      };
    }
  }

  /** The Java Snappy codec, except that its compression stream changes one byte of input. */
  public static class CorruptingWriterCodec extends CorruptingReaderCodec {
    private final SnappyCodec delegate = new SnappyCodec();

    @Override
    public void setConf(Configuration conf) {
      super.setConf(conf);
      delegate.setConf(conf);
    }

    @Override
    public CompressionInputStream createInputStream(InputStream in, Decompressor d)
      throws IOException {
      return delegate.createInputStream(in, d);
    }

    @Override
    public CompressionInputStream createInputStream(InputStream in) throws IOException {
      return delegate.createInputStream(in);
    }

    @Override
    public CompressionOutputStream createOutputStream(OutputStream out, Compressor c)
      throws IOException {
      return corrupt(delegate.createOutputStream(out, c));
    }

    @Override
    public CompressionOutputStream createOutputStream(OutputStream out) throws IOException {
      return corrupt(delegate.createOutputStream(out));
    }

    private static CompressionOutputStream corrupt(CompressionOutputStream inner) {
      return new CompressionOutputStream(inner) {
        private long position;

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
          if (position <= WRITER_OFFSET && WRITER_OFFSET < position + len) {
            byte[] copy = Arrays.copyOfRange(b, off, off + len);
            copy[(int) (WRITER_OFFSET - position)] ^= 1;
            inner.write(copy, 0, len);
          } else {
            inner.write(b, off, len);
          }
          position += len;
        }

        @Override
        public void write(int b) throws IOException {
          write(new byte[] { (byte) b }, 0, 1);
        }

        @Override
        public void finish() throws IOException {
          inner.finish();
        }

        @Override
        public void resetState() throws IOException {
          inner.resetState();
        }
      };
    }
  }
}
