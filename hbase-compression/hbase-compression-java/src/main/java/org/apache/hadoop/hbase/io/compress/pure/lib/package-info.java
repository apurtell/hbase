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

/**
 * Pure Java implementations of the Snappy, LZ4, LZO, Zstandard and bzip2 compression formats,
 * used by the HBase codecs in {@code org.apache.hadoop.hbase.io.compress.pure}.
 * <p>
 * The code in this package and its subpackages is derived from the aircompressor project, version
 * 2.0.3 (https://github.com/airlift/aircompressor, tag 2.0.3, artifact
 * io.airlift:aircompressor:2.0.3), which is licensed under the Apache License, Version 2.0. The
 * upstream package {@code io.airlift.compress} maps to this package. Each source file keeps its
 * upstream license header. HBase maintains this code as part of the HBase source tree.
 * <p>
 * Only the parts of the upstream library that HBase uses or plans to use are included: the shared
 * {@code Compressor} and {@code Decompressor} interfaces and exceptions, the block compressors and
 * decompressors for Snappy, LZ4, LZO and Zstandard, the Zstandard streaming classes, the bzip2
 * stream classes, and the stream base classes they extend. The upstream Hadoop codec adapters, the
 * deflate and gzip wrappers, the LZOP and Snappy framed stream formats, and the stream adapters for
 * LZ4, LZO and Snappy are not included; HBase provides its own Hadoop codec classes.
 * <p>
 * All classes here are internal to HBase and are not a public API.
 */
package org.apache.hadoop.hbase.io.compress.pure.lib;
