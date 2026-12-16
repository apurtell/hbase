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
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Writes the benchmark inputs to files, for benchmarks outside the JVM such as the native library's
 * C harness. For each input class and variant i it writes {@code <CLASS>.<i>.bin}, the bytes, and
 * {@code <CLASS>.<i>.bounds}, the record boundaries of {@link Inputs.Input#getBoundaries()}, one
 * decimal offset per line.
 * <p>
 * Arguments: the output directory, then optionally the number of variants (default 16) and the
 * input classes (default all).
 */
@InterfaceAudience.Private
public final class ExportInputs {

  private ExportInputs() {
  }

  public static void main(String[] args) throws IOException {
    if (args.length < 1) {
      System.err.println("usage: ExportInputs <dir> [variants] [CLASS...]");
      System.exit(2);
    }
    Path dir = Paths.get(args[0]);
    int count = args.length > 1 ? Integer.parseInt(args[1]) : 16;
    InputClass[] classes = InputClass.values();
    if (args.length > 2) {
      classes = new InputClass[args.length - 2];
      for (int i = 2; i < args.length; i++) {
        classes[i - 2] = InputClass.valueOf(args[i]);
      }
    }
    Files.createDirectories(dir);
    for (InputClass inputClass : classes) {
      List<Inputs.Input> variants = Inputs.variants(inputClass, count);
      for (int i = 0; i < variants.size(); i++) {
        Inputs.Input input = variants.get(i);
        String base = inputClass.name() + "." + i;
        Files.write(dir.resolve(base + ".bin"), input.getData());
        try (Writer w =
          Files.newBufferedWriter(dir.resolve(base + ".bounds"), StandardCharsets.US_ASCII)) {
          for (int b : input.getBoundaries()) {
            w.write(Integer.toString(b));
            w.write('\n');
          }
        }
      }
      System.out.println(inputClass + ": " + variants.size() + " variants, "
        + Inputs.totalSize(inputClass, count) + " bytes");
    }
  }
}
