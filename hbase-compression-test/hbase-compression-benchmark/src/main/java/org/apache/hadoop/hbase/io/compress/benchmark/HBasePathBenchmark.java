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
package org.apache.hadoop.hbase.io.compress.benchmark;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import org.apache.yetus.audience.InterfaceAudience;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Throughput through HBase's own call paths, with a given codec class configured for the algorithm.
 * One operation handles the whole input: one HFile block, all values of the WAL input, or one RPC
 * cell block. See {@link HBasePath}.
 */
@InterfaceAudience.Private
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@SuppressWarnings("checkstyle:VisibilityModifier")
public class HBasePathBenchmark {

  @Param({ "SNAPPY" })
  public String algorithm;

  @Param({ "JAVA" })
  public String impl;

  @Param({ "BLOCK_KV" })
  public String input;

  /** The tier of the Java codecs, or {@link Tiers#DEFAULT}. */
  @Param({ Tiers.DEFAULT })
  public String tier;

  /**
   * How many distinct inputs of the class an operation goes through, see {@link Inputs#variants}.
   * With one, the default, an operation handles the one input.
   */
  @Param({ "1" })
  public int variants;

  private HBasePath path;
  private boolean canCompress;

  @Setup(Level.Trial)
  public void setup() throws Exception {
    Tiers.force(tier);
    Algo algo = Algo.valueOf(algorithm);
    Impl i = Impl.valueOf(impl);
    path = HBasePath.open(algo, i, InputClass.valueOf(input), variants);
    canCompress = HBasePath.canCompress(algo, i);
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    path.close();
  }

  @Benchmark
  public int compress() throws IOException {
    if (!canCompress) {
      throw new UnsupportedOperationException(impl + " cannot compress " + algorithm);
    }
    return path.compress();
  }

  @Benchmark
  public int decompress() throws IOException {
    return path.decompress();
  }
}
