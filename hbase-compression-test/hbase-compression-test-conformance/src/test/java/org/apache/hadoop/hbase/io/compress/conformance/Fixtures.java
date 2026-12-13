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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Reading of the committed fixtures, the manifests and golden vectors under {@code conformance/} in
 * the test resources, and the location for regenerated ones.
 */
final class Fixtures {

  /** The license header every manifest starts with, as comment lines. */
  static final String HEADER = "# Licensed to the Apache Software Foundation (ASF) under one\n"
    + "# or more contributor license agreements.  See the NOTICE file\n"
    + "# distributed with this work for additional information\n"
    + "# regarding copyright ownership.  The ASF licenses this file\n"
    + "# to you under the Apache License, Version 2.0 (the\n"
    + "# \"License\"); you may not use this file except in compliance\n"
    + "# with the License.  You may obtain a copy of the License at\n" + "#\n"
    + "#     http://www.apache.org/licenses/LICENSE-2.0\n" + "#\n"
    + "# Unless required by applicable law or agreed to in writing, software\n"
    + "# distributed under the License is distributed on an \"AS IS\" BASIS,\n"
    + "# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.\n"
    + "# See the License for the specific language governing permissions and\n"
    + "# limitations under the License.\n";

  private Fixtures() {
  }

  /** The bytes of a test resource, or null if there is none. */
  static byte[] resource(String path) {
    try (InputStream in = Fixtures.class.getResourceAsStream(path)) {
      if (in == null) {
        return null;
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[65536];
      int n;
      while ((n = in.read(buf)) > 0) {
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The non-comment, non-empty lines of a manifest resource, split at tabs, or null. */
  static List<String[]> manifest(String path) {
    byte[] b = resource(path);
    if (b == null) {
      return null;
    }
    List<String[]> rows = new ArrayList<>();
    for (String line : new String(b, StandardCharsets.UTF_8).split("\n")) {
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      rows.add(line.split("\t", -1));
    }
    return rows;
  }

  /** The directory of the reports and scratch files, under the build directory. */
  static Path reportDir() {
    String dir = System.getProperty("conformance.report.dir");
    return Paths.get(dir == null || dir.isEmpty() ? "target/conformance" : dir);
  }

  /**
   * Where tests write regenerated fixtures: the directory given by the system property
   * {@code conformance.export.dir}, or {@code target/conformance/export}.
   */
  static Path exportDir() {
    String dir = System.getProperty("conformance.export.dir");
    if (dir == null || dir.isEmpty()) {
      return reportDir().resolve("export");
    }
    return Paths.get(dir);
  }
}
