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
package org.apache.hadoop.hbase.io.compress.pure.lib;

import java.nio.ByteBuffer;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Arrays through which a decompressor stages buffers without an accessible array, such as direct
 * buffers, so that it can decode them with its kernel for byte arrays. For LZO and Snappy that
 * kernel is faster than the generic kernel on buffers by more than the cost of copying the
 * compressed input into one array and the decoded output out of another, at every tier. For LZ4 it
 * is not at every tier, so the LZ4 decompressor does not stage.
 * <p>
 * The arrays grow to the largest buffer staged and are kept for later calls; they are only read
 * after being written in the same call. Buffers longer than {@link #MAX_LENGTH} are not staged, so
 * that an instance never holds arrays larger than that; callers decode those with the generic
 * kernel. An instance is not thread safe.
 */
@InterfaceAudience.Private
public final class DirectBufferScratch {

  /** The longest buffer that is staged through an array. */
  public static final int MAX_LENGTH = 1 << 22;

  private static final byte[] EMPTY = new byte[0];

  private byte[] input = EMPTY;
  private byte[] output = EMPTY;

  /** Returns whether buffers of these lengths are staged. */
  public static boolean fits(int inputLength, int outputLength) {
    return inputLength <= MAX_LENGTH && outputLength <= MAX_LENGTH;
  }

  /**
   * Copies the bytes between the position and the limit of the buffer to the start of the input
   * array, which is returned, without changing the position of the buffer.
   */
  public byte[] copyInput(ByteBuffer buffer) {
    int length = buffer.remaining();
    if (input.length < length) {
      input = new byte[length];
    }
    buffer.duplicate().get(input, 0, length);
    return input;
  }

  /** Returns the output array, at least {@code length} bytes long. */
  public byte[] output(int length) {
    if (output.length < length) {
      output = new byte[length];
    }
    return output;
  }

  /**
   * Copies the first {@code length} bytes of {@code array} to the buffer at its position, without
   * changing the position of the buffer.
   */
  public static void copyOutput(byte[] array, int length, ByteBuffer buffer) {
    buffer.duplicate().put(array, 0, length);
  }
}
