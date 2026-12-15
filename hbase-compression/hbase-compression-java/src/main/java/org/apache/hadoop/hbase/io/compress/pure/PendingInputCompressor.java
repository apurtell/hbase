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

import org.apache.yetus.audience.InterfaceAudience;

/**
 * A compressor that compresses all of its pending input into one chunk when finished, and can say
 * how long that chunk can be, so that a block compressor stream can size its buffer to it.
 */
@InterfaceAudience.Private
interface PendingInputCompressor {

  /**
   * The most bytes the input given since the last compression or reset can compress to. When the
   * compressor holds no output from an earlier call, a call to
   * {@link org.apache.hadoop.io.compress.Compressor#compress(byte[], int, int)} with at least this
   * much room writes the whole compressed chunk into the caller's array.
   */
  int maxCompressedLengthOfPendingInput();
}
