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

import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFseHuf.BitWriter;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFseHuf.FseCState;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFseHuf.FseCTable;
import org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFseHuf.HufCTable;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Scratch space of the entropy stage, kept by a compressor so that compressing a block allocates
 * nothing. Each piece is used by one step at a time; the steps that share a piece never overlap.
 */
@InterfaceAudience.Private
final class ZstdEntropyWorkspace {
  /** literal histogram */
  final int[] litCount = new int[ZstdFseHuf.HUF_SYMBOLVALUE_MAX + 1];
  /** the Huffman code of each symbol, shifted left by eight bits, ored with its length */
  final int[] hufPacked = new int[ZstdFseHuf.HUF_SYMBOLVALUE_MAX + 1];
  /** histograms of the offset and match length code tables, counted with the literal lengths */
  final int[] ofCount = new int[ZstdCompressInternal.MAX_SEQ + 1];
  final int[] mlCount = new int[ZstdCompressInternal.MAX_SEQ + 1];
  /** histogram of one sequence code table; the literal length codes when counted with the others */
  final int[] seqCount = new int[ZstdCompressInternal.MAX_SEQ + 1];
  /** histogram of Huffman weights */
  final int[] weightCount = new int[ZstdFseHuf.HUF_TABLELOG_MAX + 1];
  /** in/out maximum symbol value of a histogram */
  final int[] maxSymbol = new int[1];
  /** in/out repeat mode of a table */
  final int[] repeat = new int[1];
  /** normalized counts */
  final short[] norm = new short[ZstdCompressInternal.MAX_SEQ + 1];
  /** table description written only to measure its size */
  final byte[] nCount = new byte[ZstdFseHuf.FSE_NCOUNTBOUND];
  /** FSE table construction */
  final int[] cumul = new int[ZstdFseHuf.HUF_SYMBOLVALUE_MAX + 2];
  final int[] tableSymbol = new int[1 << ZstdFseHuf.FSE_MAX_TABLELOG];
  /** FSE table of the Huffman weights */
  final FseCTable weightCTable = new FseCTable();
  /** Huffman weights of a table description */
  final byte[] huffWeight = new byte[ZstdFseHuf.HUF_SYMBOLVALUE_MAX + 1];
  /** new Huffman table of a block */
  final HufCTable hufNew = new HufCTable();
  /** Huffman table and description built to measure the size of a table log */
  final HufCTable hufTrial = new HufCTable();
  final byte[] hufTrialOut = new byte[ZstdFseHuf.HUF_SYMBOLVALUE_MAX + 2];
  /** Huffman tree construction */
  final ZstdHufTreeBuilder hufTree = new ZstdHufTreeBuilder();
  final BitWriter bitWriter = new BitWriter();
  final FseCState state1 = new FseCState();
  final FseCState state2 = new FseCState();
  final FseCState state3 = new FseCState();
  /** results of ZstdEntropyStage.buildSequencesStatistics */
  int llType;
  int ofType;
  int mlType;
  int lastCountSize;
}
