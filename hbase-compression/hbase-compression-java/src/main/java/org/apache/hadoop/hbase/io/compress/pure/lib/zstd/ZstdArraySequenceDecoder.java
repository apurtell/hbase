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

import java.lang.invoke.MethodHandles;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Decoding and execution of Zstandard sequences specialized for byte arrays.
 * <p>
 * It exists in one implementation per tier, see {@link Tier}, named after this interface plus the
 * tier number. {@link #INSTANCE} is the implementation of the selected tier.
 */
@InterfaceAudience.Private
interface ZstdArraySequenceDecoder {

  /** The implementation of the selected tier. */
  ZstdArraySequenceDecoder INSTANCE =
    Tier.load(MethodHandles.lookup(), ZstdArraySequenceDecoder.class);

  /**
   * Builds the decoding table of a sequence code from its FSE table: one long per state, holding
   * everything decoding the state needs, so that it takes one table lookup. The low 32 bits hold
   * the base value of the state's code, the next 8 bits the number of extra bits of the code, the
   * next 8 the number of bits of the next state, and the high 16 bits the base of the next state.
   * Only the states of the table are written.
   * @param table     the FSE table, whose symbols are valid codes
   * @param base      the base value of each code
   * @param extraBits the number of extra bits of each code
   * @param decode    the decoding table to fill
   */
  void buildDecodeTable(FiniteStateEntropy.Table table, int[] base, int[] extraBits, long[] decode);

  /**
   * Decodes {@code sequenceCount} sequences, at least one, from the bit stream
   * {@code input[inputOffset, inputLimit)}, writing their literals, taken from
   * {@code literals[literalsOffset, literalsLimit)}, and matches to {@code output} from
   * {@code outputOffset}, followed by the literals left over. Returns the number of bytes written.
   * Matches may refer back to {@code outputStart}, the earliest output of the frame within its
   * window. The extra bits of the last sequence must end the bit stream exactly.
   */
  int decode(byte[] input, int inputOffset, int inputLimit, int sequenceCount,
    long[] literalsLengthDecode, int literalsLengthLog, long[] offsetCodesDecode,
    int offsetCodesLog, long[] matchLengthDecode, int matchLengthLog, int[] previousOffsets,
    byte[] output, int outputOffset, int outputLimit, int outputStart, byte[] literals,
    int literalsOffset, int literalsLimit);
}
