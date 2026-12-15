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

import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.junit.jupiter.api.Tag;

/**
 * The live conformance matrix for BROTLI. See {@link Codecs} for the codecs and {@link Surface} for
 * the surfaces. The Java codec writes and reads; the existing codec, HBase's Brotli4j codec, needs
 * Brotli4j's native library, and where it does not load its cells are skipped.
 */
@Tag(MediumTests.TAG)
public class TestBrotliConformance extends ConformanceTestBase {

  @Override
  protected Algo algo() {
    return Algo.BROTLI;
  }

  @Override
  protected int order() {
    return 6;
  }
}
