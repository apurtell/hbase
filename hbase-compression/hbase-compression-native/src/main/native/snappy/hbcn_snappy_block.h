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
 * Snappy raw format ("block") decoder written for HBase, in C.
 *
 * The format: the uncompressed length as a little-endian base 128 varint,
 * then elements, each a tag byte whose low two bits give its kind:
 *   00  literal; length - 1 in the high six bits, or, for 60 to 63 there, in
 *       the following 1 to 4 little-endian bytes; then the literal bytes
 *   01  copy of 4 to 11 bytes (length - 4 in bits 2 to 4) at an offset of
 *       11 bits (bits 8 to 10 in the tag's high three bits, then one byte)
 *   10  copy of 1 to 64 bytes (length - 1 in the high six bits) at an offset
 *       given in the following two little-endian bytes
 *   11  the same with a four byte offset
 * A copy repeats the bytes from offset bytes back in the decoded output, and
 * may overlap the bytes it writes.
 *
 * The decoder accepts and rejects exactly the blocks HBase's Java decoder does
 * (org.apache.hadoop.hbase.io.compress.pure.lib.snappy): the length must fit
 * a non-negative 32-bit int (a fifth length byte contributes its low four bits
 * and must not have its high bit set), every element must lie within the input
 * and the declared length, every copy offset must be between 1 and the number
 * of bytes decoded so far, and the elements must decode to exactly the declared
 * length.
 */
#ifndef HBCN_SNAPPY_BLOCK_H
#define HBCN_SNAPPY_BLOCK_H

#include <stddef.h>
#include <stdint.h>

/* Status codes of the block functions; successes are >= 0. */
#define HBCN_SNAPPY_MALFORMED     (-1) /* corrupt or truncated input */
#define HBCN_SNAPPY_DST_TOO_SMALL (-2) /* the declared length is larger than the output */

/*
 * Reads the uncompressed length at the start of a block of src_len bytes.
 * Returns it (0 to INT32_MAX), or HBCN_SNAPPY_MALFORMED. Reads only
 * [src, src + src_len).
 */
int64_t hbcn_snappy_uncompressed_length(const uint8_t *src, size_t src_len);

/*
 * Decodes the block [src, src + src_len) into [dst, dst + dst_cap). Returns
 * the decoded length, which is the length the block declares, or a negative
 * status. The declared length is checked against dst_cap before anything is
 * written; a block that declares more than dst_cap bytes is rejected with
 * HBCN_SNAPPY_DST_TOO_SMALL and nothing is written. Otherwise only
 * [dst, dst + declared length) is written, also when the block is malformed,
 * and only [src, src + src_len) is read. The two regions must not overlap.
 */
int32_t hbcn_snappy_block_decompress(const uint8_t *src, size_t src_len, uint8_t *dst,
                                     size_t dst_cap);

/* Largest input the encoder takes: its compressed bound still fits a non-negative int32. */
#define HBCN_SNAPPY_MAX_INPUT 0x6DB6DB00

/* log2 of the entries of the encoder's hash table. */
#define HBCN_SNAPPY_TABLE_BITS 14

/*
 * Encoder state: the hash table of 16-bit positions within a fragment, reused
 * from call to call by one thread and cleared as far as each fragment needs.
 */
typedef struct {
  uint16_t table[1u << HBCN_SNAPPY_TABLE_BITS];
} hbcn_snappy_cstate;

/* The output size the encoder requires for src_len bytes of input: 32 + n + n / 6. */
size_t hbcn_snappy_max_compressed_length(size_t src_len);

/*
 * Encodes [src, src + src_len) into [dst, dst + dst_cap) as one Snappy block,
 * which every Snappy decoder reads. Returns the compressed length, or
 * HBCN_SNAPPY_DST_TOO_SMALL, writing nothing, when src_len is above
 * HBCN_SNAPPY_MAX_INPUT or dst_cap is below
 * hbcn_snappy_max_compressed_length(src_len). Reads only the input region and
 * writes only the output region; the two must not overlap. The output depends
 * only on the input.
 */
int32_t hbcn_snappy_block_compress(hbcn_snappy_cstate *state, const uint8_t *src, size_t src_len,
                                   uint8_t *dst, size_t dst_cap);

#endif /* HBCN_SNAPPY_BLOCK_H */
