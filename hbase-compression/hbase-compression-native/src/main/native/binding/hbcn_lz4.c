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
#include "hbcn_lz4.h"

#include <limits.h>

/* For LZ4_compress_fast_extState_fastReset, part of the API when linked statically, as here. */
#define LZ4_STATIC_LINKING_ONLY
#include "lz4.h"
#include "lz4hc.h"

/* Validates pointers and ranges of both regions. Returns 0 when valid, else a negative status. */
static int32_t check_regions(const uint8_t *src, int64_t src_cap, int64_t src_off, int64_t src_len,
                             const uint8_t *dst, int64_t dst_cap, int64_t dst_off, int64_t dst_len) {
  if (src == NULL || dst == NULL) {
    return HBCN_ERR_NULL;
  }
  if (!hbcn_range_ok(src_cap, src_off, src_len) || !hbcn_range_ok(dst_cap, dst_off, dst_len)) {
    return HBCN_ERR_BOUNDS;
  }
  return 0;
}

/* Checked last, after the scalar checks: regions must not share a byte. */
static int overlapping(const uint8_t *src, int64_t src_off, int64_t src_len, const uint8_t *dst,
                       int64_t dst_off, int64_t dst_len) {
  return hbcn_regions_overlap(src + src_off, src_len, dst + dst_off, dst_len);
}

/* LZ4 takes int capacities; a larger destination region is used only up to INT_MAX bytes. */
static int clamp_capacity(int64_t len) {
  return len > INT_MAX ? INT_MAX : (int) len;
}

/*
 * Fast compression state of the calling thread. LZ4_compress_default keeps its
 * 16 KiB state on the stack and clears all of it on every call, which costs more
 * than compressing a small input. A state kept per thread is reset only as far as
 * each input needs, with the same output. The C library allocates the
 * thread-local storage of this shared library when a thread first uses it, and
 * frees it when the thread exits.
 */
static __thread LZ4_stream_t thread_stream;
static __thread int thread_stream_ready;

static LZ4_stream_t *thread_stream_state(void) {
  if (!thread_stream_ready) {
    if (LZ4_initStream(&thread_stream, sizeof(thread_stream)) == NULL) {
      return NULL;
    }
    thread_stream_ready = 1;
  }
  return &thread_stream;
}

int32_t hbcn_lz4_max_compressed_length(int64_t src_len) {
  if (src_len < 0) {
    return HBCN_ERR_BOUNDS;
  }
  if (src_len > LZ4_MAX_INPUT_SIZE) {
    return HBCN_ERR_TOO_LARGE;
  }
  return LZ4_compressBound((int) src_len);
}

int32_t hbcn_lz4_compress(const uint8_t *src, int64_t src_cap, int64_t src_off, int64_t src_len,
                          uint8_t *dst, int64_t dst_cap, int64_t dst_off, int64_t dst_len) {
  int32_t rc = check_regions(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
  if (rc != 0) {
    return rc;
  }
  if (src_len > LZ4_MAX_INPUT_SIZE) {
    return HBCN_ERR_TOO_LARGE;
  }
  if (overlapping(src, src_off, src_len, dst, dst_off, dst_len)) {
    return HBCN_ERR_OVERLAP;
  }
  LZ4_stream_t *state = thread_stream_state();
  if (state == NULL) {
    return HBCN_ERR_INTERNAL;
  }
  int n = LZ4_compress_fast_extState_fastReset(state, (const char *) (src + src_off),
                                               (char *) (dst + dst_off), (int) src_len,
                                               clamp_capacity(dst_len), 1);
  return n > 0 ? n : HBCN_ERR_DST_TOO_SMALL;
}

int32_t hbcn_lz4hc_compress(const uint8_t *src, int64_t src_cap, int64_t src_off,
                            int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                            int64_t dst_len, int32_t level) {
  int32_t rc = check_regions(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
  if (rc != 0) {
    return rc;
  }
  if (level < HBCN_LZ4HC_LEVEL_MIN || level > HBCN_LZ4HC_LEVEL_MAX) {
    return HBCN_ERR_LEVEL;
  }
  if (src_len > LZ4_MAX_INPUT_SIZE) {
    return HBCN_ERR_TOO_LARGE;
  }
  if (overlapping(src, src_off, src_len, dst, dst_off, dst_len)) {
    return HBCN_ERR_OVERLAP;
  }
  int dst_capacity = clamp_capacity(dst_len);
  /*
   * LZ4_compress_HC also returns 0 when it cannot allocate its state. Tell the
   * two cases apart: with a destination of at least the bound, compression
   * cannot run out of space.
   */
  int n = LZ4_compress_HC((const char *) (src + src_off), (char *) (dst + dst_off),
                          (int) src_len, dst_capacity, level);
  if (n > 0) {
    return n;
  }
  return dst_capacity >= LZ4_compressBound((int) src_len) ? HBCN_ERR_INTERNAL
                                                           : HBCN_ERR_DST_TOO_SMALL;
}

int32_t hbcn_lz4_decompress(const uint8_t *src, int64_t src_cap, int64_t src_off,
                            int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                            int64_t dst_len) {
  int32_t rc = check_regions(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
  if (rc != 0) {
    return rc;
  }
  if (src_len > INT_MAX) {
    return HBCN_ERR_TOO_LARGE;
  }
  if (overlapping(src, src_off, src_len, dst, dst_off, dst_len)) {
    return HBCN_ERR_OVERLAP;
  }
  /* Only the bounded decoder is used. It never reads past src_len or writes past dst_len. */
  int n = LZ4_decompress_safe((const char *) (src + src_off), (char *) (dst + dst_off),
                              (int) src_len, clamp_capacity(dst_len));
  return n >= 0 ? n : HBCN_ERR_MALFORMED;
}
