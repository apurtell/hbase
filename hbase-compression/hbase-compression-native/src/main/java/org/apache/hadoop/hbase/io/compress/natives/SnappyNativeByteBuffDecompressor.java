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
package org.apache.hadoop.hbase.io.compress.natives;

import org.apache.hadoop.hbase.io.compress.pure.FramedByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.pure.SnappyCodec;
import org.apache.hadoop.hbase.io.compress.pure.lib.Decompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Decompresses HFile blocks written by {@link SnappyCodec} directly between ByteBuffs, for
 * {@link SnappyNativeCodec}. See {@link FramedByteBuffDecompressor}. With the native kernel, chunks
 * between direct single buffers are decompressed in place; heap buffers go through the kernel's
 * array method.
 */
@InterfaceAudience.Private
public class SnappyNativeByteBuffDecompressor extends FramedByteBuffDecompressor {

  private final boolean nativeKernel;

  SnappyNativeByteBuffDecompressor(Decompressor kernel, boolean nativeKernel,
    boolean allowByDefault) {
    super(kernel, allowByDefault);
    this.nativeKernel = nativeKernel;
  }

  @Override
  protected boolean decompressesDirectBuffers() {
    return nativeKernel;
  }
}
