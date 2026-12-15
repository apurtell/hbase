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

# Locates the JNI headers (jni.h and jni_md.h) and sets HBCN_JNI_INCLUDE_DIRS.
# The library is not linked against libjvm, so only headers are needed.
#
# Looks under the JAVA_HOME cache variable first, then falls back to CMake's
# FindJNI for the headers only.

include_guard(GLOBAL)

set(JAVA_HOME "" CACHE PATH "JDK whose JNI headers to use")

if(APPLE)
  set(_hbcn_jni_md_dir "darwin")
elseif(CMAKE_SYSTEM_NAME STREQUAL "Linux")
  set(_hbcn_jni_md_dir "linux")
else()
  message(FATAL_ERROR "Unsupported system ${CMAKE_SYSTEM_NAME}")
endif()

set(HBCN_JNI_INCLUDE_DIRS)
if(JAVA_HOME)
  if(EXISTS "${JAVA_HOME}/include/jni.h"
     AND EXISTS "${JAVA_HOME}/include/${_hbcn_jni_md_dir}/jni_md.h")
    set(HBCN_JNI_INCLUDE_DIRS "${JAVA_HOME}/include" "${JAVA_HOME}/include/${_hbcn_jni_md_dir}")
  else()
    message(WARNING "No JNI headers under JAVA_HOME=${JAVA_HOME}; trying FindJNI")
  endif()
endif()

if(NOT HBCN_JNI_INCLUDE_DIRS)
  find_package(JNI QUIET)
  if(JAVA_INCLUDE_PATH AND JAVA_INCLUDE_PATH2)
    set(HBCN_JNI_INCLUDE_DIRS "${JAVA_INCLUDE_PATH}" "${JAVA_INCLUDE_PATH2}")
  else()
    message(FATAL_ERROR "JNI headers not found: set -DJAVA_HOME=<jdk>")
  endif()
endif()

message(STATUS "JNI headers: ${HBCN_JNI_INCLUDE_DIRS}")
