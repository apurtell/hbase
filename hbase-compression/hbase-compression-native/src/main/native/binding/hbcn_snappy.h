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
 * Snappy one-shot block compression and decompression, plain C entry points.
 *
 * The format is the raw Snappy block format (a varint uncompressed length and
 * the elements, no framing), as HBase writes inside the Hadoop block stream.
 * Both directions are the HBase-owned block encoder and decoder in snappy/.
 *
 * Region arguments: see hbcn_native.h. The source region is
 * [src + src_off, src + src_off + src_len) within a buffer of src_cap bytes;
 * the destination region is [dst + dst_off, dst + dst_off + dst_len) within a
 * buffer of dst_cap bytes. Nothing outside the two regions is read or
 * written, on success or on failure. Overlapping regions are rejected with
 * HBCN_ERR_OVERLAP.
 *
 * Concurrency: every function may be called from any number of threads at
 * once. The compressor keeps its hash table (32 KiB) per thread, in
 * thread-local storage. The caller must not modify the source region, or read
 * or modify the destination region, while a call is running.
 */
#ifndef HBCN_SNAPPY_H
#define HBCN_SNAPPY_H

#include "hbcn_native.h"

#ifdef __cplusplus
extern "C" {
#endif

/* The largest accepted compression input: its compressed bound still fits a non-negative int32. */
#define HBCN_SNAPPY_MAX_INPUT_SIZE 0x6DB6DB00

/*
 * Worst-case compressed size for src_len input bytes, 32 + n + n / 6, or
 * HBCN_ERR_BOUNDS for a negative src_len, or HBCN_ERR_TOO_LARGE above
 * HBCN_SNAPPY_MAX_INPUT_SIZE.
 */
int32_t hbcn_snappy_bound(int64_t src_len);

/*
 * Compresses the source region into the destination region as one Snappy
 * block. The destination region must hold at least hbcn_snappy_bound(src_len)
 * bytes. Returns the compressed size, or a negative status: HBCN_ERR_NULL,
 * HBCN_ERR_BOUNDS, HBCN_ERR_TOO_LARGE, HBCN_ERR_OVERLAP, or
 * HBCN_ERR_DST_TOO_SMALL when the destination region is below the bound
 * (nothing is then written). The output depends only on the input.
 */
int32_t hbcn_snappy_compress(const uint8_t *src, int64_t src_cap, int64_t src_off,
                             int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                             int64_t dst_len);

/*
 * Decompresses one Snappy block from the source region into the destination
 * region. Returns the decompressed size, which is the length the block
 * declares, or a negative status: HBCN_ERR_NULL, HBCN_ERR_BOUNDS,
 * HBCN_ERR_OVERLAP, HBCN_ERR_DST_TOO_SMALL when the block declares more bytes
 * than the destination region holds (nothing is then written), or
 * HBCN_ERR_MALFORMED when the input is corrupt or truncated (the destination
 * region may then hold partial output).
 */
int32_t hbcn_snappy_decompress(const uint8_t *src, int64_t src_cap, int64_t src_off,
                               int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                               int64_t dst_len);

#ifdef __cplusplus
}
#endif

#endif /* HBCN_SNAPPY_H */
