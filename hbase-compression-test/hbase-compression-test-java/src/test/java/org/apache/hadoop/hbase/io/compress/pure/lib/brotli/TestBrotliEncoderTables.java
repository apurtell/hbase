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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.MessageDigest;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks the tables of the Java encoder against the reference encoder they were taken from.
 */
@Tag(SmallTests.TAG)
public class TestBrotliEncoderTables {

  /**
   * The static dictionary hash table: its SHA-256 over the word indexes as 16-bit little-endian
   * values followed by the lengths is that of the reference tables, and every word is at the index
   * of the hash of its first four bytes or the index after it.
   */
  @Test
  public void testDictionaryHash() throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    for (int k = 0; k < DictionaryHash.SIZE; k++) {
      md.update((byte) DictionaryHash.WORDS[k]);
      md.update((byte) (DictionaryHash.WORDS[k] >> 8));
    }
    md.update(DictionaryHash.LENGTHS);
    StringBuilder sb = new StringBuilder();
    for (byte b : md.digest()) {
      sb.append(String.format("%02x", b & 0xff));
    }
    assertEquals("8dff92b020e954f9dc429c8b2aa011c221224fba6ac72de35693e00ebdb87417", sb.toString());
    int entries = 0;
    for (int k = 0; k < DictionaryHash.SIZE; k++) {
      int len = DictionaryHash.LENGTHS[k];
      if (len == 0) {
        assertEquals(0, DictionaryHash.WORDS[k]);
        continue;
      }
      entries++;
      assertTrue(len >= 4 && len <= 24, "length " + len);
      assertTrue(DictionaryHash.WORDS[k] < (1 << Dictionary.sizeBits(len)));
      int offset = Dictionary.offset(len) + len * DictionaryHash.WORDS[k];
      assertEquals(k >> 1, Hasher.hash14(Hasher.DICTIONARY_WORDS, offset), "entry " + k);
    }
    assertEquals(6031, entries);
  }
}
