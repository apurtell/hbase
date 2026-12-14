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
import java.util.Arrays;
import java.util.Objects;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdStreamDecoder;
import org.apache.hadoop.io.compress.CompressionInputStream;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Reads Zstandard data in either format of {@link ZstdFormat}, detected from its first four bytes.
 * <p>
 * The format is detected by the first read, and again by the first read after
 * {@link #resetState()}. Data in the frame format is read by a streaming Zstandard decoder, kept by
 * the codec's decompressor so that its working memory is reused by the next stream that
 * decompressor serves: frames follow one another, skippable frames are skipped, and the data may
 * end only at the end of a frame, as with Hadoop's native codec.
 * <p>
 * Data in the block format is read here, with the codec's decompressor, exactly as Hadoop's block
 * decompressor stream reads it, which is how this codec read it before it read both formats: the
 * same calls to the decompressor, the same handling of a block of length zero and of the end of the
 * data, and the same buffer, which starts small and grows to the largest chunk. The four bytes read
 * for detection are the first block length. Reading the block format here rather than through
 * Hadoop's stream keeps the cost per block as it was, which matters for WAL values, many small
 * blocks read through one long-lived stream. It also checks every length it reads: a block length
 * must be less than {@link ZstdFormat#MAX_BLOCK_LENGTH}, so that frame format data met after block
 * format data in one stream fails rather than being read as an impossible block, and a chunk length
 * must be at least zero and at most {@link #MAX_CHUNK_LENGTH}, so that a corrupt length cannot make
 * the stream allocate more than a valid chunk needs.
 * <p>
 * The underlying stream may report its end and later supply more data, as the stream over one WAL
 * value at a time does; reading then continues where it stopped, in either format. A read before
 * any data has arrived returns -1 and leaves detection to the next read.
 */
@InterfaceAudience.Private
final class ZstdDecompressorStream extends CompressionInputStream {

  /**
   * The largest compressed chunk length accepted in the block format, 2^29 + 2^22. A chunk holds
   * one Zstandard frame of at most one block of data, less than
   * {@link ZstdFormat#MAX_BLOCK_LENGTH}, and Zstandard output for n bytes is at most about n + n /
   * 256 + 128 KiB (the reference library's ZSTD_compressBound), so every valid chunk is below this.
   */
  static final int MAX_CHUNK_LENGTH =
    ZstdFormat.MAX_BLOCK_LENGTH + (ZstdFormat.MAX_BLOCK_LENGTH >>> 7);

  private static final int HEADER_SIZE = 4;

  private final Decompressor decompressor;
  private final int bufferSize;
  /**
   * The largest compressed chunk the codec's buffer size gives, by the reference library's bound,
   * to which the chunk buffer grows at once.
   */
  private final long chunkLimit;
  private final byte[] header = new byte[HEADER_SIZE];
  private final byte[] oneByte = new byte[1];
  /** Whether the data was detected as the block format. */
  private boolean blockFormat;
  /** The decoder reading the frame format, once detected. */
  private ZstdStreamDecoder frameDecoder;
  /** Block format: the compressed chunk buffer, allocated with the first chunk. */
  private byte[] buffer;
  /** Block format: whether {@link #firstLength} holds the first block length, not yet started. */
  private boolean hasFirstLength;
  /** Block format: the first block length, read by detection. */
  private int firstLength;
  /** Block format: the uncompressed length of the current block. */
  private int originalBlockSize;
  /** Block format: the data decompressed from the current block so far. */
  private int noUncompressedBytes;
  /** Block format: whether the end of the data was seen, as Hadoop's stream reports it. */
  private boolean eof;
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
    if (bufferSize <= 0) {
      throw new IllegalArgumentException("Illegal buffer size " + bufferSize);
    }
    this.bufferSize = bufferSize;
    this.chunkLimit = (long) bufferSize + (bufferSize >>> 8) + (128 << 10);
  }

  @Override
  public int read() throws IOException {
    int n = read(oneByte, 0, 1);
    return n <= 0 ? -1 : oneByte[0] & 0xFF;
  }

  @Override
  public int read(byte[] b, int off, int len) throws IOException {
    checkOpen();
    if ((off | len | (off + len) | (b.length - (off + len))) < 0) {
      throw new IndexOutOfBoundsException();
    }
    if (len == 0) {
      return 0;
    }
    if (blockFormat) {
      return readBlocks(b, off, len);
    }
    if (frameDecoder != null) {
      return frameDecoder.read(in, b, off, len);
    }
    return detect() ? read(b, off, len) : -1;
  }

  /**
   * Reads the first four bytes and chooses the format. Returns false if the data is empty, so far.
   */
  private boolean detect() throws IOException {
    int n = 0;
    int emptyReads = 0;
    while (n < HEADER_SIZE) {
      int r = in.read(header, n, HEADER_SIZE - n);
      if (r < 0) {
        break;
      }
      if (r == 0) {
        ZstdStreamDecoder.checkEmptyReads(++emptyReads);
        continue;
      }
      emptyReads = 0;
      n += r;
    }
    if (n == 0) {
      return false;
    }
    if (n < HEADER_SIZE) {
      throw new EOFException(
        "Compressed data ends after " + n + " bytes, too short for either Zstandard format");
    }
    int first = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16) | ((header[2] & 0xFF) << 8)
      | (header[3] & 0xFF);
    if (ZstdFormat.isFrameFormat(first)) {
      frameDecoder = frameDecoder();
      frameDecoder.reset();
      frameDecoder.prepend(header, 0, HEADER_SIZE);
    } else {
      // The first block length; see ZstdFormat for why the frame magic numbers are never one.
      // The block logic starts it, as if it had read it.
      blockFormat = true;
      firstLength = first;
      hasFirstLength = true;
      originalBlockSize = 0;
      noUncompressedBytes = 0;
    }
    return true;
  }

  private ZstdStreamDecoder frameDecoder() {
    if (decompressor instanceof ZstdCodec.HadoopZstdDecompressor) {
      return ((ZstdCodec.HadoopZstdDecompressor) decompressor).getStreamDecoder();
    }
    return ZstdCodec.newStreamDecoder();
  }

  /**
   * Starts a block of the given uncompressed length, as Hadoop's block decompressor stream does.
   */
  private void startBlock(int length) throws IOException {
    if (!ZstdFormat.isValidBlockLength(length)) {
      throw new IOException("Invalid Zstandard block length 0x" + Integer.toHexString(length)
        + ": neither a Zstandard frame nor a block length less than "
        + ZstdFormat.MAX_BLOCK_LENGTH);
    }
    originalBlockSize = length;
    noUncompressedBytes = 0;
  }

  /**
   * Block format: decompresses into the given range, with the logic of Hadoop's
   * BlockDecompressorStream.decompress. A block of length zero, or the end of the data before a
   * block, returns -1; a later read reads on.
   */
  private int readBlocks(byte[] b, int off, int len) throws IOException {
    if (noUncompressedBytes == originalBlockSize) {
      int length;
      if (hasFirstLength) {
        length = firstLength;
        hasFirstLength = false;
      } else {
        try {
          length = rawReadInt();
        } catch (EOFException e) {
          return -1;
        }
      }
      startBlock(length);
      if (length == 0) {
        eof = true;
        return -1;
      }
    }
    int n;
    while ((n = decompressor.decompress(b, off, len)) == 0) {
      if (decompressor.finished() || decompressor.needsDictionary()) {
        if (noUncompressedBytes >= originalBlockSize) {
          eof = true;
          return -1;
        }
      }
      if (decompressor.needsInput()) {
        int m;
        try {
          m = readChunk();
        } catch (EOFException e) {
          eof = true;
          return -1;
        }
        decompressor.setInput(buffer, 0, m);
      }
    }
    noUncompressedBytes += n;
    return n;
  }

  /** Block format: reads the next chunk into the buffer and returns its length. */
  private int readChunk() throws IOException {
    int len = rawReadInt();
    if (len < 0 || len > MAX_CHUNK_LENGTH) {
      throw new IOException("Invalid Zstandard compressed chunk length " + len);
    }
    if (buffer == null || len > buffer.length) {
      // Starts small, as BlockDecompressorStreams does, and grows to the largest chunk, at once up
      // to the largest chunk the codec's buffer size gives
      int size = (int) Math.max(Math.min(bufferSize, BlockDecompressorStreams.INITIAL_BUFFER_SIZE),
        Math.min(len, chunkLimit));
      if (buffer == null || size > buffer.length) {
        buffer = new byte[size];
      }
    }
    int n = 0;
    int emptyReads = 0;
    while (n < len) {
      if (n == buffer.length) {
        // Beyond that, grows with the data that arrives, not with the length the chunk declares,
        // so that a chunk length larger than the data costs at most twice the data read
        buffer = Arrays.copyOf(buffer, (int) Math.min(len, 2L * n));
      }
      int count = in.read(buffer, n, Math.min(len, buffer.length) - n);
      if (count < 0) {
        throw new EOFException("Unexpected end of block in input stream");
      }
      if (count == 0) {
        ZstdStreamDecoder.checkEmptyReads(++emptyReads);
        continue;
      }
      emptyReads = 0;
      n += count;
    }
    return len;
  }

  /** The capacity of the block format chunk buffer, which tests use to check memory use. */
  int chunkBufferCapacity() {
    return buffer == null ? 0 : buffer.length;
  }

  private int rawReadInt() throws IOException {
    int b1 = in.read();
    int b2 = in.read();
    int b3 = in.read();
    int b4 = in.read();
    if ((b1 | b2 | b3 | b4) < 0) {
      throw new EOFException();
    }
    return (b1 << 24) | (b2 << 16) | (b3 << 8) | b4;
  }

  @Override
  public int available() throws IOException {
    checkOpen();
    if (blockFormat) {
      // As Hadoop's decompressor streams report it
      return eof ? 0 : 1;
    }
    if (frameDecoder != null) {
      return frameDecoder.available();
    }
    return 0;
  }

  @Override
  public void resetState() throws IOException {
    checkOpen();
    blockFormat = false;
    hasFirstLength = false;
    originalBlockSize = 0;
    noUncompressedBytes = 0;
    eof = false;
    frameDecoder = null;
    decompressor.reset();
  }

  @Override
  public void close() throws IOException {
    if (!closed) {
      closed = true;
      frameDecoder = null;
      buffer = null;
      // Closes the underlying stream, and returns a decompressor the codec pool tracks
      super.close();
    }
  }

  private void checkOpen() throws IOException {
    if (closed) {
      throw new IOException("Stream closed");
    }
  }
}
