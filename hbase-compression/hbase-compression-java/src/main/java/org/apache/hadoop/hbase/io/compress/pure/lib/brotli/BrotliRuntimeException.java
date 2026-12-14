/* Copyright 2015 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli Java decoder at
   https://github.com/google/brotli commit 717514a67b3f8abf53365d4471a102a60fff8ef5.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import org.apache.yetus.audience.InterfaceAudience;

/**
 * Unchecked exception used internally.
 */
@InterfaceAudience.Private
class BrotliRuntimeException extends RuntimeException {

  BrotliRuntimeException(String message) {
    super(message);
  }

  BrotliRuntimeException(String message, Throwable cause) {
    super(message, cause);
  }
}
