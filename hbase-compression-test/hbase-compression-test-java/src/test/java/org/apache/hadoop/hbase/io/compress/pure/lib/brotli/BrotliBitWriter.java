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
package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.util.Arrays;
import java.util.TreeSet;

/**
 * Writes Brotli streams (RFC 7932) element by element, for tests that need streams of a chosen
 * structure: window sizes, metadata and uncompressed meta-blocks, and compressed meta-blocks with
 * chosen prefix codes and context maps. Bits are written least significant first, as the format
 * packs them. The writer checks nothing: the caller decides whether the stream is valid.
 */
final class BrotliBitWriter {

  /** The order in which the code lengths of the code length alphabet are written (section 3.5). */
  private static final int[] CODE_LENGTH_CODE_ORDER =
    { 1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15 };

  private byte[] buf = new byte[256];
  private int bitCount;

  /** Writes the low {@code n} bits of {@code value}, least significant first. */
  BrotliBitWriter bits(int n, int value) {
    for (int i = 0; i < n; i++) {
      int index = bitCount >>> 3;
      if (index >= buf.length) {
        buf = Arrays.copyOf(buf, buf.length * 2);
      }
      if (((value >>> i) & 1) != 0) {
        buf[index] |= (byte) (1 << (bitCount & 7));
      }
      bitCount++;
    }
    return this;
  }

  /** Writes zero bits up to the next byte boundary. */
  BrotliBitWriter alignToByte() {
    while ((bitCount & 7) != 0) {
      bits(1, 0);
    }
    return this;
  }

  /** Writes bytes at a byte boundary. */
  BrotliBitWriter bytes(byte[] b) {
    if ((bitCount & 7) != 0) {
      throw new IllegalStateException("not at a byte boundary");
    }
    int index = bitCount >>> 3;
    if (index + b.length > buf.length) {
      buf = Arrays.copyOf(buf, Math.max(buf.length * 2, index + b.length));
    }
    System.arraycopy(b, 0, buf, index, b.length);
    bitCount += 8 * b.length;
    return this;
  }

  /** The stream written so far, its last byte padded with zero bits. */
  byte[] toByteArray() {
    return Arrays.copyOf(buf, (bitCount + 7) >>> 3);
  }

  /** The stream header for a window of 2^lgwin - 16 bytes, lgwin from 10 to 24 (section 9.1). */
  BrotliBitWriter windowBits(int lgwin) {
    if (lgwin == 16) {
      return bits(1, 0);
    }
    if (lgwin > 17) {
      return bits(1, 1).bits(3, lgwin - 17);
    }
    if (lgwin == 17) {
      return bits(1, 1).bits(3, 0).bits(3, 0);
    }
    return bits(1, 1).bits(3, 0).bits(3, lgwin - 8);
  }

  /** A number from 0 to 255 in the variable length code of section 9.2. */
  BrotliBitWriter varLenUint8(int v) {
    if (v == 0) {
      return bits(1, 0);
    }
    int n = 31 - Integer.numberOfLeadingZeros(v);
    return bits(1, 1).bits(3, n).bits(n, v - (1 << n));
  }

  /**
   * The header of a meta-block of {@code mlen} bytes, 1 to 2^24, with the fewest nibbles for its
   * length. ISUNCOMPRESSED is written only for a meta-block that is not the last.
   */
  BrotliBitWriter metaBlockHeader(boolean last, int mlen, boolean uncompressed) {
    bits(1, last ? 1 : 0);
    if (last) {
      bits(1, 0);
    }
    int nibbles = mlen - 1 < 1 << 16 ? 4 : mlen - 1 < 1 << 20 ? 5 : 6;
    bits(2, nibbles - 4).bits(4 * nibbles, mlen - 1);
    if (!last) {
      bits(1, uncompressed ? 1 : 0);
    }
    return this;
  }

  /** The last, empty, meta-block. */
  BrotliBitWriter lastEmptyMetaBlock() {
    return bits(1, 1).bits(1, 1);
  }

  /** A meta-block, not the last, that holds the bytes uncompressed; at least one byte. */
  BrotliBitWriter uncompressedMetaBlock(byte[] data) {
    return metaBlockHeader(false, data.length, true).alignToByte().bytes(data);
  }

