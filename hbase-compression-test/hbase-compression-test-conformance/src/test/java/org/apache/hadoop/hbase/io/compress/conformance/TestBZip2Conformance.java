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
package org.apache.hadoop.hbase.io.compress.conformance;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The live conformance matrix for BZIP2. See {@link Codecs} for the codecs and {@link Surface} for
 * the surfaces. Also checks the declared limitation of Hadoop's pure Java bzip2, and measures, for
 * the report, whether the Java codec's output is byte for byte that of Hadoop's codecs.
 */
@Tag(MediumTests.TAG)
public class TestBZip2Conformance extends ConformanceTestBase {

  /** The items over which byte identity is measured. */
  static final List<String> IDENTITY_ITEMS = Arrays.asList("one-byte", "mixed-4096", "zeros-300k",
    "byte-0x61-100k", "text-hbase-default", "hfile-block-tags", "bzip2-runs-256k",
    "bzip2-small-9999", "bzip2-block1-99981", "bzip2-block9-899981");

  @Override
  protected Algo algo() {
    return Algo.BZIP2;
  }

  @Override
  protected int order() {
    return 5;
  }

  /**
   * The matrix declares Hadoop's pure Java bzip2 not applicable on the surfaces that take codecs
   * through {@code Compression.Algorithm}. This checks that the reason still holds.
   */
  @Test
  public void testHadoopJavaLimitationHolds() {
    CodecSpec hadoopJava = Codecs.get(Algo.BZIP2, "hadoop-java");
    Compression.Algorithm algorithm = Compression.Algorithm.BZIP2;
    algorithm.reload(hadoopJava.conf(Surface.HFILE_BLOCK, true));
    assertThrows(UnsupportedOperationException.class, algorithm::getCompressor);
    assertThrows(UnsupportedOperationException.class, algorithm::getDecompressor);
  }

  /**
   * Measures whether the Java codec writes the same bytes as Hadoop's pure Java codec, and as the
   * native codec when it is loaded, and records the result in the report. Nothing is asserted: the
   * bzip2 format allows encoders to differ, and readers do not depend on it.
   */
  @Test
  public void testMeasureByteIdentity() throws IOException {
    CodecSpec java = Codecs.get(Algo.BZIP2, "java");
    List<CodecSpec> others = new ArrayList<>();
    others.add(Codecs.get(Algo.BZIP2, "hadoop-java"));
    CodecSpec hadoopNative = Codecs.get(Algo.BZIP2, "hadoop-native");
    if (hadoopNative.unavailableReason() == null) {
      others.add(hadoopNative);
    } else {
      report().note(
        "Byte identity with hadoop-native not measured: " + hadoopNative.unavailableReason() + ".");
    }
    Surface.Pass javaPass = new Surface.Pass(java, Surface.STREAM, true);
    for (CodecSpec other : others) {
      Surface.Pass otherPass = new Surface.Pass(other, Surface.STREAM, true);
      List<String> same = new ArrayList<>();
      List<String> differ = new ArrayList<>();
      for (String name : IDENTITY_ITEMS) {
        Corpus.Item item = Corpus.get(name);
        byte[] a = Surface.STREAM.compress(javaPass, item)[0];
        byte[] b = Surface.STREAM.compress(otherPass, item)[0];
        (Arrays.equals(a, b) ? same : differ).add(name);
      }
      report().note("Byte identity of java (block size 9) with " + other.getId() + ": "
        + same.size() + " of " + IDENTITY_ITEMS.size() + " items identical"
        + (same.isEmpty() ? "" : " (" + String.join(", ", same) + ")")
        + (differ.isEmpty() ? "" : "; differ: " + String.join(", ", differ)) + ".");
    }
  }
}
