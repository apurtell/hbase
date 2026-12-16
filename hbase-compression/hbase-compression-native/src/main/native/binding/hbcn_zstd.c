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
#include "hbcn_zstd.h"

#include <limits.h>
#include <pthread.h>
#include <stdlib.h>

#include "zstd.h"
#include "zstd_errors.h"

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

/* Results are int32_t; a larger destination region is used only up to INT_MAX bytes. */
static size_t clamp_capacity(int64_t len) {
  return len > INT_MAX ? (size_t) INT_MAX : (size_t) len;
}

/*
 * The contexts of one thread. The compression context keeps the parameters it
 * was last given; they are set again only when a call asks for others.
 * generation is that of the key the contexts are registered under.
 */
typedef struct {
  ZSTD_CCtx *cctx;
  ZSTD_DCtx *dctx;
  int32_t level;
  int32_t flags;
  int configured;
  uint64_t generation;
} thread_contexts;

/*
 * The contexts of the calling thread are found through thread-local storage,
 * and registered under a key whose destructor frees them when the thread
 * exits, so threads that come and go leave nothing behind.
 *
 * hbcn_zstd_unload deletes the key, so no destructor in this library is left
 * registered with the C library, and advances the generation. The key is
 * created again by the next call that needs it; a thread whose contexts carry
 * an older generation registers them again under the new key before using
 * them. contexts_lock guards contexts_key, contexts_key_ready and changes to
 * contexts_generation; the fast path reads the generation without it.
 */
static pthread_mutex_t contexts_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_key_t contexts_key;
static int contexts_key_ready;
static uint64_t contexts_generation = 1;
static int64_t contexts_live;
static __thread thread_contexts *thread_ctx;

static void free_contexts(void *p) {
  thread_contexts *c = (thread_contexts *) p;
  ZSTD_freeCCtx(c->cctx);
  ZSTD_freeDCtx(c->dctx);
  free(c);
  __atomic_sub_fetch(&contexts_live, 1, __ATOMIC_RELAXED);
  thread_ctx = NULL;
}

/*
 * Registers the calling thread's contexts under the current key, creating the
 * key if there is none, and the contexts if c is NULL. Returns the contexts,
 * or NULL if the key or the contexts cannot be created.
 */
static thread_contexts *register_contexts(thread_contexts *c) {
  if (pthread_mutex_lock(&contexts_lock) != 0) {
    return NULL;
  }
  if (!contexts_key_ready) {
    contexts_key_ready = pthread_key_create(&contexts_key, free_contexts) == 0;
  }
  int ready = contexts_key_ready;
  pthread_key_t key = contexts_key;
  uint64_t generation = contexts_generation;
  pthread_mutex_unlock(&contexts_lock);
  if (!ready) {
    return NULL;
  }
  int created = c == NULL;
  if (created) {
    c = (thread_contexts *) calloc(1, sizeof(*c));
    if (c == NULL) {
      return NULL;
    }
  }
  if (pthread_setspecific(key, c) != 0) {
    if (created) {
      free(c);
    }
    return NULL;
  }
  if (created) {
    __atomic_add_fetch(&contexts_live, 1, __ATOMIC_RELAXED);
  }
  c->generation = generation;
  thread_ctx = c;
  return c;
}

/* Returns the contexts of the calling thread, or NULL if they cannot be allocated. */
static thread_contexts *contexts(void) {
  thread_contexts *c = thread_ctx;
  if (c != NULL && c->generation == __atomic_load_n(&contexts_generation, __ATOMIC_RELAXED)) {
    return c;
  }
  return register_contexts(c);
}

void hbcn_zstd_unload(void) {
  if (pthread_mutex_lock(&contexts_lock) != 0) {
    return;
  }
  if (contexts_key_ready) {
    pthread_key_delete(contexts_key);
    contexts_key_ready = 0;
    __atomic_store_n(&contexts_generation, contexts_generation + 1, __ATOMIC_RELAXED);
  }
  pthread_mutex_unlock(&contexts_lock);
  /* No key holds the calling thread's contexts now: free them here, not at thread exit. */
  thread_contexts *c = thread_ctx;
  if (c != NULL) {
    free_contexts(c);
  }
}

int64_t hbcn_zstd_live_contexts(void) {
  return __atomic_load_n(&contexts_live, __ATOMIC_RELAXED);
}

