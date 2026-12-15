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

# Gathers the native libraries to bundle in the hbase-compression-native jar.
#
# usage: package-libraries.sh <dest-dir> <require-built: true|false> <built-dir> [<prebuilt-dir>]
#
#   dest-dir      destination, target/classes/META-INF/native/hbase-compression-native
#   require-built true to fail unless this build produced a library
#   built-dir     this build's out/ directory, laid out as <platform>/<library>
#   prebuilt-dir  optional: libraries built elsewhere, laid out the same way
#
# Copies every library into <dest-dir>/<platform>/ and writes the manifest
# <dest-dir>/libraries.sha256 with one "<sha256> *<platform>/<file>" line per
# library, sorted. A platform found in both inputs takes this build's library.
# Needs only bash and sha256sum or shasum, so that libraries built elsewhere
# can be bundled on a host without the native toolchain.
set -euo pipefail

if [ $# -lt 3 ] || [ $# -gt 4 ]; then
  echo "usage: $0 <dest-dir> <require-built: true|false> <built-dir> [<prebuilt-dir>]" >&2
  exit 2
fi
dest=$1
require=$2
built=$3
prebuilt=${4:-}

names="libhbase_compression_native.so libhbase_compression_native.dylib"

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | cut -d' ' -f1
  else
    shasum -a 256 "$1" | cut -d' ' -f1
  fi
}

# Prints <platform>/<file> for every library under dir.
collect() {
  local dir=$1 p n
  [ -n "$dir" ] && [ -d "$dir" ] || return 0
  for p in "$dir"/*/; do
    [ -d "$p" ] || continue
    for n in $names; do
      if [ -f "$p$n" ]; then
        echo "$(basename "$p")/$n"
      fi
    done
  done
}

own=$(collect "$built")
if [ -z "$own" ] && [ "$require" = "true" ]; then
  echo "$0: no native library under $built" >&2
  exit 1
fi
if [ -n "$prebuilt" ] && [ ! -d "$prebuilt" ]; then
  echo "$0: prebuilt directory $prebuilt does not exist" >&2
  exit 1
fi
others=$(collect "$prebuilt")

rm -rf "$dest"
mkdir -p "$dest"
bundled=""
for rel in $own; do
  mkdir -p "$dest/$(dirname "$rel")"
  cp "$built/$rel" "$dest/$rel"
  bundled="$bundled $rel"
done
for rel in $others; do
  case " $bundled " in
    *" $rel "*)
      echo "Prebuilt $rel ignored: this build produced it"
      continue
      ;;
  esac
  mkdir -p "$dest/$(dirname "$rel")"
  cp "$prebuilt/$rel" "$dest/$rel"
  bundled="$bundled $rel"
done

if [ -z "$bundled" ]; then
  echo "No native library to bundle"
  rmdir "$dest"
  exit 0
fi
manifest="$dest/libraries.sha256"
: > "$manifest"
for rel in $(printf '%s\n' $bundled | LC_ALL=C sort); do
  sum=$(sha256 "$dest/$rel")
  echo "$sum *$rel" >> "$manifest"
  echo "Bundled $rel $sum"
done
