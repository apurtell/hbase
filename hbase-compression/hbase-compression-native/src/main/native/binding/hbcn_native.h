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
 * Common definitions for the plain C core of the HBase native compression
 * library.
 *
 * The C core is callable without a JVM. Every entry point takes each memory
 * region as an explicit (base pointer, capacity, offset, length) quadruple and
 * validates it before touching memory: the region used is
 * [base + offset, base + offset + length), and it must lie within
 * [base, base + capacity). A rejected call returns a negative status and
 * reads or writes nothing.
 *
 * The core is hidden in the shared library: only the JNI entry points and
 * JNI_OnUnload are exported.
 */
#ifndef HBCN_NATIVE_H
#define HBCN_NATIVE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Status codes. Every failure is negative; success values are >= 0. */
#define HBCN_ERR_NULL           (-1) /* a required pointer is NULL */
#define HBCN_ERR_BOUNDS         (-2) /* offset or length outside the region */
#define HBCN_ERR_TOO_LARGE      (-3) /* input larger than the codec accepts */
#define HBCN_ERR_DST_TOO_SMALL  (-4) /* compressed output did not fit */
#define HBCN_ERR_MALFORMED      (-5) /* corrupt or truncated input, or output larger than dst */
#define HBCN_ERR_LEVEL          (-6) /* compression level or parameter out of range */
#define HBCN_ERR_INTERNAL       (-7) /* allocation failure or other internal error */
#define HBCN_ERR_OVERLAP        (-8) /* source and destination regions overlap */

/*
 * Returns nonzero when [off, off + len) lies within [0, cap), with every value
 * non-negative. Written without overflow.
 */
static inline int hbcn_range_ok(int64_t cap, int64_t off, int64_t len) {
  return cap >= 0 && off >= 0 && len >= 0 && off <= cap && len <= cap - off;
}

/*
 * Returns nonzero when the regions [a, a + a_len) and [b, b + b_len) share a
 * byte. Both regions must already be validated. Empty regions overlap nothing.
 */
static inline int hbcn_regions_overlap(const uint8_t *a, int64_t a_len, const uint8_t *b,
                                       int64_t b_len) {
  uintptr_t pa = (uintptr_t) a;
  uintptr_t pb = (uintptr_t) b;
  if (a_len == 0 || b_len == 0) {
    return 0;
  }
  return pa < pb ? pb - pa < (uint64_t) a_len : pa - pb < (uint64_t) b_len;
}

/* Build id given at build time (the HBase version), NUL-terminated, static storage. */
const char *hbcn_build_id(void);

/* Human readable description of the build: build id and library versions. Static storage. */
const char *hbcn_build_info(void);

#ifdef __cplusplus
}
#endif

#endif /* HBCN_NATIVE_H */
