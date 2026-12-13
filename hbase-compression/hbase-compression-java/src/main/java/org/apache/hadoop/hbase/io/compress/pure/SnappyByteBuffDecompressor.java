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

import org.apache.hadoop.hbase.io.compress.pure.lib.snappy.SnappyDecompressor;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Decompresses HFile blocks written by {@link SnappyCodec} directly between ByteBuffs. See
 * {@link FramedByteBuffDecompressor}.
 */
@InterfaceAudience.Private
public class SnappyByteBuffDecompressor extends FramedByteBuffDecompressor {

  /**
   * Whether chunks in direct memory go through scratch arrays. Chosen by measuring the
   * decompression of HFile blocks held in direct buffers: copying through arrays to use the byte
   * array kernel is faster than running the kernel on the direct buffers themselves.
   */
  private static final boolean DIRECT_VIA_ARRAYS = true;

  SnappyByteBuffDecompressor(boolean allowByDefault) {
    super(new SnappyDecompressor(), allowByDefault, DIRECT_VIA_ARRAYS);
  }

}
