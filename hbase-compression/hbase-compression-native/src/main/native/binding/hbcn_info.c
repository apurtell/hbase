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
#include "hbcn_native.h"

#include "lz4.h"
#include "zstd.h"

#ifndef HBCN_BUILD_ID
#  error "HBCN_BUILD_ID must be defined by the build"
#endif

const char *hbcn_build_id(void) {
  return HBCN_BUILD_ID;
}

const char *hbcn_build_info(void) {
  return "build " HBCN_BUILD_ID "; lz4 " LZ4_VERSION_STRING "; zstd " ZSTD_VERSION_STRING;
}
