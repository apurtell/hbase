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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Kind;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Plan;
import org.apache.hadoop.hbase.io.compress.conformance.GoldenVectors.Vector;
import org.apache.hadoop.hbase.io.encoding.DataBlockEncoding;

/**
 * Golden vectors written by Hadoop's native ZStandardCodec, which writes plain Zstandard frames:
 * codec streams at several levels, small HFiles, and a WAL with value compression, written as
 * {@link GoldenVectors} writes its vectors. They are kept apart from the other golden vectors, in
 * {@code conformance/golden/hadoop-zstd/} with their own manifest, because they can only be
 * generated where the Hadoop native library with Zstandard is loaded, and so that the Java codec is
 * checked against Hadoop's output on every host, native or not. {@link HadoopZstdGoldenGenerator}
 * writes them; {@link TestHadoopZstdGolden} reads them.
 */
final class HadoopZstdGolden {

  /** The directory of these vectors, under the golden vector directory. */
  static final String SUBDIR = "hadoop-zstd/";
  static final String DIR = GoldenVectors.DIR + SUBDIR;
  static final String MANIFEST = DIR + "manifest.tsv";

  /** The codec stream items written at the default level, 3. */
  static final List<String> STREAM_ITEMS = GoldenVectors.STREAM_ITEMS;

  /** The levels also written, one from each end of the range and the highest. */
  static final List<String> LEVEL_PRODUCERS = Arrays.asList("hadoop@1", "hadoop@19", "hadoop@22");

  /** The codec stream items written at the other levels. */
  static final List<String> LEVEL_ITEMS = Arrays.asList("mixed-4096", "text-hbase-default");

  private HadoopZstdGolden() {
  }

  /** Whether the codec is one of the producers of these vectors. */
  static boolean isProducer(CodecSpec c) {
    return c.getAlgo() == Algo.ZSTD
      && c.getClassName().equals("org.apache.hadoop.io.compress.ZStandardCodec");
  }

  /** Every vector, whether or not Hadoop's native Zstandard is loaded here. */
  static List<Plan> plans() {
    List<Plan> plans = new ArrayList<>();
    CodecSpec hadoop = Codecs.get(Algo.ZSTD, "hadoop");
    for (String item : STREAM_ITEMS) {
      plans.add(new Plan(Algo.ZSTD, Kind.STREAM, hadoop, Surface.STREAM, item, null, false));
    }
    for (String item : GoldenVectors.SMALL_BUFFER_ITEMS) {
      plans.add(
        new Plan(Algo.ZSTD, Kind.STREAM, hadoop, Surface.STREAM_BUFFER_64K, item, null, false));
    }
    for (String id : LEVEL_PRODUCERS) {
      CodecSpec c = Codecs.get(Algo.ZSTD, id);
      for (String item : LEVEL_ITEMS) {
        plans.add(new Plan(Algo.ZSTD, Kind.STREAM, c, Surface.STREAM, item, null, false));
      }
    }
    plans.add(
      new Plan(Algo.ZSTD, Kind.HFILE, hadoop, null, "none-tags", DataBlockEncoding.NONE, true));
    plans.add(new Plan(Algo.ZSTD, Kind.HFILE, hadoop, null, "fast-diff",
      DataBlockEncoding.FAST_DIFF, false));
    plans.add(new Plan(Algo.ZSTD, Kind.WAL, hadoop, null, "values", null, true));
    return plans;
  }

  /** The path of a vector under the golden vector directory. */
  static String path(Plan p) {
    return SUBDIR + p.path();
  }

  /** The committed vectors, or an empty list if there is no manifest. */
  static List<Vector> committed() {
    List<String[]> rows = Fixtures.manifest(MANIFEST);
    List<Vector> list = new ArrayList<>();
    if (rows != null) {
      for (String[] r : rows) {
        list.add(new Vector(r));
      }
    }
    return list;
  }

  /** The plan a committed vector was produced from. */
  static Plan plan(Vector v) {
    for (Plan p : plans()) {
      if (path(p).equals(v.path)) {
        return p;
      }
    }
    throw new IllegalStateException("No plan for committed vector " + v.path);
  }

  /** A manifest row, with the path under the golden vector directory. */
  static String row(Plan p, byte[] plain, byte[] vector) {
    String row = GoldenVectors.row(p, plain, vector);
    return row.substring(0, row.lastIndexOf('\t') + 1) + path(p);
  }

  static byte[] bytes(Vector v) {
    return Fixtures.resource(GoldenVectors.DIR + v.path);
  }
}
