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

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdStreamDecoder;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Reads Zstandard data in either format of {@link ZstdFormat}, detected from its first four bytes.
 * <p>
 * The format is detected by the first read, and again by the first read after
 * {@link #resetState()}. Data in the block format is read by Hadoop's block decompressor stream,
 * with the codec's decompressor, exactly as before this codec read both formats; the four bytes
 * read for detection are given back to it. Data in the frame format is read by a streaming
 * Zstandard decoder, kept by the codec's decompressor so that its working memory is reused by the
 * next stream that decompressor serves: frames follow one another, skippable frames are skipped,
 * and the data may end only at the end of a frame, as with Hadoop's native codec.
 * <p>
 * The underlying stream may report its end and later supply more data, as the stream over one WAL
 * value at a time does; reading then continues where it stopped, in either format. A read before
 * any data has arrived returns -1 and leaves detection to the next read.
 */
@InterfaceAudience.Private
final class ZstdDecompressorStream extends CompressionInputStream {

  private static final int HEADER_SIZE = 4;

  private final Decompressor decompressor;
  private final int bufferSize;
  private final byte[] header = new byte[HEADER_SIZE];
  private final byte[] oneByte = new byte[1];
  /** The stream reading the block format, once detected. */
  private CompressionInputStream blockStream;
  /** The decoder reading the frame format, once detected. */
  private ZstdStreamDecoder frameDecoder;
  private boolean closed;

  /**
   * @param in           the compressed data
   * @param decompressor the codec's decompressor, which decompresses block format chunks and keeps
   *                     the frame format decoder
   * @param bufferSize   the codec's buffer size
   */
  ZstdDecompressorStream(InputStream in, Decompressor decompressor, int bufferSize)
    throws IOException {
    super(Objects.requireNonNull(in, "in"));
    this.decompressor = Objects.requireNonNull(decompressor, "decompressor");
    this.bufferSize = bufferSize;
  }

  @Override
  public int read() throws IOException {
    int n = read(oneByte, 0, 1);
    return n <= 0 ? -1 : oneByte[0] & 0xFF;
  }

  @Override
  public int read(byte[] b, int off, int len) throws IOException {
    checkOpen();
    Objects.requireNonNull(b, "b");
    if (off < 0 || len < 0 || len > b.length - off) {
      throw new IndexOutOfBoundsException();
    }
    if (len == 0) {
      return 0;
    }
    if (blockStream != null) {
      return blockStream.read(b, off, len);
    }
    if (frameDecoder != null) {
      return frameDecoder.read(in, b, off, len);
    }
    if (!detect()) {
      return -1;
    }
    return read(b, off, len);
  }

  /**
   * Reads the first four bytes and sets up the reader for their format. Returns false if the data
   * has not started yet.
   */
  private boolean detect() throws IOException {
    int n = 0;
    while (n < HEADER_SIZE) {
      int r = in.read(header, n, HEADER_SIZE - n);
      if (r < 0) {
        break;
      }
      n += r;
    }
    if (n == 0) {
      return false;
    }
    if (n < HEADER_SIZE) {
      throw new EOFException(
        "Compressed data ends after " + n + " bytes, too short for either" + " Zstandard format");
    }
    int first = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16) | ((header[2] & 0xFF) << 8)
      | (header[3] & 0xFF);
    if (ZstdFormat.isFrameFormat(first)) {
      frameDecoder = frameDecoder();
      frameDecoder.reset();
      frameDecoder.prepend(header, 0, HEADER_SIZE);
    } else {
      // A block length; see ZstdFormat for why the frame magic numbers are never one
      if (!ZstdFormat.isValidBlockLength(first)) {
        throw new IOException("Compressed data starts with neither a Zstandard frame nor a valid"
          + " block length: 0x" + Integer.toHexString(first));
      }
      blockStream = BlockDecompressorStreams.create(new PrefixedInputStream(header, in),
        decompressor, bufferSize);
    }
    return true;
  }

  /** The frame decoder kept by the codec's decompressor, or a new one for another decompressor. */
  private ZstdStreamDecoder frameDecoder() {
    if (decompressor instanceof ZstdCodec.HadoopZstdDecompressor) {
      return ((ZstdCodec.HadoopZstdDecompressor) decompressor).getStreamDecoder();
    }
    return ZstdCodec.newStreamDecoder(bufferSize);
  }

  @Override
  public int available() throws IOException {
    checkOpen();
    if (blockStream != null) {
      return blockStream.available();
    }
    if (frameDecoder != null) {
      return frameDecoder.available();
    }
    return 0;
  }

  /**
   * Prepares for data that starts again, in either format. Input read ahead by the frame decoder is
   * discarded, as Hadoop's decompressor streams discard what their decompressor holds.
   */
  @Override
  public void resetState() throws IOException {
    checkOpen();
    blockStream = null;
    frameDecoder = null;
    decompressor.reset();
  }

  @Override
  public void close() throws IOException {
    if (!closed) {
      closed = true;
      blockStream = null;
      frameDecoder = null;
      // Closes the underlying stream, and returns a decompressor the codec pool tracks
      super.close();
    }
  }

  private void checkOpen() throws IOException {
    if (closed) {
      throw new IOException("Stream closed");
    }
  }

  /** Gives back the bytes read for detection, then reads the underlying stream. */
  private static final class PrefixedInputStream extends InputStream {
    private final byte[] prefix;
    private final InputStream in;
    private int pos;

    PrefixedInputStream(byte[] prefix, InputStream in) {
      this.prefix = prefix;
      this.in = in;
    }

    @Override
    public int read() throws IOException {
      if (pos < prefix.length) {
        return prefix[pos++] & 0xFF;
      }
      return in.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (pos < prefix.length) {
        int n = Math.min(len, prefix.length - pos);
        System.arraycopy(prefix, pos, b, off, n);
        pos += n;
        return n;
      }
      return in.read(b, off, len);
    }

    @Override
    public int available() throws IOException {
      return prefix.length - pos + in.available();
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }
}
