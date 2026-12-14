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
package org.apache.hadoop.hbase.io.compress.zstd;

import com.github.luben.zstd.ZstdDecompressCtx;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.apache.hadoop.io.compress.BlockDecompressorStream;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Reads Zstandard data in either of the two formats Hadoop and HBase codecs write, detected from
 * its first four bytes, see {@link ZstdFormat}.
 * <p>
 * The format is detected by the first read, and again by the first read after
 * {@link #resetState()}. Data in the block format, the format this codec writes, is read by
 * Hadoop's block decompressor stream with the codec's decompressor and its dictionary, if one is
 * configured; the four bytes read for detection are given back to it as the first block length.
 * Data in the frame format is read by a zstd-jni streaming decompression context without a
 * dictionary: frames follow one another, skippable frames are skipped, and the data may end only at
 * the end of a frame; data that ends anywhere else, including after only part of a following frame,
 * fails the read with an EOFException. The context refuses frames whose window is larger than
 * 2^{@value ZstdFormat#MAX_WINDOW_LOG} bytes, the library's default limit, which the tests check.
 * <p>
 * The underlying stream may report its end and later supply more data, as the stream over one WAL
 * value at a time does; reading then continues where it stopped, in either format. A read before
 * any data has arrived returns -1 and leaves detection to the next read. The decompression context
 * holds native memory, which it frees when the data ends at the end of a frame, when it fails, when
 * the state is reset and when the stream is closed; a later read with more data starts a new one.
 * <p>
 * A read of the underlying stream that returns no data, neither data nor its end, is repeated, at
 * most {@value #MAX_EMPTY_READS} times in a row before the read fails. A call of the decompression
 * context that neither reads input nor writes output is also repeated at most that many times in a
 * row.
 */
@InterfaceAudience.Private
final class ZstdDecompressorStream extends CompressionInputStream {

  /** The most consecutive reads of the underlying stream that may return no data. */
  static final int MAX_EMPTY_READS = 16;

  private static final int HEADER_SIZE = 4;

  /** The size of the frame format input buffer. */
  static final int FRAME_INPUT_BUFFER = 1 << 16;

  /** The size of the frame format output buffer, the largest Zstandard block. */
  static final int FRAME_OUTPUT_BUFFER = 1 << 17;

  private final Decompressor decompressor;
  private final int bufferSize;
  private final ReplayInputStream source;
  private final byte[] header = new byte[HEADER_SIZE];
  private final byte[] oneByte = new byte[1];
  /** The block format reader, once the block format is detected. */
  private BlockDecompressorStream blocks;
  /** Whether the frame format was detected. */
  private boolean frameFormat;
  /** The frame format decompression context, while it is decoding. */
  private ZstdDecompressCtx frames;
  /** Input read for the frame format, which the context reads from position to limit. */
  private byte[] frameInput;
  private ByteBuffer frameIn;
  /** Output of the context not yet returned, from position to limit. */
  private ByteBuffer frameOut;
  /** Whether the input so far ends at the end of a frame. */
  private boolean frameDone = true;
  /** Whether the last call of the context filled the output buffer, so it may have more. */
  private boolean frameOutputPending;
  private boolean closed;

  /**
   * @param in           the compressed data
   * @param decompressor the codec's decompressor, which decompresses block format chunks
   * @param bufferSize   the codec's buffer size
   */
  ZstdDecompressorStream(InputStream in, Decompressor decompressor, int bufferSize)
    throws IOException {
    super(Objects.requireNonNull(in, "in"));
    this.decompressor = Objects.requireNonNull(decompressor, "decompressor");
    if (bufferSize <= 0) {
      throw new IllegalArgumentException("Illegal buffer size " + bufferSize);
    }
    this.bufferSize = bufferSize;
    this.source = new ReplayInputStream(in);
  }

  @Override
  public int read() throws IOException {
    int n = read(oneByte, 0, 1);
    return n <= 0 ? -1 : oneByte[0] & 0xFF;
  }

  @Override
  public int read(byte[] b, int off, int len) throws IOException {
    checkOpen();
    Objects.checkFromIndexSize(off, len, b.length);
    if (len == 0) {
      return 0;
    }
    if (blocks != null) {
      return blocks.read(b, off, len);
    }
    if (frameFormat) {
      return readFrames(b, off, len);
    }
    int n = source.readUpTo(header, 0, HEADER_SIZE);
    if (n == 0) {
      return -1;
    }
    source.replay(header, n);
    if (n == HEADER_SIZE && ZstdFormat.isFrameFormat(ZstdFormat.readIntBE(header, 0))) {
      frameFormat = true;
    } else {
      // The block format, as Hadoop's stream reads it from the first byte
      blocks = new BlockDecompressorStream(source, decompressor, bufferSize);
    }
    return read(b, off, len);
  }

  private int readFrames(byte[] b, int off, int len) throws IOException {
    if (frameIn == null) {
      frameInput = new byte[FRAME_INPUT_BUFFER];
      frameIn = ByteBuffer.allocateDirect(FRAME_INPUT_BUFFER);
      frameIn.limit(0);
      frameOut = ByteBuffer.allocateDirect(FRAME_OUTPUT_BUFFER);
      frameOut.limit(0);
    }
    int stalls = 0;
    while (true) {
      if (frameOut.hasRemaining()) {
        int n = Math.min(len, frameOut.remaining());
        frameOut.get(b, off, n);
        return n;
      }
      if (!frameIn.hasRemaining() && !frameOutputPending && !fillFrameInput()) {
        // The data ends; the decoder starts again if more arrives
        closeFrames();
        if (frameDone) {
          return -1;
        }
        frameDone = true;
        throw new EOFException("Zstandard stream ends inside a frame");
      }
      int inputBefore = frameIn.position();
      boolean done;
      try {
        if (frames == null) {
          frames = new ZstdDecompressCtx();
        }
        frameOut.clear();
        done = frames.decompressDirectByteBufferStream(frameOut, frameIn);
      } catch (RuntimeException e) {
        // zstd-jni reports malformed input with unchecked exceptions
        failFrames();
        throw new IOException("Malformed Zstandard stream", e);
      }
      frameOutputPending = !frameOut.hasRemaining();
      frameOut.flip();
      if (frameOut.hasRemaining() || frameIn.position() != inputBefore) {
        // Only a call that reads or writes says where a frame stands. A call after a frame ended
        // with a full output buffer, with nothing more to write, does neither, and reports that a
        // frame header is wanted next.
        frameDone = done;
        stalls = 0;
      } else if (++stalls >= MAX_EMPTY_READS) {
        failFrames();
        throw new IOException(
          "Zstandard decoding made no progress in " + MAX_EMPTY_READS + " consecutive calls");
      }
    }
  }

  /**
   * Reads more frame format input, when the input buffer is empty. Returns false at the end of the
   * data.
   */
  private boolean fillFrameInput() throws IOException {
    int n = source.read(frameInput, 0, frameInput.length);
    frameIn.clear();
    if (n < 0) {
      frameIn.limit(0);
      return false;
    }
    frameIn.put(frameInput, 0, n);
    frameIn.flip();
    return true;
  }

  /** Discards the frame format state after a failure, so that the stream can be reset. */
  private void failFrames() {
    closeFrames();
    frameIn.limit(0);
    frameOut.limit(0);
    frameDone = true;
    frameOutputPending = false;
  }

  private void closeFrames() {
    ZstdDecompressCtx ctx = frames;
    frames = null;
    if (ctx != null) {
      ctx.close();
    }
  }

  @Override
  public int available() throws IOException {
    checkOpen();
    if (blocks != null) {
      return blocks.available();
    }
    return frameOut != null ? frameOut.remaining() : 0;
  }

  @Override
  public void resetState() throws IOException {
    checkOpen();
    if (frameIn != null) {
      failFrames();
    }
    frameFormat = false;
    blocks = null;
    source.clearReplay();
    decompressor.reset();
  }

  @Override
  public void close() throws IOException {
    if (!closed) {
      closed = true;
      try {
        closeFrames();
      } finally {
        blocks = null;
        // Closes the underlying stream, and returns a decompressor the codec pool tracks
        super.close();
      }
    }
  }

  private void checkOpen() throws IOException {
    if (closed) {
      throw new IOException("Stream closed");
    }
  }

  /**
   * The underlying stream, after bytes given back to it, which it returns first. It repeats a read
   * that returns no data, at most {@link #MAX_EMPTY_READS} times in a row, and does not close the
   * underlying stream.
   */
  static final class ReplayInputStream extends InputStream {
    private final InputStream in;
    private final byte[] replay = new byte[HEADER_SIZE];
    private int replayPos;
    private int replayEnd;

    ReplayInputStream(InputStream in) {
      this.in = in;
    }

    /** Returns these bytes, at most four, before the underlying stream. */
    void replay(byte[] b, int n) {
      System.arraycopy(b, 0, replay, 0, n);
      replayPos = 0;
      replayEnd = n;
    }

    void clearReplay() {
      replayPos = 0;
      replayEnd = 0;
    }

    /** Reads up to n bytes, fewer only at the end of the data; returns the number read. */
    int readUpTo(byte[] b, int off, int n) throws IOException {
      int done = 0;
      while (done < n) {
        int r = read(b, off + done, n - done);
        if (r < 0) {
          break;
        }
        done += r;
      }
      return done;
    }

    @Override
    public int read() throws IOException {
      if (replayPos < replayEnd) {
        return replay[replayPos++] & 0xFF;
      }
      return in.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) {
        return 0;
      }
      if (replayPos < replayEnd) {
        int n = Math.min(len, replayEnd - replayPos);
        System.arraycopy(replay, replayPos, b, off, n);
        replayPos += n;
        return n;
      }
      for (int emptyReads = 0; emptyReads < MAX_EMPTY_READS; emptyReads++) {
        int r = in.read(b, off, len);
        if (r != 0) {
          return r;
        }
      }
      throw new IOException("The input stream returned no data in " + MAX_EMPTY_READS
        + " consecutive reads, neither data nor its end");
    }

    @Override
    public int available() throws IOException {
      return (replayEnd - replayPos) + in.available();
    }

    @Override
    public void close() {
      // The stream that owns the underlying stream closes it
    }
  }
}
