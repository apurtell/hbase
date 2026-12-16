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

# Common settings for the HBase native compression library: language
# standards, optimisation, hardening and visibility flags, the export list,
# the vendored-source checksum check and patching, and helpers to build
# vendored libraries and the JNI library with its export audit.
#
# Variables read here:
#   HBCN_SANITIZE      ON for an ASan and UBSan build of the C core and tests
#   HBCN_GLIBC_MAX     highest GLIBC_ symbol version the library may require
#   HBCN_VENDOR_DIR    the pristine vendored sources and their manifests
#   HBCN_PATCH_DIR     the patch series, one directory per vendored library

include_guard(GLOBAL)
include(CheckCCompilerFlag)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

# Upstream LZ4 builds its library with -O3; use the same for every vendored
# library unless measured otherwise.
set(CMAKE_C_FLAGS_RELEASE "-O3 -DNDEBUG")
set(CMAKE_C_FLAGS_RELWITHDEBINFO "-O1 -g -fno-omit-frame-pointer")

# Platform directory name, as the Java loader computes it.
function(hbcn_platform_dir out)
  if(APPLE)
    list(LENGTH CMAKE_OSX_ARCHITECTURES n)
    if(n GREATER 1)
      set(${out} "osx-universal" PARENT_SCOPE)
      return()
    elseif(n EQUAL 1)
      set(proc "${CMAKE_OSX_ARCHITECTURES}")
    else()
      set(proc "${CMAKE_SYSTEM_PROCESSOR}")
    endif()
    set(os "osx")
  elseif(CMAKE_SYSTEM_NAME STREQUAL "Linux")
    set(proc "${CMAKE_SYSTEM_PROCESSOR}")
    set(os "linux")
  else()
    message(FATAL_ERROR "Unsupported system ${CMAKE_SYSTEM_NAME}")
  endif()
  if(proc MATCHES "^(aarch64|arm64|ARM64)$")
    set(arch "aarch_64")
  elseif(proc MATCHES "^(x86_64|amd64|AMD64)$")
    set(arch "x86_64")
  else()
    message(FATAL_ERROR "Unsupported processor ${proc}")
  endif()
  set(${out} "${os}-${arch}" PARENT_SCOPE)
endfunction()

hbcn_platform_dir(HBCN_PLATFORM)
set(HBCN_OUT_DIR "${CMAKE_BINARY_DIR}/out/${HBCN_PLATFORM}")

# Appends flag to list var if the C compiler accepts it.
function(hbcn_append_if_supported var flag)
  string(MAKE_C_IDENTIFIER "HBCN_HAS${flag}" cache_var)
  # -Werror so that a flag the compiler accepts but ignores for this target
  # (clang's unused-argument warning) counts as unsupported.
  set(CMAKE_REQUIRED_FLAGS "-Werror")
  check_c_compiler_flag("${flag}" ${cache_var})
  if(${cache_var})
    separate_arguments(parts UNIX_COMMAND "${flag}")
    set(${var} ${${var}} ${parts} PARENT_SCOPE)
  endif()
endfunction()

# Hardening and diagnostics for every C file we compile.
set(HBCN_COMPILE_OPTIONS -Wall -Wextra -Wformat -Werror=format-security)
hbcn_append_if_supported(HBCN_COMPILE_OPTIONS "-fstack-protector-strong")
hbcn_append_if_supported(HBCN_COMPILE_OPTIONS "-fstack-clash-protection")
if(APPLE AND HBCN_PLATFORM STREQUAL "osx-universal")
  hbcn_append_if_supported(HBCN_COMPILE_OPTIONS "-Xarch_arm64 -mbranch-protection=standard")
  hbcn_append_if_supported(HBCN_COMPILE_OPTIONS "-Xarch_x86_64 -fcf-protection=full")
elseif(HBCN_PLATFORM MATCHES "aarch_64$")
  hbcn_append_if_supported(HBCN_COMPILE_OPTIONS "-mbranch-protection=standard")
elseif(HBCN_PLATFORM MATCHES "x86_64$")
  hbcn_append_if_supported(HBCN_COMPILE_OPTIONS "-fcf-protection=full")
