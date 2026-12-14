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
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * How a Zstandard compressor writes the frame header and trailer around a frame's blocks: whether
 * the frame carries a content checksum, and the size of its content size field. Every frame records
 * its content size; a frame whose window covers its content is single segment.
 */
@InterfaceAudience.Private
public final class ZstdFrameOptions {

  /**
   * A content checksum, and the content size in the smallest field that holds it, as the reference
   * compressor writes a frame whose size it knows.
   */
  public static final ZstdFrameOptions DEFAULT = new ZstdFrameOptions(true, false);

  private final boolean checksum;
  private final boolean fourByteContentSize;

  private ZstdFrameOptions(boolean checksum, boolean fourByteContentSize) {
    this.checksum = checksum;
    this.fourByteContentSize = fourByteContentSize;
  }

  /**
   * @param checksum            whether frames carry a content checksum
   * @param fourByteContentSize whether the content size of a frame with data is written in a four
   *                            byte field, whatever its value; an empty frame's content size takes
   *                            the smallest field
   */
  public static ZstdFrameOptions of(boolean checksum, boolean fourByteContentSize) {
    return new ZstdFrameOptions(checksum, fourByteContentSize);
  }

  public boolean checksum() {
    return checksum;
  }

  public boolean fourByteContentSize() {
    return fourByteContentSize;
  }

  /**
   * The frame header's content size field descriptor for content of the given size, at most 2^32 -
   * 1: 0 for one byte (single segment frames only) or none, 1 for two, 2 for four.
   */
  int contentSizeDescriptor(int inputSize) {
    if (fourByteContentSize && inputSize > 0) {
      return 2;
    }
    return (inputSize >= 256 ? 1 : 0) + (inputSize >= 65536 + 256 ? 1 : 0);
  }

  @Override
  public String toString() {
    return "ZstdFrameOptions[checksum=" + checksum + ", fourByteContentSize=" + fourByteContentSize
      + "]";
  }
}
