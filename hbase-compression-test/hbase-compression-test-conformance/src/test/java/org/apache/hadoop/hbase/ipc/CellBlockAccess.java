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
package org.apache.hadoop.hbase.ipc;

import java.io.IOException;
import java.nio.ByteBuffer;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.ExtendedCellScanner;
import org.apache.hadoop.hbase.codec.Codec;
import org.apache.hadoop.io.compress.CompressionCodec;

/**
 * Gives the conformance tests the RPC cell block builder, which is package private, unchanged.
 */
public final class CellBlockAccess {

  private CellBlockAccess() {
  }

  /** Builds a cell block as the RPC client and server do. */
  public static ByteBuffer build(Configuration conf, Codec codec, CompressionCodec compressor,
    ExtendedCellScanner cells) throws IOException {
    return new CellBlockBuilder(conf).buildCellBlock(codec, compressor, cells);
  }

  /** Reads a cell block as the RPC client and server do. */
  public static ExtendedCellScanner read(Configuration conf, Codec codec,
    CompressionCodec compressor, byte[] cellBlock) throws IOException {
    return new CellBlockBuilder(conf).createCellScanner(codec, compressor, cellBlock);
  }
}
