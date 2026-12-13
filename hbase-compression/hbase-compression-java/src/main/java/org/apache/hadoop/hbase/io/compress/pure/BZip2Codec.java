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

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2HadoopStreams;
import org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.CBZip2OutputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.hadoop.HadoopInputStream;
import org.apache.hadoop.hbase.io.compress.pure.lib.hadoop.HadoopOutputStream;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Hadoop bzip2 codec implemented in Java.
 * <p>
 * This is data format compatible with Hadoop's BZip2Codec, with either its native or its pure Java
 * implementation. It writes standard bzip2 streams, each starting with the "BZh" signature and
 * using the largest block size, 900 KB. Each {@link CompressionOutputStream#finish()} completes a
 * stream, and the next write starts another. It reads standard bzip2 streams, with or without the
 * leading "BZ", and streams written one after another as the WAL value compression writes and reads
 * them, one stream per value. See {@link BZip2CompressionInputStream}.
 * <p>
 * bzip2 is a stream format, so as with Hadoop's pure Java implementation the work is done by the
 * streams this codec creates. The compressor this codec provides holds the working memory of the
 * output streams, so a pooled compressor lets one stream after another reuse it. That memory is
 * allocated when first needed and grows with the blocks compressed, up to about ten times the block
 * size. The decompressor holds no state. The compressor and decompressor are there so the codec can
 * be pooled and used through the same code paths as other codecs, and they cannot compress or
 * decompress data on their own.
 */
@InterfaceAudience.Private
public class BZip2Codec implements Configurable, CompressionCodec {

  private static final BZip2HadoopStreams STREAMS = new BZip2HadoopStreams();

  private Configuration conf;

  public BZip2Codec() {
    conf = new Configuration();
  }

  @Override
  public Configuration getConf() {
    return conf;
  }

  @Override
  public void setConf(Configuration conf) {
    this.conf = conf;
  }

  @Override
  public Compressor createCompressor() {
    return new BZip2Compressor();
  }

  @Override
  public Decompressor createDecompressor() {
    return new BZip2Decompressor();
  }

  @Override
  public CompressionInputStream createInputStream(InputStream in) throws IOException {
    return createInputStream(in, createDecompressor());
  }

  @Override
  public CompressionInputStream createInputStream(InputStream in, Decompressor d)
    throws IOException {
    return new BZip2CompressionInputStream(in);
  }

  @Override
  public CompressionOutputStream createOutputStream(OutputStream out) throws IOException {
    return new BZip2CompressionOutputStream(out, new CBZip2OutputStream());
  }

  /**
   * Creates a stream that writes bzip2 streams to the given output. If the given compressor is one
   * of this codec's, the stream uses its working memory, so the compressor must not be used for
   * another stream until this one is no longer written.
   */
  @Override
  public CompressionOutputStream createOutputStream(OutputStream out, Compressor c)
    throws IOException {
    CBZip2OutputStream encoder =
      c instanceof BZip2Compressor ? ((BZip2Compressor) c).encoder() : new CBZip2OutputStream();
    return new BZip2CompressionOutputStream(out, encoder);
  }

  @Override
  public Class<? extends Compressor> getCompressorType() {
    return BZip2Compressor.class;
  }

  @Override
  public Class<? extends Decompressor> getDecompressorType() {
    return BZip2Decompressor.class;
  }

  @Override
  public String getDefaultExtension() {
    return STREAMS.getDefaultFileExtension();
  }

  /**
   * Writes bzip2 streams. Data written after a {@link #finish()} starts a new stream.
   */
  @InterfaceAudience.Private
  public static class BZip2CompressionOutputStream extends CompressionOutputStream {

    private static final byte[] EMPTY = new byte[0];
    private static final int BLOCK_SIZE = 9;

    private final HadoopOutputStream output;
    // Whether data has been written to a stream that is not finished yet
    private boolean streamOpen;

    BZip2CompressionOutputStream(OutputStream out, CBZip2OutputStream encoder) throws IOException {
      super(out);
      this.output = STREAMS.createOutputStream(out, encoder, BLOCK_SIZE);
    }

    @Override
    public void write(int b) throws IOException {
      output.write(b);
      streamOpen = true;
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      output.write(b, off, len);
      streamOpen = true;
    }

    /**
     * Completes the current stream. If nothing was written since the last finish, writes an empty
     * stream, as Hadoop's BZip2Codec does, so each finish produces a complete stream.
     */
    @Override
    public void finish() throws IOException {
      if (!streamOpen) {
        // Starts a stream without writing data to it
        output.write(EMPTY, 0, 0);
      }
      output.finish();
      streamOpen = false;
    }

    @Override
    public void resetState() throws IOException {
      // Nothing to do. finish() completed the last stream and the next write starts a new one.
    }

    @Override
    public void flush() throws IOException {
      output.flush();
    }

    /**
     * Completes the current stream, or writes an empty stream if no stream was ever written, and
     * closes the underlying stream.
     */
    @Override
    public void close() throws IOException {
      output.close();
    }
  }

  /**
   * Reads bzip2 streams.
   * <p>
   * Several streams may follow one another, as the WAL value compression writes them, one stream
   * per value. When a stream ends this reader returns end of input while the underlying input has
   * nothing more to give, and when more input arrives, as the WAL reader supplies the next value,
   * it starts a new stream. The end of each stream is confirmed while the stream's own input is
   * still current: after each read from the decoder, one more byte is read ahead, which at the end
   * of a stream returns end of input. A stream that is followed by more data within the same
   * underlying input, without the input first reporting its end, is not read by this reader, and
   * fails with an IOException rather than being read in part.
   */
  @InterfaceAudience.Private
  public static class BZip2CompressionInputStream extends CompressionInputStream {

    private final PeekableInputStream raw;
    private final HadoopInputStream input;
    private final byte[] oneByte = new byte[1];
    // A byte read ahead from the current stream, or -1 if there is none
    private int lookahead = -1;
    // Whether the current stream has ended
    private boolean streamEnded;

    BZip2CompressionInputStream(InputStream in) throws IOException {
      this(new PeekableInputStream(in));
    }

    private BZip2CompressionInputStream(PeekableInputStream raw) throws IOException {
      super(raw);
      this.raw = raw;
      this.input = STREAMS.createInputStream(raw);
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (off < 0 || len < 0 || len > b.length - off) {
        throw new IndexOutOfBoundsException();
      }
      if (len == 0) {
        return 0;
      }
      int n = 0;
      if (lookahead >= 0) {
        b[off] = (byte) lookahead;
        lookahead = -1;
        n = 1;
      } else if (streamEnded) {
        if (raw.peek() < 0) {
          return -1;
        }
        // More input has arrived. It starts a new stream.
        input.resetState();
        streamEnded = false;
      }
      if (n < len) {
        int r = readDecoder(b, off + n, len - n);
        if (r < 0) {
          streamEnded = true;
          return n > 0 ? n : -1;
        }
        n += r;
      }
      // Always read one byte ahead of what is returned. At the end of the stream this returns end
      // of input now, while the stream's own input is current, so the next read can start a new
      // stream.
      int next = readDecoder(oneByte, 0, 1);
      if (next < 0) {
        streamEnded = true;
      } else {
        lookahead = oneByte[0] & 0xFF;
      }
      return n;
    }

    private int readDecoder(byte[] b, int off, int len) throws IOException {
      try {
        int n;
        do {
          // A value less than -1 marks the end of a bzip2 block where no data was returned. Read
          // again, which moves to the next block or reports the end of the stream.
          n = input.read(b, off, len);
        } while (n < -1);
        return n;
      } catch (RuntimeException e) {
        // The format checks in the decoder report most malformed input with an IOException. Report
        // the rest the same way.
        throw new IOException("Malformed bzip2 input", e);
      }
    }

    @Override
    public int read() throws IOException {
      byte[] b = new byte[1];
      int n = read(b, 0, 1);
      return n < 0 ? n : b[0] & 0xFF;
    }

    @Override
    public int available() throws IOException {
      return lookahead >= 0 ? 1 : 0;
    }

    @Override
    public void resetState() throws IOException {
      input.resetState();
      lookahead = -1;
      streamEnded = false;
    }

    @Override
    public void close() throws IOException {
      try {
        input.close();
      } finally {
        super.close();
      }
    }
  }

  /**
   * An input stream that can look at its next byte without consuming it.
   */
  private static final class PeekableInputStream extends FilterInputStream {

    private int peeked = -2;

    PeekableInputStream(InputStream in) {
      super(in);
    }

    /** Returns the next byte without consuming it, or -1 at the end of input. */
    int peek() throws IOException {
      if (peeked == -2) {
        peeked = in.read();
      }
      return peeked;
    }

    @Override
    public int read() throws IOException {
      if (peeked != -2) {
        int b = peeked;
        peeked = -2;
        return b;
      }
      return in.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) {
        return 0;
      }
      if (peeked != -2) {
        int first = peeked;
        peeked = -2;
        if (first < 0) {
          return -1;
        }
        b[off] = (byte) first;
        return 1;
      }
      return in.read(b, off, len);
    }

    @Override
    public long skip(long n) throws IOException {
      if (n <= 0) {
        return 0;
      }
      if (peeked != -2) {
        int first = peeked;
        peeked = -2;
        return first < 0 ? 0 : 1;
      }
      return in.skip(n);
    }

    @Override
    public int available() throws IOException {
      return (peeked >= 0 ? 1 : 0) + in.available();
    }

    @Override
    public boolean markSupported() {
      return false;
    }

    @Override
    public synchronized void mark(int readlimit) {
    }

    @Override
    public synchronized void reset() throws IOException {
      throw new IOException("mark/reset not supported");
    }
  }

  /**
   * Holds the working memory of the codec's output streams, so a pooled compressor lets one stream
   * after another reuse it. The codec's streams do the compression.
   */
  @InterfaceAudience.Private
  public static class BZip2Compressor implements Compressor {

    private CBZip2OutputStream encoder;

    CBZip2OutputStream encoder() {
      if (encoder == null) {
        encoder = new CBZip2OutputStream();
      }
      return encoder;
    }

    @Override
    public void setInput(byte[] b, int off, int len) {
      throw new UnsupportedOperationException(
        "bzip2 compression is done by the codec's output stream");
    }

    @Override
    public boolean needsInput() {
      return false;
    }

    @Override
    public void setDictionary(byte[] b, int off, int len) {
      throw new UnsupportedOperationException("setDictionary is not supported");
    }

    @Override
    public long getBytesRead() {
      return 0;
    }

    @Override
    public long getBytesWritten() {
      return 0;
    }

    @Override
    public void finish() {
    }

    @Override
    public boolean finished() {
      return false;
    }

    @Override
    public int compress(byte[] b, int off, int len) throws IOException {
      throw new UnsupportedOperationException(
        "bzip2 compression is done by the codec's output stream");
    }

    @Override
    public void reset() {
      // Nothing to do. Each stream starts the encoder afresh. The working memory is kept.
    }

    /** Releases the working memory. */
    @Override
    public void end() {
      encoder = null;
    }

    @Override
    public void reinit(Configuration conf) {
      // Required by the Compressor interface. There is no state to reinitialize.
    }
  }

  /**
   * A placeholder that lets the codec be pooled. The codec's streams do the decompression.
   */
  @InterfaceAudience.Private
  public static class BZip2Decompressor implements Decompressor {

    @Override
    public void setInput(byte[] b, int off, int len) {
      throw new UnsupportedOperationException(
        "bzip2 decompression is done by the codec's input stream");
    }

    @Override
    public boolean needsInput() {
      return false;
    }

    @Override
    public void setDictionary(byte[] b, int off, int len) {
      throw new UnsupportedOperationException("setDictionary is not supported");
    }

    @Override
    public boolean needsDictionary() {
      return false;
    }

    @Override
    public boolean finished() {
      return false;
    }

    @Override
    public int decompress(byte[] b, int off, int len) throws IOException {
      throw new UnsupportedOperationException(
        "bzip2 decompression is done by the codec's input stream");
    }

    @Override
    public int getRemaining() {
      return 0;
    }

    @Override
    public void reset() {
    }

    @Override
    public void end() {
    }
  }
}
