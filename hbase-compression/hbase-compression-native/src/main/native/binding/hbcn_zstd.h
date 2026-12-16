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
 * Zstandard one-shot compression and decompression, plain C entry points.
 *
 * Compression writes one Zstandard frame that records its content size, with
 * no dictionary id, and with a content checksum when asked. Decompression
 * reads one or more Zstandard frames, skipping skippable frames, and verifies
 * each frame's checksum when it has one. Frames that need a dictionary, and
 * legacy frames, are rejected as malformed.
 *
 * Region arguments: see hbcn_native.h. The source region is
 * [src + src_off, src + src_off + src_len) within a buffer of src_cap bytes;
 * the destination region is [dst + dst_off, dst + dst_off + dst_len) within a
 * buffer of dst_cap bytes. Nothing outside the two regions is read or
 * written, on success or on failure. Overlapping regions are rejected with
 * HBCN_ERR_OVERLAP. Decompressed output is bounded by the destination region:
 * input that would decompress to more is rejected as malformed, and the
 * decoder allocates no window, whatever window size a frame declares.
 *
 * Concurrency: every function may be called from any number of threads at
 * once. Each thread has its own compression context and its own decompression
 * context, created on the thread's first call and freed when the thread exits
 * (see hbcn_zstd_unload for the library being unloaded).
 * Every call starts a new frame from a reset context: the output for an input
 * does not depend on what the thread compressed or decompressed before. A
 * compression context keeps the working memory of the largest parameters it
 * has used, so calls at steady state allocate nothing. The caller must not
 * modify the source region, or read or modify the destination region, while a
 * call is running.
 */
#ifndef HBCN_ZSTD_H
#define HBCN_ZSTD_H

#include "hbcn_native.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Smallest and largest accepted compression levels, those of the vendored
 * Zstandard: the negative (fast) levels, 0 for the default level 3, and 1 to
 * 22.
 */
#define HBCN_ZSTD_LEVEL_MIN (-131072)
#define HBCN_ZSTD_LEVEL_MAX 22

/* Largest accepted compression input, so that the worst-case output fits an int32_t. */
#define HBCN_ZSTD_MAX_INPUT_SIZE 0x7E000000

/* Compression flags. */
#define HBCN_ZSTD_FLAG_CHECKSUM 1 /* the frame carries a content checksum */
#define HBCN_ZSTD_FLAGS_ALL     HBCN_ZSTD_FLAG_CHECKSUM

/*
 * Worst-case compressed size for src_len input bytes, or HBCN_ERR_BOUNDS for a
 * negative src_len, or HBCN_ERR_TOO_LARGE above HBCN_ZSTD_MAX_INPUT_SIZE.
 */
int32_t hbcn_zstd_max_compressed_length(int64_t src_len);

/*
 * Compresses the source region into one frame in the destination region, at
 * the given level, within [HBCN_ZSTD_LEVEL_MIN, HBCN_ZSTD_LEVEL_MAX], with the
 * given flags, a combination of HBCN_ZSTD_FLAG_* (otherwise HBCN_ERR_LEVEL).
 * Returns the compressed size, or a negative status: HBCN_ERR_NULL,
 * HBCN_ERR_BOUNDS, HBCN_ERR_TOO_LARGE, HBCN_ERR_OVERLAP,
 * HBCN_ERR_DST_TOO_SMALL when the output does not fit (the destination region
 * may then hold partial output), or HBCN_ERR_INTERNAL when the context cannot
 * be allocated.
 */
int32_t hbcn_zstd_compress(const uint8_t *src, int64_t src_cap, int64_t src_off, int64_t src_len,
                           uint8_t *dst, int64_t dst_cap, int64_t dst_off, int64_t dst_len,
                           int32_t level, int32_t flags);

/*
 * Decompresses the Zstandard frames of the source region, which must hold
 * whole frames only, into the destination region. Returns the decompressed
 * size, or a negative status: HBCN_ERR_NULL, HBCN_ERR_BOUNDS,
 * HBCN_ERR_TOO_LARGE, HBCN_ERR_OVERLAP, HBCN_ERR_MALFORMED when the input is
 * corrupt or truncated, fails its checksum, needs a dictionary, or would
 * decompress to more than dst_len bytes (the destination region may then hold
 * partial output), or HBCN_ERR_INTERNAL when the context cannot be allocated.
 */
int32_t hbcn_zstd_decompress(const uint8_t *src, int64_t src_cap, int64_t src_off,
                             int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                             int64_t dst_len);

/*
 * Prepares the binding for the library being unloaded: deletes the
 * thread-specific data key under which the threads' contexts are registered,
 * so that no thread's exit calls a destructor in this library afterwards, and
 * frees the calling thread's contexts. The contexts of other threads that are
 * still alive are no longer freed at their exit; they leak, which is safe. A
 * later call of any function recreates the key, and a thread that used the
 * binding before registers its contexts under the new key. Idempotent; does
 * nothing if no context was ever created. Must not run while another thread
 * is in a call of this binding.
 */
void hbcn_zstd_unload(void);

/*
 * Number of per-thread context sets allocated and not yet freed, for tests.
 * Sets that hbcn_zstd_unload leaves to other threads stay counted unless
 * their thread uses the binding again before it exits.
 */
int64_t hbcn_zstd_live_contexts(void);

#ifdef __cplusplus
}
#endif

#endif /* HBCN_ZSTD_H */
