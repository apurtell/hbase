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
 * LZ4 one-shot block compression and decompression, plain C entry points.
 *
 * The format is the raw LZ4 block format (no frame), as HBase writes inside
 * the Hadoop block stream.
 *
 * Region arguments: see hbcn_native.h. The source region is
 * [src + src_off, src + src_off + src_len) within a buffer of src_cap bytes;
 * the destination region is [dst + dst_off, dst + dst_off + dst_len) within a
 * buffer of dst_cap bytes. Nothing outside the two regions is read or
 * written, on success or on failure. Overlapping regions are rejected with
 * HBCN_ERR_OVERLAP.
 *
 * Concurrency: every function may be called from any number of threads at
 * once. The fast compressor keeps its state (about 16 KiB) per thread, in
 * thread-local storage; the HC compressor allocates its state per call and
 * frees it before returning. The caller must not modify the source
 * region, or read or modify the destination region, while a call is running.
 */
#ifndef HBCN_LZ4_H
#define HBCN_LZ4_H

#include "hbcn_native.h"

#ifdef __cplusplus
extern "C" {
#endif

/* Smallest and largest accepted LZ4 HC levels. */
#define HBCN_LZ4HC_LEVEL_MIN 1
#define HBCN_LZ4HC_LEVEL_MAX 12

/*
 * Worst-case compressed size for src_len input bytes, or HBCN_ERR_BOUNDS for a
 * negative src_len, or HBCN_ERR_TOO_LARGE above the LZ4 input limit.
 */
int32_t hbcn_lz4_max_compressed_length(int64_t src_len);

/*
 * Compresses the source region into the destination region with the LZ4 fast
 * compressor (acceleration 1). Returns the compressed size, or a negative
 * status: HBCN_ERR_NULL, HBCN_ERR_BOUNDS, HBCN_ERR_TOO_LARGE, or
 * HBCN_ERR_DST_TOO_SMALL when the output does not fit (the destination region
 * may then hold partial output).
 */
int32_t hbcn_lz4_compress(const uint8_t *src, int64_t src_cap, int64_t src_off, int64_t src_len,
                          uint8_t *dst, int64_t dst_cap, int64_t dst_off, int64_t dst_len);

/*
 * As hbcn_lz4_compress, with the LZ4 HC compressor at the given level, which
 * must be within [HBCN_LZ4HC_LEVEL_MIN, HBCN_LZ4HC_LEVEL_MAX] (otherwise
 * HBCN_ERR_LEVEL).
 * Also returns HBCN_ERR_INTERNAL if the HC state cannot be allocated.
 */
int32_t hbcn_lz4hc_compress(const uint8_t *src, int64_t src_cap, int64_t src_off,
                            int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                            int64_t dst_len, int32_t level);

/*
 * Decompresses one LZ4 block from the source region into the destination
 * region. Returns the decompressed size, or a negative status: HBCN_ERR_NULL,
 * HBCN_ERR_BOUNDS, HBCN_ERR_TOO_LARGE, or HBCN_ERR_MALFORMED when the input is
 * corrupt or truncated or would decompress to more than dst_len bytes (the
 * destination region may then hold partial output).
 */
int32_t hbcn_lz4_decompress(const uint8_t *src, int64_t src_cap, int64_t src_off,
                            int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                            int64_t dst_len);

#ifdef __cplusplus
}
#endif

#endif /* HBCN_LZ4_H */