  /** A metadata block (section 9.2) of the given bytes, with the fewest length bytes. */
  BrotliBitWriter metadataBlock(byte[] data) {
    bits(1, 0).bits(2, 3).bits(1, 0);
    int len = data.length;
    if (len == 0) {
      bits(2, 0);
    } else {
      int skipBytes = len - 1 < 1 << 8 ? 1 : len - 1 < 1 << 16 ? 2 : 3;
      bits(2, skipBytes);
      for (int i = 0; i < skipBytes; i++) {
        bits(8, (len - 1) >>> (8 * i));
      }
    }
    return alignToByte().bytes(data);
  }

  /**
   * A simple prefix code (section 3.4) of one to four distinct symbols of an alphabet of the given
   * size. Their code lengths are those the format gives them, in the order written; four symbols
   * get two bits each.
   */
  PrefixCode simplePrefixCode(int alphabetSize, int... symbols) {
    bits(2, 1).bits(2, symbols.length - 1);
    int maxBits = 32 - Integer.numberOfLeadingZeros(alphabetSize - 1);
    for (int s : symbols) {
      bits(maxBits, s);
    }
    if (symbols.length == 4) {
      bits(1, 0);
    }
    int[] lengths = new int[alphabetSize];
    if (symbols.length > 1) {
      int[] byOrder = symbols.length == 2 ? new int[] { 1, 1 }
        : symbols.length == 3 ? new int[] { 1, 2, 2 }
        : new int[] { 2, 2, 2, 2 };
      for (int i = 0; i < symbols.length; i++) {
        lengths[symbols[i]] = byOrder[i];
      }
    }
    return new PrefixCode(lengths, symbols.length == 1);
  }

  /**
   * A complex prefix code (section 3.5) with the given code lengths, which must form a complete
   * code of at least two symbols. Each code length is written with its own symbol of the code
   * length alphabet; repeat codes are not used.
   */
  PrefixCode complexPrefixCode(int[] lengths) {
    int last = lengths.length - 1;
    while (lengths[last] == 0) {
      last--;
    }
    TreeSet<Integer> values = new TreeSet<>();
    for (int i = 0; i <= last; i++) {
      values.add(lengths[i]);
    }
    // A complete code over the code length values used, of lengths b - 1 and b
    int[] clcl = new int[18];
    int k = values.size();
    int b = 32 - Integer.numberOfLeadingZeros(k - 1);
    int shorter = (1 << b) - k;
    int i = 0;
    for (int v : values) {
      clcl[v] = k == 1 ? 1 : i < shorter ? b - 1 : b;
      i++;
    }
    bits(2, 0);
    int space = 32;
    for (int idx : CODE_LENGTH_CODE_ORDER) {
      int v = clcl[idx];
      writeCodeLengthCodeLength(v);
      if (v != 0) {
        space -= 32 >> v;
        if (space <= 0) {
          break;
        }
      }
    }
    PrefixCode clc = new PrefixCode(clcl, k == 1);
    for (int s = 0; s <= last; s++) {
      clc.write(this, lengths[s]);
    }
    return new PrefixCode(lengths, false);
  }

  /** A code length of the code length alphabet, in the fixed code of section 3.5. */
  private void writeCodeLengthCodeLength(int v) {
    switch (v) {
      case 0:
        bits(2, 0);
        break;
      case 1:
        bits(4, 7);
        break;
      case 2:
        bits(3, 3);
        break;
      case 3:
        bits(2, 2);
        break;
      case 4:
        bits(2, 1);
        break;
      case 5:
        bits(4, 15);
        break;
      default:
        throw new IllegalArgumentException("code length code length " + v);
    }
  }

  /** A prefix code with its canonical codes (section 3.2), for writing symbols. */
  static final class PrefixCode {
    final int[] lengths;
    final int[] codes;
    /** A code of one symbol, which takes no bits. */
    final boolean single;

    PrefixCode(int[] lengths, boolean single) {
      this.lengths = lengths;
      this.single = single;
      this.codes = new int[lengths.length];
      int[] count = new int[16];
      for (int l : lengths) {
        if (l > 0) {
          count[l]++;
        }
      }
      int[] next = new int[16];
      int code = 0;
      for (int len = 1; len < 16; len++) {
        code = (code + count[len - 1]) << 1;
        next[len] = code;
      }
      for (int s = 0; s < lengths.length; s++) {
        int len = lengths[s];
        if (len > 0) {
          codes[s] = Integer.reverse(next[len]++) >>> (32 - len);
        }
      }
    }

    void write(BrotliBitWriter w, int symbol) {
      if (!single) {
        if (lengths[symbol] == 0) {
          throw new IllegalArgumentException("symbol " + symbol + " has no code");
        }
        w.bits(lengths[symbol], codes[symbol]);
      }
    }
  }
}
