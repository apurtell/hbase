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
 * any data has arrived returns -1 and leaves detection to the next read.
 * <p>
 * The decompression context, which holds native memory, belongs to the codec's decompressor, which
 * the codec pool resets and which frees it on {@link Decompressor#end()}; the stream holds no
 * native memory of its own. The stream starts a new session on the context when it detects the
 * frame format, and again after a failure; data that ends at the end of a frame leaves the context
 * ready for the next frame. The stream reads the header of each frame as it passes, and tells the
 * decompressor the window the frame declares, which the decompressor's reset takes into account. A
 * read of frames after the decompressor freed the context, when it was reset or ended, fails with
 * an IOException, until {@link #resetState()}. A stream created without a decompressor ends its own
 * on close.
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
  /** Whether the stream created its decompressor, which it then ends on close. */
  private final boolean ownsDecompressor;
  private final int bufferSize;
  private final ReplayInputStream source;
  private final byte[] header = new byte[HEADER_SIZE];
  private final byte[] oneByte = new byte[1];
  /** The block format reader, once the block format is detected. */
  private BlockDecompressorStream blocks;
  /** Whether the frame format was detected. */
  private boolean frameFormat;
  /** The decompressor's frame format context, once the frame format is detected. */
  private ZstdDecompressCtx frames;
  /** The bytes decoded so far of the current frame. */
  private long frameBytes;
  /** Input read for the frame format, which the context reads from position to limit. */
  private byte[] frameInput;
  private ByteBuffer frameIn;
  /** Output of the context not yet returned, from position to limit. */
  private ByteBuffer frameOut;
  /** Whether the input so far ends at the end of a frame. */
  private boolean frameDone = true;
  /** Whether the last call of the context filled the output buffer, so it may have more. */
  private boolean frameOutputPending;
  /** The header of the frame that starts at the scan position, as far as it has been seen. */
  private final byte[] frameHeader = new byte[ZstdFormat.MAX_FRAME_HEADER];
  /** The bytes of the frame header seen so far, or -1 when no frame header is being read. */
  private int frameHeaderLength = -1;
  /** The bytes of a skippable frame still to pass before the next frame header. */
  private long frameSkip;
  /** The position in the frame format input of the next byte the header scan has not seen. */
  private int frameScan;
  private boolean closed;

  /**
   * @param in           the compressed data
   * @param decompressor the codec's decompressor, which decompresses block format chunks
   * @param bufferSize   the codec's buffer size
   * @param owns         whether the stream created the decompressor, and ends it on close
   */
  ZstdDecompressorStream(InputStream in, Decompressor decompressor, int bufferSize, boolean owns)
    throws IOException {
    super(Objects.requireNonNull(in, "in"));
    this.decompressor = Objects.requireNonNull(decompressor, "decompressor");
    this.ownsDecompressor = owns;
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
      if (!(decompressor instanceof ZstdDecompressor)) {
        throw new IOException(
          "Reading the Zstandard frame format needs the codec's decompressor, not "
            + decompressor.getClass().getName());
      }
      frames = ((ZstdDecompressor) decompressor).startFrames();
      frameBytes = 0;
      frameFormat = true;
      startFrameHeader(0);
    } else {
      // The block format, as Hadoop's stream reads it from the first byte
      blocks = new BlockDecompressorStream(source, decompressor, bufferSize);
    }
    return read(b, off, len);
  }

  private int readFrames(byte[] b, int off, int len) throws IOException {
    if (frames != ((ZstdDecompressor) decompressor).frameContext()) {
      // The decompressor freed the context this stream reads with, when it was reset or ended
      throw new IOException("The decompressor freed the Zstandard frame context of this stream;"
        + " the stream cannot read on until its state is reset");
    }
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
        // The data ends; decoding continues with the next frame if more arrives
        if (frameDone) {
          return -1;
        }
        failFrames();
        throw new EOFException("Zstandard stream ends inside a frame");
      }
      if (frameHeaderLength >= 0) {
        scanFrameHeader();
      }
      int inputBefore = frameIn.position();
      boolean done;
      try {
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
        frameBytes += frameOut.remaining();
        ((ZstdDecompressor) decompressor).frameDecoded(frameBytes);
        if (done) {
          frameBytes = 0;
          // The next frame, if there is one, starts where this one ended
          startFrameHeader(frameIn.position());
        }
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
    frameScan = 0;
    frameIn.clear();
    if (n < 0) {
      frameIn.limit(0);
      return false;
    }
    frameIn.put(frameInput, 0, n);
    frameIn.flip();
    return true;
  }

  /** Starts to read a frame header at the given position of the frame format input. */
  private void startFrameHeader(int position) {
    frameHeaderLength = 0;
    frameSkip = 0;
    frameScan = position;
  }

  /**
   * Reads the frame header that starts at the scan position, from the input the context has not yet
   * been given, as far as it is buffered. When a frame header is complete, tells the decompressor
   * the window it declares. A skippable frame is passed over, with its content, to the header of
   * the next frame. Data that is not a frame ends the scan, and the context fails on it.
   */
  private void scanFrameHeader() {
    int limit = frameIn.limit();
    while (frameHeaderLength >= 0) {
      if (frameSkip > 0) {
        if (frameScan >= limit) {
          return;
        }
        int n = (int) Math.min(frameSkip, limit - frameScan);
        frameScan += n;
        frameSkip -= n;
        continue;
      }
      int magic = frameHeaderLength < 4 ? 0 : ZstdFormat.readIntLE(frameHeader, 0);
      boolean skippable = frameHeaderLength >= 4 && ZstdFormat.isSkippableMagic(magic);
      int needed;
      if (frameHeaderLength < 4) {
        needed = 4;
      } else if (skippable) {
        needed = ZstdFormat.SKIPPABLE_HEADER;
      } else if (magic == ZstdFormat.FRAME_MAGIC) {
        needed = frameHeaderLength < 5 ? 5 : ZstdFormat.frameHeaderLength(frameHeader[4]);
      } else {
        frameHeaderLength = -1;
        return;
      }
      if (frameHeaderLength == needed) {
        if (skippable) {
          frameSkip = ZstdFormat.readIntLE(frameHeader, 4) & 0xFFFFFFFFL;
          frameHeaderLength = 0;
        } else {
          ((ZstdDecompressor) decompressor).frameWindow(ZstdFormat.frameWindow(frameHeader));
          frameHeaderLength = -1;
        }
        continue;
      }
      if (frameScan >= limit) {
        return;
      }
      int n = Math.min(needed - frameHeaderLength, limit - frameScan);
      System.arraycopy(frameInput, frameScan, frameHeader, frameHeaderLength, n);
      frameScan += n;
      frameHeaderLength += n;
    }
  }

  /**
   * Discards the frame format state after a failure or the end of the data inside a frame, and
   * starts a new session on the context, so that decoding can start again at a frame.
   */
  private void failFrames() {
    if (frames != null) {
      frames.reset();
    }
    frameBytes = 0;
    if (frameIn != null) {
      frameIn.limit(0);
      frameOut.limit(0);
    }
    frameDone = true;
    frameOutputPending = false;
    startFrameHeader(0);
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
    // The decompressor's reset starts a new session on the frame format context
    frames = null;
    failFrames();
    frameFormat = false;
    blocks = null;
    source.clearReplay();
    decompressor.reset();
  }

  @Override
  public void close() throws IOException {
    if (!closed) {
      closed = true;
      frames = null;
      blocks = null;
      try {
        // Closes the underlying stream, and returns a decompressor the codec pool tracks
        super.close();
      } finally {
        if (ownsDecompressor) {
          decompressor.end();
        }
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