endif()
# Reproducibility: no build paths in the output.
hbcn_append_if_supported(HBCN_COMPILE_OPTIONS "-ffile-prefix-map=${CMAKE_SOURCE_DIR}=native")
hbcn_append_if_supported(HBCN_COMPILE_OPTIONS "-ffile-prefix-map=${CMAKE_BINARY_DIR}=build")
if(HBCN_SANITIZE)
  set(HBCN_SANITIZE_FLAGS -fsanitize=address,undefined -fno-sanitize-recover=all
      -fno-omit-frame-pointer)
  add_compile_options(${HBCN_SANITIZE_FLAGS})
  add_link_options(${HBCN_SANITIZE_FLAGS})
else()
  # Fortification needs optimisation and conflicts with ASan, so only here.
  list(APPEND HBCN_COMPILE_OPTIONS -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=2)
endif()

# Stricter warnings for our own code; vendored code keeps upstream's warnings
# as a report, never as errors.
set(HBCN_PROJECT_COMPILE_OPTIONS -Wshadow -Wstrict-prototypes -Werror)

# Verifies the pristine vendored tree of lib against vendor/<lib>.sha256. Paths
# in the manifest are relative to vendor/<lib> and may name subdirectories.
function(hbcn_verify_vendored lib)
  set(manifest "${HBCN_VENDOR_DIR}/${lib}.sha256")
  if(NOT EXISTS "${manifest}")
    message(FATAL_ERROR "Missing vendored source manifest ${manifest}")
  endif()
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${manifest}")
  file(STRINGS "${manifest}" lines)
  set(count 0)
  foreach(line IN LISTS lines)
    if(line MATCHES "^#" OR line STREQUAL "")
      continue()
    endif()
    if(NOT line MATCHES "^([0-9a-f]+)  (.+)$")
      message(FATAL_ERROR "Malformed line in ${manifest}: ${line}")
    endif()
    set(expected "${CMAKE_MATCH_1}")
    set(path "${HBCN_VENDOR_DIR}/${lib}/${CMAKE_MATCH_2}")
    if(NOT EXISTS "${path}")
      message(FATAL_ERROR "Vendored file ${path} is missing")
    endif()
    file(SHA256 "${path}" actual)
    if(NOT actual STREQUAL expected)
      message(FATAL_ERROR "Vendored file ${path} does not match ${manifest}: the vendored tree "
                          "must stay identical to the upstream release; carry changes as patches")
    endif()
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${path}")
    math(EXPR count "${count} + 1")
  endforeach()
  file(GLOB_RECURSE present LIST_DIRECTORIES false RELATIVE "${HBCN_VENDOR_DIR}/${lib}"
       "${HBCN_VENDOR_DIR}/${lib}/*")
  list(LENGTH present npresent)
  if(NOT npresent EQUAL count)
    message(FATAL_ERROR "${HBCN_VENDOR_DIR}/${lib} holds ${npresent} files, ${manifest} lists ${count}")
  endif()
  message(STATUS "Vendored ${lib}: ${count} files match ${manifest}")
endfunction()

# hbcn_prepare_vendored(<lib> <out-var>)
# Verifies the pristine tree of lib, copies it into the build tree and applies
# the patch series ${HBCN_PATCH_DIR}/<lib>/*.patch in name order. Sets out-var
# to the patched source directory. Runs at configure time; a change to the
# vendored tree or to the patches reconfigures the build.
function(hbcn_prepare_vendored lib out)
  hbcn_verify_vendored(${lib})
  set(dest "${CMAKE_BINARY_DIR}/vendor-patched/${lib}")
  file(REMOVE_RECURSE "${dest}")
  file(MAKE_DIRECTORY "${dest}")
  file(GLOB files "${HBCN_VENDOR_DIR}/${lib}/*")
  file(COPY ${files} DESTINATION "${dest}")
  file(GLOB patches "${HBCN_PATCH_DIR}/${lib}/*.patch")
  list(SORT patches)
  list(LENGTH patches npatches)
  if(npatches GREATER 0)
    find_program(HBCN_PATCH patch REQUIRED)
  endif()
  foreach(p IN LISTS patches)
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${p}")
    execute_process(
      COMMAND "${HBCN_PATCH}" -p1 --batch --forward -i "${p}"
      WORKING_DIRECTORY "${dest}"
      RESULT_VARIABLE rc
      OUTPUT_VARIABLE log
      ERROR_VARIABLE log)
    if(NOT rc EQUAL 0)
      message(FATAL_ERROR "Patch ${p} does not apply to ${lib}:\n${log}")
    endif()
    get_filename_component(name "${p}" NAME)
    message(STATUS "Patched ${lib}: ${name}")
  endforeach()
  file(GLOB_RECURSE leftovers "${dest}/*.orig" "${dest}/*.rej")
  if(leftovers)
    message(FATAL_ERROR "Patching ${lib} left ${leftovers}: the patches must apply exactly")
  endif()
  set(${out} "${dest}" PARENT_SCOPE)
