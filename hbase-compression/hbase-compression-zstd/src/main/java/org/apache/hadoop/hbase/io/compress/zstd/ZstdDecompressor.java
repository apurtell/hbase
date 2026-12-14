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
import com.github.luben.zstd.ZstdDictDecompress;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.CanReinit;
import org.apache.hadoop.hbase.io.compress.CompressionUtil;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Hadoop decompressor glue for zstd-java.
 * <p>
 * Besides the context that decompresses block format chunks, with the configured dictionary, the
 * decompressor holds the streaming context that the codec's input streams read the frame format
 * with, without a dictionary. That context is created when a stream first reads frames, and is
 * reused by later frames and streams. {@link #reset()}, which the codec pool calls when a
 * decompressor is returned, starts a new session on it, or frees it if a frame it started since the
 * last reset decoded more than {@value #FRAME_CONTEXT_RETAINED_OUTPUT} bytes or declared a window
 * larger than that, so that a pooled decompressor keeps little native memory for frames.
 * <p>
 * {@link #end()} frees every native resource the decompressor holds: both contexts and the
 * dictionary, which the decompressor creates itself. It may be called more than once. An ended
 * decompressor is not used again: decompression and frame reads fail with an IOException, and
 * {@link #reset()} and {@link #reinit(Configuration)} do nothing, so a codec pool that is given it
 * back cannot give it native resources again.
 */
@InterfaceAudience.Private
public class ZstdDecompressor implements CanReinit, Decompressor {

  /**
   * The largest frame, by decoded size and by declared window, that the frame format context may
   * have started since the last reset for {@link #reset()} to keep it; one that decoded a larger
   * frame, or started a frame that declared a larger window, is freed. The window counted is the
   * declared window bounded by the declared content size, which is what the context sizes its
   * window buffer by.
   */
  static final int FRAME_CONTEXT_RETAINED_OUTPUT = 1 << 20;

  /** The frame format contexts created and not yet freed, in all decompressors, for tests. */
  static final AtomicInteger LIVE_FRAME_CONTEXTS = new AtomicInteger();

  /** The frame format contexts created, in all decompressors, for tests. */
  static final AtomicInteger CREATED_FRAME_CONTEXTS = new AtomicInteger();

  protected ByteBuffer inBuf, outBuf;
  protected int bufferSize;
  protected int inLen;
  protected boolean finished;
  protected int dictId;
  protected ZstdDictDecompress dict;
  protected ZstdDecompressCtx ctx;
  /** The frame format context, without a dictionary, once a stream has read frames. */
  private ZstdDecompressCtx frameCtx;
  /** The largest frame the frame format context has decoded since the last reset, in bytes. */
  private long largestFrame;
  /**
   * The largest window, bounded by the content size, declared by a frame the frame format context
   * started since the last reset, in bytes.
   */
  private long largestWindow;
  /** Whether {@link #end()} freed the native resources. */
  private boolean ended;

  ZstdDecompressor(final int bufferSize, final byte[] dictionary) {
    this.bufferSize = bufferSize;
    this.inBuf = ByteBuffer.allocateDirect(bufferSize);
    this.outBuf = ByteBuffer.allocateDirect(bufferSize);
    this.outBuf.position(bufferSize);
    this.ctx = new ZstdDecompressCtx();
    if (dictionary != null) {
      this.dictId = ZstdCodec.getDictionaryId(dictionary);
      this.dict = new ZstdDictDecompress(dictionary);
      this.ctx.loadDict(this.dict);
    }
  }

  ZstdDecompressor(final int bufferSize) {
    this(bufferSize, null);
  }

  @Override
  public int decompress(final byte[] b, final int off, final int len) throws IOException {
    if (outBuf.hasRemaining()) {
      int remaining = outBuf.remaining(), n = Math.min(remaining, len);
      outBuf.get(b, off, n);
      return n;
    }
    if (inBuf.position() > 0) {
      checkNotEnded();
      inBuf.flip();
      int remaining = inBuf.remaining();
      inLen -= remaining;
      outBuf.clear();
      int written = ctx.decompress(outBuf, inBuf);
      inBuf.clear();
      outBuf.flip();
      int n = Math.min(written, len);
      outBuf.get(b, off, n);
      return n;
    }
    finished = true;
    return 0;
  }

  /**
   * Returns the frame format context, without a dictionary, at the start of a new session, creating
   * it if there is none. Called by a stream when it starts to read frames.
   */
  ZstdDecompressCtx startFrames() throws IOException {
    checkNotEnded();
    if (frameCtx == null) {
      frameCtx = new ZstdDecompressCtx();
      LIVE_FRAME_CONTEXTS.incrementAndGet();
      CREATED_FRAME_CONTEXTS.incrementAndGet();
    } else {
      frameCtx.reset();
    }
    return frameCtx;
  }

  /** The frame format context, or null if there is none. */
  ZstdDecompressCtx frameContext() {
    return frameCtx;
  }

  /** Notes the decoded size of a frame, or of the part of one, that the frame context decoded. */
  void frameDecoded(long size) {
    largestFrame = Math.max(largestFrame, size);
  }

  /**
   * Notes the window, bounded by the content size, that the header of a frame the frame context
   * reads declares. See {@link ZstdFormat#frameWindow(byte[])}.
   */
  void frameWindow(long size) {
    largestWindow = Math.max(largestWindow, size);
  }

  private void resetFrames() {
    if (frameCtx != null) {
      if (
        largestFrame > FRAME_CONTEXT_RETAINED_OUTPUT
          || largestWindow > FRAME_CONTEXT_RETAINED_OUTPUT
      ) {
        freeFrames();
      } else {
        frameCtx.reset();
      }
    }
    largestFrame = 0;
    largestWindow = 0;
  }

  private void freeFrames() {
    ZstdDecompressCtx c = frameCtx;
    frameCtx = null;
    if (c != null) {
      c.close();
      LIVE_FRAME_CONTEXTS.decrementAndGet();
    }
  }

  private void checkNotEnded() throws IOException {
    if (ended) {
      throw new IOException("The Zstandard decompressor was ended");
    }
  }

  /** Frees the contexts and the dictionary. May be called more than once. */
  @Override
  public void end() {
    if (ended) {
      return;
    }
    ended = true;
    freeFrames();
    largestFrame = 0;
    largestWindow = 0;
    // The context refers to the dictionary, so it is closed first
    ctx.close();
    if (dict != null) {
      dict.close();
      dict = null;
    }
  }

  @Override
  public boolean finished() {
    return finished;
  }

  @Override
  public int getRemaining() {
    return inLen;
  }

  @Override
  public boolean needsDictionary() {
    return false;
  }

  @Override
  public void reset() {
    if (ended) {
      return;
    }
    inBuf.clear();
    inLen = 0;
    outBuf.clear();
    outBuf.position(outBuf.capacity());
    finished = false;
    ctx.reset();
    if (dict != null) {
      ctx.loadDict(dict);
    } else {
      // loadDict((byte[]) accepts null to clear the dictionary
      ctx.loadDict((byte[]) null);
    }
    resetFrames();
  }

  @Override
  public boolean needsInput() {
    return (inBuf.position() == 0);
  }

  @Override
  public void setDictionary(final byte[] b, final int off, final int len) {
    throw new UnsupportedOperationException("setDictionary is not supported");
  }

  @Override
  public void setInput(final byte[] b, final int off, final int len) {
    if (inBuf.remaining() < len) {
      // Get a new buffer that can accomodate the accumulated input plus the additional
      // input that would cause a buffer overflow without reallocation.
      // This condition should be fortunately rare, because it is expensive.
      final int needed = CompressionUtil.roundInt2(inBuf.capacity() + len);
      ByteBuffer newBuf = ByteBuffer.allocateDirect(needed);
      inBuf.flip();
      newBuf.put(inBuf);
      inBuf = newBuf;
    }
    inBuf.put(b, off, len);
    inLen += len;
    finished = false;
  }

  @Override
  public void reinit(final Configuration conf) {
    if (ended) {
      return;
    }
    ZstdDictDecompress previous = dict;
    if (conf != null) {
      // Dictionary may have changed
      byte[] b = ZstdCodec.getDictionary(conf);
      if (b != null) {
        // Don't casually create dictionary objects; they consume native memory
        int thisDictId = ZstdCodec.getDictionaryId(b);
        if (dict == null || dictId != thisDictId) {
          dictId = thisDictId;
          dict = new ZstdDictDecompress(b);
        }
      } else {
        dict = null;
      }
      // Buffer size might have changed
      int newBufferSize = ZstdCodec.getBufferSize(conf);
      if (bufferSize != newBufferSize) {
        bufferSize = newBufferSize;
        this.inBuf = ByteBuffer.allocateDirect(bufferSize);
        this.outBuf = ByteBuffer.allocateDirect(bufferSize);
      }
    }
    reset();
    // The context now refers to the current dictionary, if there is one, so one it replaced can be
    // closed
    if (previous != null && previous != dict) {
      previous.close();
    }
  }

}
