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
package org.apache.hadoop.hbase.io.compress.conformance;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Describes the structure of a plain Zstandard stream, frame by frame, for the tests that record
 * how the codecs frame their output. It reads only the frame and block headers and does not
 * decompress anything.
 */
final class ZstdFrames {

  static final int MAGIC = 0xFD2FB528;
  static final int SKIPPABLE_MASK = 0xFFFFFFF0;
  static final int SKIPPABLE_MAGIC = 0x184D2A50;

  /** One frame of a stream: a Zstandard frame or a skippable frame. */
  static final class Frame {
    final boolean skippable;
    final int offset;
    final int length;
    final long contentSize;
    final long windowSize;
    final boolean singleSegment;
    final boolean checksum;
    final long dictionaryId;
    final int blocks;

    Frame(boolean skippable, int offset, int length, long contentSize, long windowSize,
      boolean singleSegment, boolean checksum, long dictionaryId, int blocks) {
      this.skippable = skippable;
      this.offset = offset;
      this.length = length;
      this.contentSize = contentSize;
      this.windowSize = windowSize;
      this.singleSegment = singleSegment;
      this.checksum = checksum;
      this.dictionaryId = dictionaryId;
      this.blocks = blocks;
    }

    @Override
    public String toString() {
      if (skippable) {
        return String.format(Locale.ROOT, "skippable(%d bytes)", length);
      }
      return String.format(Locale.ROOT,
        "frame(%d bytes, content size %s, window %s, %s, checksum %s, dictionary %s, %d blocks)",
        length, contentSize < 0 ? "absent" : Long.toString(contentSize),
        windowSize < 0 ? "absent" : Long.toString(windowSize),
        singleSegment ? "single segment" : "windowed", checksum ? "yes" : "no",
        dictionaryId < 0 ? "absent" : Long.toString(dictionaryId), blocks);
    }
  }

  private ZstdFrames() {
  }

  /**
   * The frames of a stream, in order.
   * @throws IllegalArgumentException if the data is not a sequence of whole frames
   */
  static List<Frame> parse(byte[] b) {
    List<Frame> frames = new ArrayList<>();
    int pos = 0;
    while (pos < b.length) {
      int start = pos;
      require(b, pos, 4);
      int magic = intLE(b, pos);
      pos += 4;
      if ((magic & SKIPPABLE_MASK) == SKIPPABLE_MAGIC) {
        require(b, pos, 4);
        long size = intLE(b, pos) & 0xFFFFFFFFL;
        pos += 4;
        require(b, pos, size);
        pos += (int) size;
        frames.add(new Frame(true, start, pos - start, -1, -1, false, false, -1, 0));
        continue;
      }
      if (magic != MAGIC) {
        throw new IllegalArgumentException("Not a frame at offset " + start);
      }
      require(b, pos, 1);
      int fhd = b[pos++] & 0xFF;
      boolean single = (fhd & 0x20) != 0;
      boolean checksum = (fhd & 0x04) != 0;
      int dictFlag = fhd & 0x03;
      int fcsFlag = fhd >>> 6;
      long window = -1;
      if (!single) {
        require(b, pos, 1);
        int wd = b[pos++] & 0xFF;
        long base = 1L << (10 + (wd >>> 3));
        window = base + (base / 8) * (wd & 7);
      }
      long dict = -1;
      int dictBytes = dictFlag == 0 ? 0 : 1 << (dictFlag - 1);
      if (dictBytes > 0) {
        require(b, pos, dictBytes);
        dict = 0;
        for (int i = dictBytes - 1; i >= 0; i--) {
          dict = (dict << 8) | (b[pos + i] & 0xFF);
        }
        pos += dictBytes;
      }
      int fcsBytes = fcsFlag == 0 ? (single ? 1 : 0) : 1 << fcsFlag;
      long fcs = -1;
      if (fcsBytes > 0) {
        require(b, pos, fcsBytes);
        fcs = 0;
        for (int i = fcsBytes - 1; i >= 0; i--) {
          fcs = (fcs << 8) | (b[pos + i] & 0xFF);
        }
        if (fcsBytes == 2) {
          fcs += 256;
        }
        pos += fcsBytes;
      }
      int blocks = 0;
      boolean last;
      do {
        require(b, pos, 3);
        int h = (b[pos] & 0xFF) | (b[pos + 1] & 0xFF) << 8 | (b[pos + 2] & 0xFF) << 16;
        pos += 3;
        last = (h & 1) != 0;
        int type = (h >>> 1) & 3;
        int size = h >>> 3;
        int skip = type == 1 ? 1 : size;
        require(b, pos, skip);
        pos += skip;
        blocks++;
      } while (!last);
      if (checksum) {
        require(b, pos, 4);
        pos += 4;
      }
      frames.add(new Frame(false, start, pos - start, fcs, window, single, checksum, dict, blocks));
    }
    return frames;
  }

  /** The number of Zstandard frames, not counting skippable frames. */
  static int frameCount(byte[] b) {
    int n = 0;
    for (Frame f : parse(b)) {
      if (!f.skippable) {
        n++;
      }
    }
    return n;
  }

  /** A short description of the stream, for the report. */
  static String describe(byte[] b) {
    try {
      List<Frame> frames = parse(b);
      StringBuilder sb = new StringBuilder();
      sb.append(b.length).append(" bytes, ").append(frames.size()).append(" frame(s)");
      int shown = 0;
      for (Frame f : frames) {
        if (shown == 3) {
          sb.append("; ...");
          break;
        }
        sb.append("; ").append(f);
        shown++;
      }
      return sb.toString();
    } catch (IllegalArgumentException e) {
      return b.length + " bytes, not a sequence of frames: " + e.getMessage();
    }
  }

  /** A skippable frame with the given content, using the first skippable magic number. */
  static byte[] skippable(byte[] content) {
    byte[] b = new byte[8 + content.length];
    putIntLE(b, 0, SKIPPABLE_MAGIC);
    putIntLE(b, 4, content.length);
    System.arraycopy(content, 0, b, 8, content.length);
    return b;
  }

  static byte[] concat(byte[]... parts) {
    int n = 0;
    for (byte[] p : parts) {
      n += p.length;
    }
    byte[] b = new byte[n];
    int off = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, b, off, p.length);
      off += p.length;
    }
    return b;
  }

  static int intLE(byte[] b, int pos) {
    return (b[pos] & 0xFF) | (b[pos + 1] & 0xFF) << 8 | (b[pos + 2] & 0xFF) << 16
      | (b[pos + 3] & 0xFF) << 24;
  }

  static void putIntLE(byte[] b, int pos, int v) {
    b[pos] = (byte) v;
    b[pos + 1] = (byte) (v >>> 8);
    b[pos + 2] = (byte) (v >>> 16);
    b[pos + 3] = (byte) (v >>> 24);
  }

  private static void require(byte[] b, int pos, long n) {
    if (pos + n > b.length) {
      throw new IllegalArgumentException("truncated at offset " + pos);
    }
  }
}
