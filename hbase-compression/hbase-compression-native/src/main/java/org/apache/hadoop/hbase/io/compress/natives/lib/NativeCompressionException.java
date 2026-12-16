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
package org.apache.hadoop.hbase.io.compress.natives.lib;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * A failure reported by the native compression library. {@link #getCode()} gives the native status;
 * {@link #isMalformedInput()} tells a corrupt or truncated input (or one that decompresses to more
 * than the destination range) apart from other failures.
 */
@InterfaceAudience.Private
public class NativeCompressionException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** A required pointer was null. */
  public static final int ERR_NULL = -1;
  /** An offset or length was outside its array or buffer. */
  public static final int ERR_BOUNDS = -2;
  /** The input was larger than the codec accepts. */
  public static final int ERR_TOO_LARGE = -3;
  /** The compressed output did not fit in the destination range. */
  public static final int ERR_DST_TOO_SMALL = -4;
  /** The input was corrupt or truncated, or decompressed to more than the destination range. */
  public static final int ERR_MALFORMED = -5;
  /** The compression level, or another compression parameter, was out of range. */
  public static final int ERR_LEVEL = -6;
  /** An allocation failed or another internal error occurred. */
  public static final int ERR_INTERNAL = -7;
  /** The source and destination ranges overlapped. */
  public static final int ERR_OVERLAP = -8;

  private final int code;

  public NativeCompressionException(int code, String message) {
    super(message + ": " + describe(code) + " (" + code + ")");
    this.code = code;
  }

  /** Returns the native status code, always negative. */
  public int getCode() {
    return code;
  }

  /** Returns true when the input was malformed rather than the call misused. */
  public boolean isMalformedInput() {
    return code == ERR_MALFORMED;
  }

  /** Returns a short description of a native status code. */
  public static String describe(int code) {
    switch (code) {
      case ERR_NULL:
        return "null pointer";
      case ERR_BOUNDS:
        return "range out of bounds";
      case ERR_TOO_LARGE:
        return "input too large";
      case ERR_DST_TOO_SMALL:
        return "destination too small";
      case ERR_MALFORMED:
        return "malformed input";
      case ERR_LEVEL:
        return "level or parameter out of range";
      case ERR_INTERNAL:
        return "internal error";
      case ERR_OVERLAP:
        return "source and destination overlap";
      default:
        return "unknown status";
    }
  }
}
