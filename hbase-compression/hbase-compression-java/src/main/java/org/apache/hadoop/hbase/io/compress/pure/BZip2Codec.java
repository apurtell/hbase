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
import java.io.OutputStream;
import org.apache.hadoop.conf.Configurable;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2HadoopStreams;
import org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.CBZip2InputStream;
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
 * leading "BZ", including streams that follow one another in the same input, as Hadoop does, and
 * streams supplied one at a time, as the WAL value compression reads them, one stream per value.
 * <p>
 * bzip2 is a stream format, so as with Hadoop's pure Java implementation the work is done by the
 * streams this codec creates. The compressor and decompressor this codec provides hold the working
 * memory of those streams, so a pooled compressor or decompressor lets one stream after another
 * reuse it. That memory is allocated when first needed and grows with the blocks compressed or
 * decompressed, up to what the block size requires: about ten times the block size to compress and
 * about four times the block size to decompress. The compressor and decompressor cannot compress or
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
    return new BZip2CompressionInputStream(in, new CBZip2InputStream());
  }

  /**
   * Creates a stream that reads bzip2 streams from the given input. If the given decompressor is
   * one of this codec's, the stream uses its working memory, so the decompressor must not be used
   * for another stream until this one is no longer read.
   */
  @Override
  public CompressionInputStream createInputStream(InputStream in, Decompressor d)
    throws IOException {
    CBZip2InputStream decoder =
      d instanceof BZip2Decompressor ? ((BZip2Decompressor) d).decoder() : new CBZip2InputStream();
    return new BZip2CompressionInputStream(in, decoder);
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
   * Several streams may follow one another in the input. When a stream ends and the input reports
   * its end, this reader reports end of input too, and when more input arrives later, as the WAL
   * reader supplies the next value, a later read continues with the stream that input starts. Each
   * stream's end is read with the stream's last byte, while the stream's own input is current.
   */
  @InterfaceAudience.Private
  public static class BZip2CompressionInputStream extends CompressionInputStream {

    private final HadoopInputStream input;
    private final byte[] oneByte = new byte[1];

    BZip2CompressionInputStream(InputStream in, CBZip2InputStream decoder) throws IOException {
      super(in);
      this.input = STREAMS.createInputStream(in, decoder);
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      try {
        return input.read(b, off, len);
      } catch (RuntimeException e) {
        if (
          e instanceof IndexOutOfBoundsException && (off < 0 || len < 0 || len > b.length - off)
        ) {
          throw e;
        }
        // The format checks in the decoder report malformed input with an IOException. Report
        // anything else the decoder raises the same way.
        throw new IOException("Malformed bzip2 input", e);
      }
    }

    @Override
    public int read() throws IOException {
      int n = read(oneByte, 0, 1);
      return n < 0 ? n : oneByte[0] & 0xFF;
    }

    @Override
    public int available() throws IOException {
      return input.available();
    }

    @Override
    public void resetState() throws IOException {
      input.resetState();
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
      // Required by the Compressor interface. There is no setting to reinitialize.
    }
  }

  /**
   * Holds the working memory of the codec's input streams, so a pooled decompressor lets one stream
   * after another reuse it. The codec's streams do the decompression.
   */
  @InterfaceAudience.Private
  public static class BZip2Decompressor implements Decompressor {

    private CBZip2InputStream decoder;

    public BZip2Decompressor() {
    }

    CBZip2InputStream decoder() {
      if (decoder == null) {
        decoder = new CBZip2InputStream();
      }
      return decoder;
    }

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
      // Nothing to do. Each stream starts the decoder afresh. The working memory is kept.
    }

    /** Releases the working memory. */
    @Override
    public void end() {
      decoder = null;
    }
  }
}
