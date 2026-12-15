#!/usr/bin/env bash
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Runs cmake or ctest for hbase-compression-native in a pinned manylinux_2_28
# container, so that the Linux library is built with the same toolchain
# whatever the host. The image has GCC 14 and patch; its glibc is 2.28, and
# the export audit holds the library to the glibc 2.17 baseline
# (native.glibc.max). Point the module's native.cmake and native.ctest
# properties at container-cmake.sh and container-ctest.sh, which call this
# script:
#
#   mvn install -Pnative -pl hbase-compression/hbase-compression-native \
#     -Dnative.cmake=$PWD/dev-support/native-compression/container-cmake.sh \
#     -Dnative.ctest=$PWD/dev-support/native-compression/container-ctest.sh
#
# Maven and the Java tests stay on the host.
#
# usage: native-container.sh <cmake|ctest> [args...]
#
# The current directory (the module directory, under Maven) and JAVA_HOME are
# mounted at their host paths; the build only reads the JNI headers from the
# JDK. Settings, from the environment:
#   HBASE_NATIVE_CONTAINER_ARCH    aarch64 or x86_64 (default: that of the host)
#   HBASE_NATIVE_CONTAINER_IMAGE   image to use (default: the pinned image for the arch)
#   HBASE_NATIVE_CONTAINER_ENGINE  docker or podman (default docker)
#   HBASE_NATIVE_CONTAINER_CPUS    optional cpuset for the container
#
# The aarch64 image is the one the linux-aarch_64 library is built and tested
# with. The x86_64 image is pinned the same way, but that path is untested.
set -euo pipefail

if [ $# -lt 1 ]; then
  echo "usage: $0 <cmake|ctest> [args...]" >&2
  exit 2
fi
tool=$1
shift
case $tool in
  cmake|ctest) ;;
  *) echo "$0: tool must be cmake or ctest, not $tool" >&2; exit 2 ;;
esac

arch=${HBASE_NATIVE_CONTAINER_ARCH:-$(uname -m)}
case $arch in
  aarch64|arm64)
    platform=linux/arm64
    image=quay.io/pypa/manylinux_2_28_aarch64@sha256:daedec8eee37001857cff8e048a301ccb6b70ac8e3c7200b6c431a8748028e96
    ;;
  x86_64|amd64)
    # Untested.
    platform=linux/amd64
    image=quay.io/pypa/manylinux_2_28_x86_64@sha256:a68affc83eb85ea2d53c3ae9a72166148da53633b0a0e78b09b4ada08d958f5e
    ;;
  *)
    echo "$0: no manylinux_2_28 image for architecture $arch" >&2
    exit 2
    ;;
esac
image=${HBASE_NATIVE_CONTAINER_IMAGE:-$image}
engine=${HBASE_NATIVE_CONTAINER_ENGINE:-docker}
: "${JAVA_HOME:?JAVA_HOME must name the JDK whose JNI headers the build uses}"

cpus=()
if [ -n "${HBASE_NATIVE_CONTAINER_CPUS:-}" ]; then
  cpus=(--cpuset-cpus="$HBASE_NATIVE_CONTAINER_CPUS")
fi

exec "$engine" run --rm --platform "$platform" ${cpus[@]+"${cpus[@]}"} \
  -u "$(id -u):$(id -g)" -e HOME=/tmp -e JAVA_HOME="$JAVA_HOME" \
  -v "$PWD:$PWD" -v "$JAVA_HOME:$JAVA_HOME:ro" -w "$PWD" \
  "$image" "$tool" "$@"
