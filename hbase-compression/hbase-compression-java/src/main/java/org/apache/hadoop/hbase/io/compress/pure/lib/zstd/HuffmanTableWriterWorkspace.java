/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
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

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Huffman.MAX_FSE_TABLE_LOG;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Huffman.MAX_SYMBOL;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Huffman.MAX_TABLE_LOG;

import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
class HuffmanTableWriterWorkspace {
  // for encoding weights
  final byte[] weights = new byte[MAX_SYMBOL]; // the weight for the last symbol is implicit

  // for compressing weights
  final int[] counts = new int[MAX_TABLE_LOG + 1];
  final short[] normalizedCounts = new short[MAX_TABLE_LOG + 1];
  final FseCompressionTable fseTable = new FseCompressionTable(MAX_FSE_TABLE_LOG, MAX_TABLE_LOG);
}