/* Sets every parameter a compression call depends on. Returns 0, or a negative status. */
static int32_t configure(thread_contexts *c, int32_t level, int32_t flags) {
  ZSTD_CCtx *cctx = c->cctx;
  c->configured = 0;
  if (ZSTD_isError(ZSTD_CCtx_reset(cctx, ZSTD_reset_session_and_parameters))
      || ZSTD_isError(ZSTD_CCtx_setParameter(cctx, ZSTD_c_compressionLevel, level))
      || ZSTD_isError(ZSTD_CCtx_setParameter(cctx, ZSTD_c_checksumFlag,
                                             (flags & HBCN_ZSTD_FLAG_CHECKSUM) != 0))
      || ZSTD_isError(ZSTD_CCtx_setParameter(cctx, ZSTD_c_contentSizeFlag, 1))
      || ZSTD_isError(ZSTD_CCtx_setParameter(cctx, ZSTD_c_dictIDFlag, 0))) {
    return HBCN_ERR_INTERNAL;
  }
  c->level = level;
  c->flags = flags;
  c->configured = 1;
  return 0;
}

int32_t hbcn_zstd_max_compressed_length(int64_t src_len) {
  if (src_len < 0) {
    return HBCN_ERR_BOUNDS;
  }
  if (src_len > HBCN_ZSTD_MAX_INPUT_SIZE) {
    return HBCN_ERR_TOO_LARGE;
  }
  return (int32_t) ZSTD_COMPRESSBOUND((size_t) src_len);
}

int32_t hbcn_zstd_compress(const uint8_t *src, int64_t src_cap, int64_t src_off, int64_t src_len,
                           uint8_t *dst, int64_t dst_cap, int64_t dst_off, int64_t dst_len,
                           int32_t level, int32_t flags) {
  int32_t rc = check_regions(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
  if (rc != 0) {
    return rc;
  }
  if (level < HBCN_ZSTD_LEVEL_MIN || level > HBCN_ZSTD_LEVEL_MAX
      || (flags & ~HBCN_ZSTD_FLAGS_ALL) != 0) {
    return HBCN_ERR_LEVEL;
  }
  if (src_len > HBCN_ZSTD_MAX_INPUT_SIZE) {
    return HBCN_ERR_TOO_LARGE;
  }
  if (overlapping(src, src_off, src_len, dst, dst_off, dst_len)) {
    return HBCN_ERR_OVERLAP;
  }
  thread_contexts *c = contexts();
  if (c == NULL) {
    return HBCN_ERR_INTERNAL;
  }
  if (c->cctx == NULL && (c->cctx = ZSTD_createCCtx()) == NULL) {
    return HBCN_ERR_INTERNAL;
  }
  if (!c->configured || c->level != level || c->flags != flags) {
    rc = configure(c, level, flags);
    if (rc != 0) {
      return rc;
    }
  }
  /* Resets the session, keeping the parameters, before compressing: every frame starts afresh. */
  size_t n = ZSTD_compress2(c->cctx, dst + dst_off, clamp_capacity(dst_len), src + src_off,
                            (size_t) src_len);
  if (!ZSTD_isError(n)) {
    return (int32_t) n;
  }
  if (ZSTD_getErrorCode(n) == ZSTD_error_dstSize_tooSmall) {
    return HBCN_ERR_DST_TOO_SMALL;
  }
  /* Any other failure: set every parameter again on the next call. */
  c->configured = 0;
  return HBCN_ERR_INTERNAL;
}

int32_t hbcn_zstd_decompress(const uint8_t *src, int64_t src_cap, int64_t src_off,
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
  thread_contexts *c = contexts();
  if (c == NULL) {
    return HBCN_ERR_INTERNAL;
  }
  if (c->dctx == NULL && (c->dctx = ZSTD_createDCtx()) == NULL) {
    return HBCN_ERR_INTERNAL;
  }
  /*
   * One-shot decoding into the destination region: each frame is decoded from
   * a reset state, no window is allocated, and output beyond dst_len fails.
   */
  size_t n = ZSTD_decompressDCtx(c->dctx, dst + dst_off, clamp_capacity(dst_len), src + src_off,
                                 (size_t) src_len);
  if (!ZSTD_isError(n)) {
    return (int32_t) n;
  }
  return ZSTD_getErrorCode(n) == ZSTD_error_memory_allocation ? HBCN_ERR_INTERNAL
                                                              : HBCN_ERR_MALFORMED;
}
