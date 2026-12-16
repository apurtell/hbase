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

# Export audit of the native compression library. Fails (exit 1) when:
#  - any exported symbol is not one of the JNI entry points of the binding
#    package, org.apache.hadoop.hbase.io.compress.natives, or JNI_OnUnload;
#  - the library needs a shared library outside the allowed set;
#  - on Linux, a required GLIBC_ symbol version is above the ceiling, any
#    GLIBCXX_, CXXABI_ or GCC_ symbol is referenced (the library is C only), or
#    the RELRO, BIND_NOW, non-executable stack or no-TEXTREL properties are missing.
# Prints a report of exports, linked libraries and symbol version ceilings,
# and writes it to the report file.
#
# Usage: export-audit.sh <library> <glibc-max> <report-file>

set -euo pipefail

lib="$1"
glibc_max="$2"
report="$3"

allow='^(Java_org_apache_hadoop_hbase_io_compress_natives_.*|JNI_OnUnload)$'

failures=()
out=()
say() { out+=("$*"); }
fail() { failures+=("$*"); say "FAIL: $*"; }

say "export audit: $(basename "${lib}")"
say "sha256: $( (command -v sha256sum >/dev/null && sha256sum "${lib}" || shasum -a 256 "${lib}") | cut -d' ' -f1)"

check_exports() {
  local syms="$1" label="$2" n=0 s
  while IFS= read -r s; do
    [ -z "${s}" ] && continue
    n=$((n + 1))
    if [[ ! "${s}" =~ ${allow} ]]; then
      fail "${label}unexpected exported symbol ${s}"
    fi
  done <<< "${syms}"
  say "${label}exported symbols: ${n}"
  while IFS= read -r s; do
    [ -n "${s}" ] && say "  ${s}"
  done <<< "${syms}"
}

case "$(uname -s)" in
  Linux)
    syms="$(nm -D --defined-only "${lib}" | awk 'NF >= 3 { print $3 }' | sed 's/@.*//' | sort -u)"
    check_exports "${syms}" ""
    needed="$(readelf -dW "${lib}" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')"
    say "needed: $(echo ${needed})"
    # libpthread.so.0: the C library before glibc 2.34 keeps thread-specific
    # data there; every JVM has it loaded.
    for n in ${needed}; do
      if [[ ! "${n}" =~ ^(libc\.so\.6|libm\.so\.6|libpthread\.so\.0|ld-linux-[a-z0-9_-]+\.so\.[0-9]+)$ ]]; then
        fail "unexpected needed library ${n}"
      fi
    done
    versions="$(objdump -T "${lib}" | grep -o 'GLIBC_[0-9][0-9.]*' | sed 's/GLIBC_//' | sort -uV || true)"
    max="$(echo "${versions}" | tail -n 1)"
    say "GLIBC_ versions required: $(echo ${versions}); ceiling ${glibc_max}"
    if [ -n "${max}" ] && [ "$(printf '%s\n%s\n' "${max}" "${glibc_max}" | sort -V | tail -n 1)" != "${glibc_max}" ]; then
      fail "requires GLIBC_${max}, above the ceiling GLIBC_${glibc_max}"
    fi
    for p in GLIBCXX CXXABI GCC; do
      v="$(objdump -T "${lib}" | grep -o "${p}_[0-9][0-9.]*" | sed "s/${p}_//" | sort -uV | tail -n 1 || true)"
      # C only: no C++ runtime or libgcc_s symbol may be referenced.
      [ -z "${v}" ] || fail "references ${p}_${v} symbols; the library must be C only"
    done
    phdrs="$(readelf -lW "${lib}")"
    dyn="$(readelf -dW "${lib}")"
    grep -q 'GNU_RELRO' <<< "${phdrs}" || fail "no GNU_RELRO segment"
    grep -Eq '\(BIND_NOW\)|\(FLAGS\).*NOW' <<< "${dyn}" || fail "not linked with -z now"
    grep -q 'TEXTREL' <<< "${dyn}" && fail "has text relocations"
    stack="$(grep 'GNU_STACK' <<< "${phdrs}" || true)"
    if [ -z "${stack}" ] || grep -Eq 'RWE|E$' <<< "${stack}"; then
      fail "stack is executable or GNU_STACK is missing"
    fi
    say "hardening: relro, bind-now, non-executable stack, no textrel checked"
    props="$(readelf -nW "${lib}" | grep -i 'feature' || true)"
    say "GNU properties: ${props:-none}"
    ;;
  Darwin)
    archs="$(lipo -archs "${lib}")"
    say "architectures: ${archs}"
    for a in ${archs}; do
      syms="$(nm -arch "${a}" -gU "${lib}" | awk 'NF >= 3 { print $3 }' | sed 's/^_//' | sort -u)"
      check_exports "${syms}" "${a}: "
      minos="$(otool -arch "${a}" -l "${lib}" | awk '/LC_BUILD_VERSION/ { f = 1 } f && /minos/ { print $2; exit }')"
      say "${a}: minimum macOS ${minos:-unknown}"
      id="$(otool -arch "${a}" -D "${lib}" | tail -n +2)"
      deps="$(otool -arch "${a}" -L "${lib}" | tail -n +2 | awk '{ print $1 }' | sort -u)"
      say "${a}: install name ${id}; linked: $(echo ${deps})"
      for d in ${deps}; do
        if [ "${d}" != "${id}" ] && [ "${d}" != "/usr/lib/libSystem.B.dylib" ]; then
          fail "${a}: unexpected linked library ${d}"
        fi
      done
    done
    ;;
  *)
    fail "unsupported system $(uname -s)"
    ;;
esac

if [ "${#failures[@]}" -eq 0 ]; then
  say "export audit: PASS"
else
  say "export audit: FAILED (${#failures[@]} problems)"
fi
mkdir -p "$(dirname "${report}")"
printf '%s\n' "${out[@]}" | tee "${report}"
[ "${#failures[@]}" -eq 0 ]