endfunction()

# hbcn_add_vendored_library(<name> SOURCES <files...> [DEFINES <defs...>] [INCLUDES <dirs...>])
# Compiles upstream sources as an object library with the common flags.
function(hbcn_add_vendored_library name)
  cmake_parse_arguments(ARG "" "" "SOURCES;DEFINES;INCLUDES" ${ARGN})
  add_library(${name} OBJECT ${ARG_SOURCES})
  target_compile_options(${name} PRIVATE ${HBCN_COMPILE_OPTIONS})
  target_compile_definitions(${name} PRIVATE ${ARG_DEFINES})
  target_include_directories(${name} PUBLIC ${ARG_INCLUDES})
endfunction()

# Applies the common flags plus the project's stricter warnings to a target of ours.
function(hbcn_project_target name)
  target_compile_options(${name} PRIVATE ${HBCN_COMPILE_OPTIONS} ${HBCN_PROJECT_COMPILE_OPTIONS})
endfunction()

# hbcn_add_jni_library(<name> OBJECTS <object libraries...>)
# Links the shared library lib<name> into out/<platform>/, exporting only the
# JNI entry points of the binding package and JNI_OnUnload, and runs the export
# audit after every link.
function(hbcn_add_jni_library name)
  cmake_parse_arguments(ARG "" "" "OBJECTS" ${ARGN})
  set(objects)
  foreach(o IN LISTS ARG_OBJECTS)
    list(APPEND objects $<TARGET_OBJECTS:${o}>)
  endforeach()
  add_library(${name} SHARED ${objects})
  set_target_properties(${name} PROPERTIES
    LIBRARY_OUTPUT_DIRECTORY "${HBCN_OUT_DIR}"
    LINKER_LANGUAGE C)
  set(exports "${CMAKE_BINARY_DIR}/hbcn-exports")
  set(jni_prefix "Java_org_apache_hadoop_hbase_io_compress_natives_")
  if(APPLE)
    file(WRITE "${exports}.txt" "_${jni_prefix}*\n_JNI_OnUnload\n")
    set_target_properties(${name} PROPERTIES
      INSTALL_NAME_DIR "@rpath"
      BUILD_WITH_INSTALL_NAME_DIR ON)
    target_link_options(${name} PRIVATE "LINKER:-exported_symbols_list,${exports}.txt"
                        "LINKER:-dead_strip")
    set_property(TARGET ${name} APPEND PROPERTY LINK_DEPENDS "${exports}.txt")
  else()
    file(WRITE "${exports}.map"
         "{\n  global:\n    ${jni_prefix}*;\n    JNI_OnUnload;\n  local:\n    *;\n};\n")
    target_link_options(${name} PRIVATE
      "LINKER:--version-script=${exports}.map"
      "LINKER:--exclude-libs,ALL"
      "LINKER:--no-undefined"
      "LINKER:--build-id=sha1"
      "LINKER:-z,relro" "LINKER:-z,now" "LINKER:-z,noexecstack"
      -static-libgcc)
    set_property(TARGET ${name} APPEND PROPERTY LINK_DEPENDS "${exports}.map")
  endif()
  set(audit_cmd "${CMAKE_SOURCE_DIR}/cmake/export-audit.sh" "$<TARGET_FILE:${name}>"
      "${HBCN_GLIBC_MAX}" "${HBCN_OUT_DIR}/export-audit.txt")
  add_custom_command(TARGET ${name} POST_BUILD COMMAND bash ${audit_cmd} VERBATIM)
  add_test(NAME export-audit COMMAND bash ${audit_cmd})
endfunction()
