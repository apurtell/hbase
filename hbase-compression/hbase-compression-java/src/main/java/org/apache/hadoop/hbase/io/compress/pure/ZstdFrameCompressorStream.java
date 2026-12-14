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
import java.io.OutputStream;
import java.util.Objects;
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Writes a plain Zstandard stream, the frame format of {@link ZstdFormat}, which any Zstandard
 * decoder reads.
 * <p>
 * Each finish of the stream, as HBase finishes it for every HFile block and every WAL value, writes
 * exactly one frame holding the data written since the stream started or was reset. The stream
 * holds at most the frame size of data, the codec's buffer size:
 * <ul>
 * <li>When the data fits, it is compressed in one call to the codec's compressor into a frame that
 * records its content size in a four byte field.</li>
 * <li>When there is more, the frame is written in chunks of the frame size, each compressed when
 * the next byte arrives, and its header records no content size. Matches are found within each
 * chunk. The frame follows a skippable frame of 128 zero bytes, {@link #CHUNKED_FRAME_PREFIX},
 * which readers of the frame format skip.</li>
 * <li>When there is no data, the frame is the empty frame.</li>
 * </ul>
 * The compressor keeps its working memory from frame to frame.
 * <p>
 * After {@link #finish()} nothing more may be written until {@link #resetState()}, which discards
 * data not yet written and starts the stream again as if new. {@link #flush()} only flushes the
 * underlying stream, so HBase finishes the stream to complete a frame.
 */
@InterfaceAudience.Private
final class ZstdFrameCompressorStream extends CompressionOutputStream {

  /**
   * An empty Zstandard frame: magic number; frame header descriptor 0x20 (single segment, one byte
   * content size, no checksum, no dictionary); content size 0; and a last raw block of size 0. The
   * reference compressor writes this frame for empty input.
   */
  private static final byte[] EMPTY_FRAME =
    { 0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x20, 0x00, 0x01, 0x00, 0x00 };

  /**
   * The skippable frame written ahead of every frame written in chunks: skippable magic number
   * 0x184D2A50 and a content length of 128, both little endian, and 128 zero bytes, 136 bytes in
   * all. Readers of the frame format skip it. Its first eight bytes are not a valid start of the
   * block stream framing: read as that framing, they are a block length of 0x502A4D18 and a chunk
   * length of -2^31, which no chunk has.
   */
  private static final byte[] CHUNKED_FRAME_PREFIX = newChunkedFramePrefix();

  private static final byte[] NO_BUFFER = new byte[0];

  private static byte[] newChunkedFramePrefix() {
    byte[] b = new byte[8 + 128];
    b[0] = 0x50;
    b[1] = 0x2A;
    b[2] = 0x4D;
    b[3] = 0x18;
    b[4] = (byte) 0x80;
    return b;
  }

  private final Compressor compressor;
  /** The compressor, when it writes frames in chunks */
  private final ZstdCodec.HadoopZstdCompressor chunked;
  private final int frameSize;
  private final byte[] oneByte = new byte[1];
  private byte[] buffer = NO_BUFFER;
  /** Data given to the compressor since the last frame or chunk. */
  private int pending;
  /** Whether a frame was written since the stream started or was reset. */
  private boolean frameWritten;
  /** Whether the stream was finished since it started or was reset. */
  private boolean finished;
  private boolean closed;

  /**
   * @param out        the underlying stream
   * @param compressor the codec's compressor
   * @param frameSize  the most data held before it is compressed
   */
  ZstdFrameCompressorStream(OutputStream out, Compressor compressor, int frameSize) {
    super(Objects.requireNonNull(out, "out"));
    this.compressor = Objects.requireNonNull(compressor, "compressor");
    if (frameSize <= 0) {
      throw new IllegalArgumentException("Illegal frame size " + frameSize);
    }
    this.frameSize = frameSize;
    this.chunked = compressor instanceof ZstdCodec.HadoopZstdCompressor
      ? (ZstdCodec.HadoopZstdCompressor) compressor
      : null;
  }

  /** A copy of the empty frame. */
  static byte[] emptyFrame() {
    return EMPTY_FRAME.clone();
  }

  /** A copy of the skippable frame written ahead of every frame written in chunks. */
  static byte[] chunkedFramePrefix() {
    return CHUNKED_FRAME_PREFIX.clone();
  }

  @Override
  public void write(int b) throws IOException {
    oneByte[0] = (byte) b;
    write(oneByte, 0, 1);
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    checkOpen();
    if (finished) {
      throw new IOException("write beyond end of stream");
    }
    Objects.requireNonNull(b, "b");
    if (off < 0 || len < 0 || len > b.length - off) {
      throw new IndexOutOfBoundsException();
    }
    while (len > 0) {
      if (pending == frameSize) {
        // More data follows a full buffer
        if (chunked != null) {
          writeChunk(false);
        } else {
          writeFrame();
        }
      }
      int n = Math.min(len, frameSize - pending);
      compressor.setInput(b, off, n);
      pending += n;
      off += n;
      len -= n;
    }
  }

  /** Grows the output buffer, if needed, to hold the compressed size of the pending data. */
  private void ensureBuffer(int size) {
    int needed = compressor instanceof HadoopCompressor
      ? ((HadoopCompressor<?>) compressor).maxCompressedLength(size)
      : size + CompressionUtil.compressionOverhead(size);
    if (buffer.length < needed) {
      buffer = new byte[CompressionUtil.roundInt2(needed)];
    }
  }

  /** Compresses the pending data as the next chunk of a frame written in chunks. */
  private void writeChunk(boolean lastChunk) throws IOException {
    if (!chunked.isFrameOpen()) {
      out.write(CHUNKED_FRAME_PREFIX);
    }
    ensureBuffer(frameSize);
    int n = chunked.compressChunk(buffer, 0, buffer.length, frameSize, lastChunk);
    out.write(buffer, 0, n);
    pending = 0;
    if (lastChunk) {
      compressor.reset();
      frameWritten = true;
    }
  }

  /** Compresses the pending data into a frame and writes it. */
  private void writeFrame() throws IOException {
    compressor.finish();
    ensureBuffer(pending);
    while (!compressor.finished()) {
      int n = compressor.compress(buffer, 0, buffer.length);
      if (n > 0) {
        out.write(buffer, 0, n);
      }
    }
    compressor.reset();
    pending = 0;
    frameWritten = true;
  }

  @Override
  public void finish() throws IOException {
    checkOpen();
    if (finished) {
      return;
    }
    if (chunked != null && chunked.isFrameOpen()) {
      writeChunk(true);
    } else if (pending > 0) {
      writeFrame();
    } else if (!frameWritten) {
      out.write(EMPTY_FRAME);
      frameWritten = true;
    }
    finished = true;
  }

  @Override
  public void resetState() throws IOException {
    checkOpen();
    compressor.reset();
    pending = 0;
    frameWritten = false;
    finished = false;
  }

  @Override
  public void close() throws IOException {
    if (!closed) {
      try {
        // Finishes, closes the underlying stream, and returns a compressor the codec pool tracks
        super.close();
      } finally {
        closed = true;
        buffer = NO_BUFFER;
      }
    }
  }

  private void checkOpen() throws IOException {
    if (closed) {
      throw new IOException("Stream closed");
    }
  }
}
