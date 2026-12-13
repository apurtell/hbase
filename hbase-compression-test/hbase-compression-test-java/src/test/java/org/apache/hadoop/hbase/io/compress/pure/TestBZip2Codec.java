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
package org.apache.hadoop.hbase.io.compress.pure;

import org.apache.hadoop.hbase.io.compress.CompressionTestBase;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// bzip2 is slower than the other codecs, so this runs as a medium test
@Tag(MediumTests.TAG)
public class TestBZip2Codec extends CompressionTestBase {

  @Test
  public void testBZip2CodecSmall() throws Exception {
    codecSmallTest(new BZip2Codec());
  }

  @Test
  public void testBZip2CodecLarge() throws Exception {
    codecLargeTest(new BZip2Codec(), 1.1); // poor compressability
    codecLargeTest(new BZip2Codec(), 2);
    codecLargeTest(new BZip2Codec(), 10); // very high compressability
  }

  @Test
  public void testBZip2CodecVeryLarge() throws Exception {
    codecVeryLargeTest(new BZip2Codec(), 3); // like text
  }
}
