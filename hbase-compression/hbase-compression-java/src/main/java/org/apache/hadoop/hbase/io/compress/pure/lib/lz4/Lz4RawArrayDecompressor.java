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
package org.apache.hadoop.hbase.io.compress.pure.lib.lz4;

import java.lang.invoke.MethodHandles;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * LZ4 block decoding specialized for byte arrays.
 * <p>
 * It exists in one implementation per tier, see {@link Tier}, named after this interface plus the
 * tier number. {@link #INSTANCE} is the implementation of the selected tier.
 */
@InterfaceAudience.Private
interface Lz4RawArrayDecompressor {

  /** The implementation of the selected tier. */
  Lz4RawArrayDecompressor INSTANCE =
    Tier.load(MethodHandles.lookup(), Lz4RawArrayDecompressor.class);

  /**
   * Decodes the block in {@code input[inputOffset, inputLimit)} into
   * {@code output[outputOffset, outputLimit)} and returns the decoded length, or -1 if the output
   * is empty and the input is not the encoding of empty data. The caller has checked that both
   * ranges lie within their arrays.
   */
  int decompress(byte[] input, int inputOffset, int inputLimit, byte[] output, int outputOffset,
    int outputLimit);
}
