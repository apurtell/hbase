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

/*
 * One-shot LZ4 block compressor written for HBase's use of LZ4: a whole input
 * compressed in one call, no dictionary, no streaming state.
 *
 * The output is a valid LZ4 block that every LZ4 block decoder reads. It is
 * not byte-identical to the reference compressor's output, and it depends only
 * on the input.
 *
 * The compressor reads only [src, src + src_len) and writes only
 * [dst, dst + dst_cap). The two regions must not overlap.
 */
#ifndef HBCN_LZ4_BLOCK_H
#define HBCN_LZ4_BLOCK_H

#include <stddef.h>
#include <stdint.h>

/*
 * Compression state: the hash table, reused from call to call by one thread.
 * It holds 16-bit positions for inputs of at most 65546 bytes and 32-bit
 * positions otherwise.
 */
#define HBCN_LZ4_TABLE_BYTES 32768
typedef union {
  uint16_t u16[HBCN_LZ4_TABLE_BYTES / 2];
  uint32_t u32[HBCN_LZ4_TABLE_BYTES / 4];
} hbcn_lz4_cstate;

/*
 * Compresses src_len bytes (at most LZ4_MAX_INPUT_SIZE) into at most dst_cap
 * bytes. Returns the compressed size, or 0 when the output does not fit (dst
 * may then hold partial output). With dst_cap at least LZ4_compressBound of
 * src_len the output always fits.
 */
int32_t hbcn_lz4_block_compress(hbcn_lz4_cstate *state, const uint8_t *src, size_t src_len,
                                uint8_t *dst, size_t dst_cap);

#endif /* HBCN_LZ4_BLOCK_H */
