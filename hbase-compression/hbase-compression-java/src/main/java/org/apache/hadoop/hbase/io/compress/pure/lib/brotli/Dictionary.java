/* Copyright 2015 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli Java decoder at
   https://github.com/google/brotli commit 717514a67b3f8abf53365d4471a102a60fff8ef5.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.nio.ByteBuffer;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * The static dictionary of RFC 7932: words of 4 to 24 bytes, grouped by length.
 * <p>
 * The words are unpacked from {@link DictionaryData} once, when this class is initialized, which
 * happens the first time a stream refers to the dictionary. They are held in a read only buffer and
 * their layout in arrays that are not exposed, so the dictionary cannot be changed or replaced.
 */
@InterfaceAudience.Private
final class Dictionary {
  static final int MIN_DICTIONARY_WORD_LENGTH = 4;
  static final int MAX_DICTIONARY_WORD_LENGTH = 31;

  /** The words, read only; readers use absolute positions only, so it can be shared. */
  private static final ByteBuffer DATA = DictionaryData.data();
  /** The offset in {@link #DATA} of the first word of each length. */
  private static final int[] OFFSETS = new int[MAX_DICTIONARY_WORD_LENGTH + 1];
  /** The number of words of each length, as a power of two, or 0 for lengths without words. */
  private static final int[] SIZE_BITS = new int[MAX_DICTIONARY_WORD_LENGTH + 1];

  static {
    final int[] sizeBits = DictionaryData.sizeBits();
    int pos = 0;
    for (int i = 0; i < sizeBits.length; ++i) {
      OFFSETS[i] = pos;
      final int bits = sizeBits[i];
      SIZE_BITS[i] = bits;
      if (bits != 0) {
        pos += i << bits;
      }
    }
    for (int i = sizeBits.length; i <= MAX_DICTIONARY_WORD_LENGTH; ++i) {
      OFFSETS[i] = pos;
    }
    if (pos != DATA.capacity()) {
      throw new IllegalStateException("Brotli dictionary layout does not match its data");
    }
  }

  /** The words, as a read only buffer; read it with absolute positions only. */
  static ByteBuffer getData() {
    return DATA;
  }

  /** The offset of the first word of the given length, from 0 to 31. */
  static int offset(int wordLength) {
    return OFFSETS[wordLength];
  }

  /** The number of words of the given length, from 0 to 31, as a power of two, or 0 if none. */
  static int sizeBits(int wordLength) {
    return SIZE_BITS[wordLength];
  }

  /** Non-instantiable. */
  private Dictionary() {
  }
}
