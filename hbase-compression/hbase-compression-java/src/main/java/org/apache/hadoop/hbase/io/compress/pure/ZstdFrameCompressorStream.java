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
 * Writes a plain Zstandard stream, the frame format of {@link ZstdFormat}, as Hadoop's native
 * ZStandardCodec writes it and any Zstandard decoder reads it: Zstandard frames one after another,
 * with no other framing.
 * <p>
 * Each frame holds the data written since the previous frame and is compressed in one call to the
 * codec's compressor, which keeps its working memory from frame to frame. A frame is written when
 * the stream is finished, as HBase finishes it for every HFile block and every WAL value, and
 * whenever the data written since the previous frame reaches the frame size, the codec's buffer
 * size, so that memory stays bounded however much is written. Hadoop's codec instead writes one
 * frame from the start of the stream to its finish; a sequence of frames is equally a Zstandard
 * stream, which Hadoop's decompressor stream reads, as it reads concatenated streams of every
 * codec. Finishing a stream with no data written since the last frame writes nothing, except that a
 * stream finished without any frame gets an empty frame, as Hadoop's codec writes one.
 * <p>
 * As with Hadoop's compressor streams: after {@link #finish()} nothing more may be written until
 * {@link #resetState()}, which discards data not yet written in a frame and starts the stream again
 * as if new; and {@link #flush()} only flushes the underlying stream, so HBase finishes the stream
 * to complete a frame.
 */
@InterfaceAudience.Private
final class ZstdFrameCompressorStream extends CompressionOutputStream {

  /**
   * An empty Zstandard frame: magic number; frame header descriptor 0x20 (single segment, one byte
   * content size, no checksum, no dictionary); content size 0; and a last raw block of size 0. The
   * reference compressor writes this frame for empty input.
   */
  static final byte[] EMPTY_FRAME =
    { 0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x20, 0x00, 0x01, 0x00, 0x00 };

  private static final byte[] NO_BUFFER = new byte[0];

  private final Compressor compressor;
  private final int frameSize;
  private final byte[] oneByte = new byte[1];
  private byte[] buffer = NO_BUFFER;
  /** Data given to the compressor since the last frame. */
  private int pending;
  /** Whether a frame was written since the stream started or was reset. */
  private boolean frameWritten;
  /** Whether the stream was finished since it started or was reset. */
  private boolean finished;
  private boolean closed;

  /**
   * @param out        the underlying stream
   * @param compressor the codec's compressor, which writes one Zstandard frame each time it is
   *                   finished
   * @param frameSize  the most data each frame holds
   */
  ZstdFrameCompressorStream(OutputStream out, Compressor compressor, int frameSize) {
    super(Objects.requireNonNull(out, "out"));
    this.compressor = Objects.requireNonNull(compressor, "compressor");
    if (frameSize <= 0) {
      throw new IllegalArgumentException("Illegal frame size " + frameSize);
    }
    this.frameSize = frameSize;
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
      int n = Math.min(len, frameSize - pending);
      compressor.setInput(b, off, n);
      pending += n;
      off += n;
      len -= n;
      if (pending == frameSize) {
        writeFrame();
      }
    }
  }

  /** Compresses the data given since the last frame into a frame and writes it. */
  private void writeFrame() throws IOException {
    compressor.finish();
    int needed = compressor instanceof HadoopCompressor
      ? ((HadoopCompressor<?>) compressor).maxCompressedLength(pending)
      : pending + CompressionUtil.compressionOverhead(pending);
    if (buffer.length < needed) {
      // The compressor writes directly into a buffer of at least this size
      buffer = new byte[CompressionUtil.roundInt2(needed)];
    }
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
    if (pending > 0) {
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
