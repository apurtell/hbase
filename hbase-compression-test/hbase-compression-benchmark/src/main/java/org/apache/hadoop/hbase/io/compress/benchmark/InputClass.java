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
package org.apache.hadoop.hbase.io.compress.benchmark;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * The classes of input data the benchmarks compress. Every input is generated in code from a fixed
 * seed, so each run of the benchmarks sees identical bytes. See {@link Inputs} for how each class
 * is built and README.md for a description of each.
 */
@InterfaceAudience.Private
public enum InputClass {
  /**
   * An unencoded HFile data block of about 64 KiB, in the on-disk layout of HFile version 3 with
   * tags and memstore timestamps: key length, value length, key, value, tags length, memstore
   * timestamp, for each cell. One column family, as in a store file.
   */
  BLOCK_KV(Path.HFILE_BLOCK),
  /** The cells of {@link #BLOCK_KV}, encoded with the FAST_DIFF data block encoding. */
  BLOCK_FAST_DIFF(Path.HFILE_BLOCK),
  /**
   * A sequence of cell values, of mixed types and sizes, about 64 KiB in total, as WAL value
   * compression sees them. Through the HBase path each value is compressed and decompressed on its
   * own, as the WAL does.
   */
  WAL_VALUES(Path.WAL_VALUES),
  /**
   * A small RPC cell block of about 4 KiB, a few rows across several families in KeyValueCodec
   * framing, as an RPC response would carry.
   */
  RPC_CELL_BLOCK(Path.CELL_BLOCK),
  /** 64 KiB of uniformly random bytes. */
  INCOMPRESSIBLE(Path.HFILE_BLOCK),
  /** 64 KiB made of one short record repeated. */
  REPETITIVE(Path.HFILE_BLOCK),
  /**
   * 128 bytes of cell values, compressed as one buffer, for measuring the fixed cost of a call
   * rather than the kernel.
   */
  TINY(Path.HFILE_BLOCK);

  /** The HBase call path that handles this kind of input. */
  public enum Path {
    /** HFile block writer and reader: one buffer compressed per block. */
    HFILE_BLOCK,
    /** WAL value compression: a long-lived stream, flushed after every value. */
    WAL_VALUES,
    /** RPC cell block: a compression stream created for each block. */
    CELL_BLOCK
  }

  private final Path path;

  InputClass(Path path) {
    this.path = path;
  }

  public Path getPath() {
    return path;
  }
}
