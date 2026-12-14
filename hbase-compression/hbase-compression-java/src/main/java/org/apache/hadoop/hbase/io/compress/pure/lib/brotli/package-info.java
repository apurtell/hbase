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
 * A pure Java Brotli (RFC 7932) decoder, used by the HBase Brotli codec in
 * {@code org.apache.hadoop.hbase.io.compress.pure}.
 * <p>
 * The code in this package is derived from the Java decoder of the Brotli project
 * (https://github.com/google/brotli, package {@code org.brotli.dec}, commit
 * 717514a67b3f8abf53365d4471a102a60fff8ef5), which is licensed under the MIT license. Each source
 * file taken from it keeps its upstream copyright and license header, with a line saying that it
 * was adapted for Apache HBase. HBase maintains this code as part of the HBase source tree.
 * <p>
 * All classes here are internal to HBase and are not a public API.
 */
package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;
