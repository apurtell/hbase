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
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.hbase.io.compress.pure.lib.brotli.BrotliEncoder;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Hadoop compressor glue for the pure Java Brotli encoder, used by the block compressor stream.
 * <p>
 * The input given since the last reset is compressed, once {@link #finish()} is called, into one
 * complete Brotli stream, the compressed chunk. The quality and window size are those the codec had
 * when it created the compressor, or those of the configuration given to
 * {@link #reinit(Configuration)}, as the HFile block writer gives it the configuration of the
 * column family. The encoder's working memory is kept from one chunk to the next, and grows with
 * the largest chunk compressed; an encoder for another quality or window size starts afresh. Input
 * and output buffers that grow past the configured buffer size, for input larger than a block of
 * the block compressor stream, return to it on reset.
 */
@InterfaceAudience.Private
public class BrotliHadoopCompressor implements Compressor, PendingInputCompressor {

  private static final byte[] EMPTY = new byte[0];

  private BrotliEncoder encoder;
  /** The configured buffer size, above which buffers are released on reset. */
  private int bufferSize;
  private byte[] input = EMPTY;
  private int inputLength;
  /** Compressed output not yet returned, at {@code output[outputPos, outputLimit)}. */
  private byte[] output = EMPTY;
  private int outputPos;
  private int outputLimit;
  private boolean finish;
  private boolean finished;
  private long bytesRead;
  private long bytesWritten;

  /**
   * @throws IllegalArgumentException if the quality or window size is not supported by
   *                                  {@link BrotliEncoder}
   */
  BrotliHadoopCompressor(int quality, int windowBits, int bufferSize) {
    this.encoder = new BrotliEncoder(quality, windowBits);
    this.bufferSize = bufferSize;
  }

  /** The quality of the streams this compressor writes. */
  int quality() {
    return encoder.quality();
  }

  /** The window size of the streams this compressor writes, in bits. */
  int windowBits() {
    return encoder.windowBits();
  }

  @Override
  public void setInput(byte[] b, int off, int len) {
    if (off < 0 || len < 0 || off > b.length - len) {
      throw new ArrayIndexOutOfBoundsException();
    }
    if (input.length - inputLength < len) {
      long needed = (long) inputLength + len;
      if (needed > BrotliEncoder.MAX_INPUT_LENGTH) {
        throw new IllegalArgumentException("Input of " + needed + " bytes is longer than "
          + BrotliEncoder.MAX_INPUT_LENGTH + ", the longest a chunk can hold");
      }
      byte[] grown = new byte[Math.max((int) needed, CompressionUtil.roundInt2((int) needed))];
      System.arraycopy(input, 0, grown, 0, inputLength);
      input = grown;
    }
    System.arraycopy(b, off, input, inputLength, len);
    inputLength += len;
    bytesRead += len;
    finished = false;
  }

  @Override
  public int compress(byte[] b, int off, int len) throws IOException {
    if (off < 0 || len < 0 || off > b.length - len) {
      throw new ArrayIndexOutOfBoundsException();
    }
    if (outputPos < outputLimit) {
      return drain(b, off, len);
    }
    // Compression begins when the caller calls finish(): the encoder compresses a whole chunk
    if (finish && !finished) {
      finished = true;
      if (inputLength > 0) {
        int needed = BrotliEncoder.maxCompressedLength(inputLength);
        int written;
        if (len >= needed) {
          written = encoder.compress(input, 0, inputLength, b, off, len);
          inputLength = 0;
          bytesWritten += written;
          return written;
        }
        if (output.length < needed) {
          output = new byte[Math.max(needed, CompressionUtil.roundInt2(needed))];
        }
        written = encoder.compress(input, 0, inputLength, output, 0, output.length);
        inputLength = 0;
        bytesWritten += written;
        outputPos = 0;
        outputLimit = written;
        return drain(b, off, len);
      }
    }
    return 0;
  }

  private int drain(byte[] b, int off, int len) {
    int n = Math.min(outputLimit - outputPos, len);
    System.arraycopy(output, outputPos, b, off, n);
    outputPos += n;
    return n;
  }

  @Override
  public int maxCompressedLengthOfPendingInput() {
    return BrotliEncoder.maxCompressedLength(inputLength);
  }

  @Override
  public boolean needsInput() {
    return !finished();
  }

  @Override
  public void finish() {
    finish = true;
  }

  @Override
  public boolean finished() {
    return finished && outputPos >= outputLimit;
  }

  @Override
  public long getBytesRead() {
    return bytesRead;
  }

  @Override
  public long getBytesWritten() {
    return bytesWritten;
  }

  @Override
  public void setDictionary(byte[] b, int off, int len) {
    throw new UnsupportedOperationException("setDictionary is not supported");
  }

  /**
   * Prepares for a new chunk. Buffers that grew past the configured buffer size are released.
   */
  @Override
  public void reset() {
    if (input.length > bufferSize) {
      input = EMPTY;
    }
    if (output.length > bufferSize) {
      output = EMPTY;
    }
    inputLength = 0;
    outputPos = 0;
    outputLimit = 0;
    bytesRead = 0;
    bytesWritten = 0;
    finish = false;
    finished = false;
  }

  /**
   * Resets the compressor, and when given a configuration, takes the quality, window size and
   * buffer size it sets, read as {@link BrotliCodec} reads them. The encoder is replaced only when
   * the quality or window size changes.
   * @throws IllegalArgumentException if the configured level or window size is refused
   */
  @Override
  public void reinit(Configuration conf) {
    if (conf != null) {
      int quality = BrotliCodec.getQuality(conf);
      int windowBits = BrotliCodec.getWindow(conf);
      if (quality != encoder.quality() || windowBits != encoder.windowBits()) {
        encoder = new BrotliEncoder(quality, windowBits);
      }
      bufferSize = BrotliCodec.getBufferSize(conf);
    }
    reset();
  }

  @Override
  public void end() {
    input = EMPTY;
    output = EMPTY;
    inputLength = 0;
    outputPos = 0;
    outputLimit = 0;
  }
}
