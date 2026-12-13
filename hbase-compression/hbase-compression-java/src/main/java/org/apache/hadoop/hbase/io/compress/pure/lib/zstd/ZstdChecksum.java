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
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.readLE32;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdCompressInternal.readLE64;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * XXH64 over a byte array, as used for the Zstandard frame content checksum (the low 32 bits of
 * XXH64 with seed 0). Written for byte arrays with explicit little-endian access.
 */
@InterfaceAudience.Private
final class ZstdChecksum {

  private static final long PRIME64_1 = 0x9E3779B185EBCA87L;
  private static final long PRIME64_2 = 0xC2B2AE3D27D4EB4FL;
  private static final long PRIME64_3 = 0x165667B19E3779F9L;
  private static final long PRIME64_4 = 0x85EBCA77C2B2AE63L;
  private static final long PRIME64_5 = 0x27D4EB2F165667C5L;

  private ZstdChecksum() {
  }

  static long xxh64(long seed, byte[] b, int off, int len) {
    int p = off;
    final int end = off + len;
    long h;
    if (len >= 32) {
      final int limit = end - 32;
      long v1 = seed + PRIME64_1 + PRIME64_2;
      long v2 = seed + PRIME64_2;
      long v3 = seed;
      long v4 = seed - PRIME64_1;
      do {
        v1 = round(v1, readLE64(b, p));
        v2 = round(v2, readLE64(b, p + 8));
        v3 = round(v3, readLE64(b, p + 16));
        v4 = round(v4, readLE64(b, p + 24));
        p += 32;
      } while (p <= limit);
      h = Long.rotateLeft(v1, 1) + Long.rotateLeft(v2, 7) + Long.rotateLeft(v3, 12)
        + Long.rotateLeft(v4, 18);
      h = mergeRound(h, v1);
      h = mergeRound(h, v2);
      h = mergeRound(h, v3);
      h = mergeRound(h, v4);
    } else {
      h = seed + PRIME64_5;
    }
    h += len;
    while (p + 8 <= end) {
      long k1 = round(0, readLE64(b, p));
      h ^= k1;
      h = Long.rotateLeft(h, 27) * PRIME64_1 + PRIME64_4;
      p += 8;
    }
    if (p + 4 <= end) {
      h ^= (readLE32(b, p) & 0xFFFFFFFFL) * PRIME64_1;
      h = Long.rotateLeft(h, 23) * PRIME64_2 + PRIME64_3;
      p += 4;
    }
    while (p < end) {
      h ^= (b[p] & 0xFFL) * PRIME64_5;
      h = Long.rotateLeft(h, 11) * PRIME64_1;
      p++;
    }
    h ^= h >>> 33;
    h *= PRIME64_2;
    h ^= h >>> 29;
    h *= PRIME64_3;
    h ^= h >>> 32;
    return h;
  }

  private static long round(long acc, long input) {
    acc += input * PRIME64_2;
    acc = Long.rotateLeft(acc, 31);
    return acc * PRIME64_1;
  }

  private static long mergeRound(long acc, long val) {
    val = round(0, val);
    acc ^= val;
    return acc * PRIME64_1 + PRIME64_4;
  }
}
