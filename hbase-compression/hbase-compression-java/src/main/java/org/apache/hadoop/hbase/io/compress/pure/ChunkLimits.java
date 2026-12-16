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
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdStreamDecoder;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The limits on one chunk of the block format, which every Java codec's stream and decompressor
 * apply, and the reading of a chunk within them.
 * <p>
 * A writer of the block format gives its compressor at most its buffer size of data at a time,
 * whatever the size of the HFile block, WAL value or cell block it is writing, so a chunk
 * decompresses to at most the writer's buffer size. A reader does not know the writer's buffer
 * size. It holds one compressed chunk in memory, and the data of a chunk that does not fit its own
 * buffer, so it bounds both by a limit derived from its own buffer size, the setting a deployment
 * that writes large chunks has already raised: {@value #BUFFER_SIZE_MULTIPLE} times the buffer
 * size, and at least {@value #MIN_LIMIT} bytes, so that lowering the buffer size never makes data
 * written with the defaults unreadable. With the default buffer size of 256 KiB the limit is 64
 * MiB, 256 times the largest chunk a writer with default settings produces. Raising the buffer size
 * raises the limit in proportion, up to the largest array.
 */
@InterfaceAudience.Private
final class ChunkLimits {

  /** The limit on the decompressed length of a chunk, as a multiple of the buffer size. */
  static final int BUFFER_SIZE_MULTIPLE = 256;

  /** The least limit on the decompressed length of a chunk, 64 MiB. */
  static final int MIN_LIMIT = 64 * 1024 * 1024;

  private static final int MAX_ARRAY_LENGTH = Integer.MAX_VALUE - 8;

  private ChunkLimits() {
  }

  /**
   * Returns the most bytes one chunk may decompress to for a codec with the given buffer size.
   */
  static int maxDecompressedLength(int bufferSize) {
    long multiple = (long) BUFFER_SIZE_MULTIPLE * Math.max(bufferSize, 0);
    return (int) Math.max(MIN_LIMIT, Math.min(MAX_ARRAY_LENGTH, multiple));
  }

  /**
   * Returns the most bytes one compressed chunk may have for a codec with the given buffer size: a
   * quarter more than {@link #maxDecompressedLength(int)} and 1 KiB, which is more than any of the
   * formats needs for data it cannot compress.
   */
  static int maxCompressedLength(int bufferSize) {
    long max = maxDecompressedLength(bufferSize);
    return (int) Math.min(MAX_ARRAY_LENGTH, max + (max >>> 2) + 1024);
  }

  /** Describes a limit and the setting it derives from, for an error message. */
  static String describe(int limit, String bufferSizeKey) {
    return "the limit of " + limit + " bytes (" + BUFFER_SIZE_MULTIPLE + " times " + bufferSizeKey
      + ", and at least " + MIN_LIMIT + ")";
  }

  /**
   * Checks the length a compressed chunk declares before any of it is read.
   * @throws IOException if the length is negative or more than the limit
   */
  static void checkCompressedLength(int length, int limit, String bufferSizeKey)
    throws IOException {
    if (length < 0) {
      throw new IOException("Invalid compressed chunk length " + length);
    }
    if (length > limit) {
      throw new IOException("Invalid compressed chunk length " + length + ": more than "
        + describe(limit, bufferSizeKey));
    }
  }

  /**
   * Returns the capacity to which a decompressor grows the buffer that accumulates its input: the
   * next power of two above {@code preferred} while that is less than 2^30, and beyond that
   * {@code needed} itself, or 2^30 if that is more, so that the capacity is always one an array can
   * have.
   * @param preferred what the buffer would hold with room to spare, at least {@code needed}
   * @param needed    the accumulated input and the input being added
   * @throws IllegalArgumentException if {@code needed} is more than the largest array
   */
  static int grownInputCapacity(long preferred, long needed) {
    if (needed > MAX_ARRAY_LENGTH) {
      throw new IllegalArgumentException("Compressed chunk too large: " + needed + " bytes");
    }
    if (preferred < (1 << 30)) {
      return CompressionUtil.roundInt2((int) preferred);
    }
    return (int) Math.max(needed, 1 << 30);
  }

  /**
   * Returns the longest compressed chunk a writer with the given buffer size produces, or more: the
   * buffer size, a quarter more, and 1 KiB. A reader with the same buffer size as the writer of its
   * data, the usual case, meets no longer chunk.
   */
  static int expectedCompressedLength(int bufferSize) {
    long size = Math.max(bufferSize, 0);
    return (int) Math.min(MAX_ARRAY_LENGTH, size + (size >>> 2) + 1024);
  }

  /**
   * Reads a compressed chunk of the given length into the buffer, or into a larger one if it does
   * not fit, and returns the buffer that holds it.
   * <p>
   * A chunk of at most {@link #expectedCompressedLength(int)} for the buffer size gets a buffer of
   * its length, or of {@link BlockDecompressorStreams#INITIAL_BUFFER_SIZE} if that is more, with
   * one allocation, before any of it is read. Only for a longer chunk, from a writer with a larger
   * buffer size, does the buffer start at that length and grow with the bytes read, at most
   * doubling for each part of the chunk that arrived. So the buffer is never larger than the
   * expected length or twice the data the input supplied, whatever length the chunk declares.
   * @param bufferSize the codec's buffer size
   * @throws EOFException if the input ends within the chunk
   */
  static byte[] read(InputStream in, byte[] buffer, int length, int bufferSize) throws IOException {
    if (length > buffer.length) {
      int size = Math.max(Math.min(length, expectedCompressedLength(bufferSize)),
        BlockDecompressorStreams.INITIAL_BUFFER_SIZE);
      if (size > buffer.length) {
        buffer = new byte[size];
      }
    }
    int n = 0;
    int emptyReads = 0;
    while (n < length) {
      if (n == buffer.length) {
        buffer = Arrays.copyOf(buffer, (int) Math.min(length, 2L * n));
      }
      int count = in.read(buffer, n, Math.min(length, buffer.length) - n);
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
    return buffer;
  }
}
