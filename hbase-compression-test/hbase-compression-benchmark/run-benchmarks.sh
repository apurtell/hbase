#!/usr/bin/env bash
#
#/**
# * Licensed to the Apache Software Foundation (ASF) under one
# * or more contributor license agreements.  See the NOTICE file
# * distributed with this work for additional information
# * regarding copyright ownership.  The ASF licenses this file
# * to you under the Apache License, Version 2.0 (the
# * "License"); you may not use this file except in compliance
# * with the License.  You may obtain a copy of the License at
# *
# *     http://www.apache.org/licenses/LICENSE-2.0
# *
# * Unless required by applicable law or agreed to in writing, software
# * distributed under the License is distributed on an "AS IS" BASIS,
# * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# * See the License for the specific language governing permissions and
# * limitations under the License.
# */
#
# Runs the codec benchmarks and writes the results to target/benchmark-results in this module:
#   results.json  JMH's own JSON results
#   results.csv   one line per benchmark, throughput in MB/s of uncompressed data, and ratio
#   results.md    readable tables per suite and algorithm, with Java against the other codecs
#
# Usage: run-benchmarks.sh [options]
#   Options go to BenchmarkRunner, each as --name=value with lists separated by commas, e.g.
#     run-benchmarks.sh --algorithms=SNAPPY,LZ4 --suites=KERNEL --forks=3
#   Run with --plan to see what loads and what would run, without running anything.
#
# Build the module and what it depends on first, from the top of the source tree:
#   mvn install -DskipTests -pl hbase-compression-test/hbase-compression-benchmark -am
#
# Environment:
#   MVN        the Maven command (default: mvn)
#   MVN_ARGS   extra Maven arguments, for example -o
#   JVM_ARGS   options for the runner JVM (default: -Xms1g -Xmx1g); the benchmark forks take
#              theirs from --jvm-args (default: -Xms1g,-Xmx1g)

set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
top="$(cd "${here}/../.." && pwd)"

cd "${top}"
# shellcheck disable=SC2086
${MVN:-mvn} ${MVN_ARGS:-} -pl hbase-compression-test/hbase-compression-benchmark \
  compile exec:exec@run-benchmarks \
  "-Dbenchmark.jvm.args=${JVM_ARGS:--Xms1g -Xmx1g}" \
  "-Dbenchmark.args=$*"
