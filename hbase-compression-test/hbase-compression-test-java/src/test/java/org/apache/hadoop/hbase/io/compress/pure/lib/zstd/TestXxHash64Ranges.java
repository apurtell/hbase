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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.apache.hadoop.hbase.io.compress.pure.TestAircompressorArrayRanges;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The byte array entry point of the Zstandard content checksum rejects the same ranges as the codec
 * entry points in {@link TestAircompressorArrayRanges}, and accepts a range that ends at the end of
 * its array. It is tested here because the class is visible only in its package.
 */
@Tag(SmallTests.TAG)
public class TestXxHash64Ranges {

  @Test
  public void testUpdate() {
    byte[] small = new byte[63];
    for (int[] range : TestAircompressorArrayRanges.outsideRanges()) {
      XxHash64 hash = new XxHash64();
      assertThrows(IndexOutOfBoundsException.class, () -> hash.update(small, range[0], range[1]),
        "offset " + range[0] + " length " + range[1]);
    }
    byte[] data = new byte[1000];
    for (int i = 0; i < data.length; i++) {
      data[i] = (byte) (i * 31 + 7);
    }
    byte[] padded = new byte[9 + data.length];
    System.arraycopy(data, 0, padded, 9, data.length);
    long expected = new XxHash64().update(data).hash();
    assertEquals(expected, new XxHash64().update(padded, 9, data.length).hash());
  }
}
