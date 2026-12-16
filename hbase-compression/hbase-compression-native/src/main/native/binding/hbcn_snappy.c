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
#include "hbcn_snappy.h"

#include "hbcn_snappy_block.h"

typedef char hbcn_snappy_same_max_input[HBCN_SNAPPY_MAX_INPUT_SIZE == HBCN_SNAPPY_MAX_INPUT ? 1
                                                                                           : -1];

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

/*
 * Compression state of the calling thread: the hash table of the block
 * encoder (32 KiB), cleared as far as each fragment needs. The C library
 * allocates the thread-local storage of this shared library when a thread
 * first uses it, and frees it when the thread exits. Its address is taken
 * once per call and passed to the encoder, which never reaches thread-local
 * storage itself.
 */
static __thread hbcn_snappy_cstate thread_cstate;

int32_t hbcn_snappy_bound(int64_t src_len) {
  if (src_len < 0) {
    return HBCN_ERR_BOUNDS;
  }
  if (src_len > HBCN_SNAPPY_MAX_INPUT_SIZE) {
    return HBCN_ERR_TOO_LARGE;
  }
  return (int32_t) hbcn_snappy_max_compressed_length((size_t) src_len);
}

int32_t hbcn_snappy_compress(const uint8_t *src, int64_t src_cap, int64_t src_off,
                             int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                             int64_t dst_len) {
  int32_t rc = check_regions(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
  if (rc != 0) {
    return rc;
  }
  if (src_len > HBCN_SNAPPY_MAX_INPUT_SIZE) {
    return HBCN_ERR_TOO_LARGE;
  }
  if (overlapping(src, src_off, src_len, dst, dst_off, dst_len)) {
    return HBCN_ERR_OVERLAP;
  }
  int32_t n = hbcn_snappy_block_compress(&thread_cstate, src + src_off, (size_t) src_len,
                                         dst + dst_off, (size_t) dst_len);
  return n >= 0 ? n : HBCN_ERR_DST_TOO_SMALL;
}

int32_t hbcn_snappy_decompress(const uint8_t *src, int64_t src_cap, int64_t src_off,
                               int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                               int64_t dst_len) {
  int32_t rc = check_regions(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
  if (rc != 0) {
    return rc;
  }
  if (overlapping(src, src_off, src_len, dst, dst_off, dst_len)) {
    return HBCN_ERR_OVERLAP;
  }
  int32_t n = hbcn_snappy_block_decompress(src + src_off, (size_t) src_len, dst + dst_off,
                                           (size_t) dst_len);
  if (n >= 0) {
    return n;
  }
  return n == HBCN_SNAPPY_DST_TOO_SMALL ? HBCN_ERR_DST_TOO_SMALL : HBCN_ERR_MALFORMED;
}
