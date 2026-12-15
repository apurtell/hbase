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

/*
 * Thin JNI layer over the plain C core. Each function resolves its Java
 * arguments to (base, capacity, offset, length) regions and calls the core,
 * which validates them. The Java binding validates the same ranges first and
 * passes each array length or buffer capacity along, so this layer makes no
 * JNI call to read them: one validation on each side of the boundary. No JNI
 * function is called while a critical array region is held, and no Java
 * exception is raised: failures return the core's negative status codes to
 * Java.
 *
 * The prototypes come from the headers javac generates (-h), so the compiler
 * checks every definition against the Java declarations.
 */
#include <jni.h>
#include <stddef.h>
#include <stdlib.h>

#include "hbcn_lz4.h"
#include "hbcn_native.h"
#include "org_apache_hadoop_hbase_io_compress_natives_lib_jni_LibraryJni.h"
#include "org_apache_hadoop_hbase_io_compress_natives_lib_jni_Lz4Jni.h"

/* Operations on two regions, as the C core defines them. */
typedef int32_t (*hbcn_region_op)(const uint8_t *src, int64_t src_cap, int64_t src_off,
                                  int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                                  int64_t dst_len, int32_t level);

static int32_t lz4_compress_op(const uint8_t *src, int64_t src_cap, int64_t src_off,
                               int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                               int64_t dst_len, int32_t level) {
  if (level == 0) {
    return hbcn_lz4_compress(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
  }
  return hbcn_lz4hc_compress(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len,
                             level);
}

static int32_t lz4_decompress_op(const uint8_t *src, int64_t src_cap, int64_t src_off,
                                 int64_t src_len, uint8_t *dst, int64_t dst_cap, int64_t dst_off,
                                 int64_t dst_len, int32_t level) {
  (void) level;
  return hbcn_lz4_decompress(src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len);
}

/*
 * Runs op over two byte arrays held with critical access. src_cap and dst_cap
 * are the array lengths, which the core checks the ranges against.
 */
static jint with_arrays(JNIEnv *env, jbyteArray src, jint src_cap, jint src_off, jint src_len,
                        jbyteArray dst, jint dst_cap, jint dst_off, jint dst_len, jint level,
                        hbcn_region_op op) {
  if (src == NULL || dst == NULL) {
    return HBCN_ERR_NULL;
  }
  uint8_t *s = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, src, NULL);
  if (s == NULL) {
    return HBCN_ERR_INTERNAL;
  }
  uint8_t *d = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, dst, NULL);
  if (d == NULL) {
    (*env)->ReleasePrimitiveArrayCritical(env, src, s, JNI_ABORT);
    return HBCN_ERR_INTERNAL;
  }
  int32_t rc = op(s, src_cap, src_off, src_len, d, dst_cap, dst_off, dst_len, level);
  (*env)->ReleasePrimitiveArrayCritical(env, dst, d, 0);
  /* The source is never written; JNI_ABORT discards a copy if the VM made one. */
  (*env)->ReleasePrimitiveArrayCritical(env, src, s, JNI_ABORT);
  return rc;
}

/*
 * Runs op over two byte arrays through region copies: the source range is
 * copied into memory allocated for the call, op runs there, and on success the
 * output is copied back into the destination range. No critical region is held.
 * The destination range is written only on success.
 */
static jint with_array_copies(JNIEnv *env, jbyteArray src, jint src_cap, jint src_off,
                              jint src_len, jbyteArray dst, jint dst_cap, jint dst_off,
                              jint dst_len, jint level, hbcn_region_op op) {
  if (src == NULL || dst == NULL) {
    return HBCN_ERR_NULL;
  }
  /* Checked here as the allocation below depends on it; the JVM checks the region copies. */
  if (!hbcn_range_ok(src_cap, src_off, src_len) || !hbcn_range_ok(dst_cap, dst_off, dst_len)) {
    return HBCN_ERR_BOUNDS;
  }
  /* Both lengths are validated non-negative ints, so the sum fits in size_t. */
  size_t total = (size_t) src_len + (size_t) dst_len;
  uint8_t *buf = (uint8_t *) malloc(total > 0 ? total : 1);
  if (buf == NULL) {
    return HBCN_ERR_INTERNAL;
  }
  (*env)->GetByteArrayRegion(env, src, src_off, src_len, (jbyte *) buf);
  if ((*env)->ExceptionCheck(env)) {
    /* Not reachable after the checks above; never leave an exception pending. */
    (*env)->ExceptionClear(env);
    free(buf);
    return HBCN_ERR_BOUNDS;
  }
  uint8_t *out = buf + src_len;
  int32_t rc = op(buf, src_len, 0, src_len, out, dst_len, 0, dst_len, level);
  if (rc > 0) {
    (*env)->SetByteArrayRegion(env, dst, dst_off, rc, (const jbyte *) out);
    if ((*env)->ExceptionCheck(env)) {
      (*env)->ExceptionClear(env);
      rc = HBCN_ERR_BOUNDS;
    }
  }
  free(buf);
  return rc;
}

/*
 * Runs op over two direct buffers. src_cap and dst_cap are the buffer
 * capacities, which the core checks the ranges against.
 */
static jint with_buffers(JNIEnv *env, jobject src, jint src_cap, jint src_pos, jint src_len,
                         jobject dst, jint dst_cap, jint dst_pos, jint dst_len, jint level,
                         hbcn_region_op op) {
  if (src == NULL || dst == NULL) {
    return HBCN_ERR_NULL;
  }
  /* NULL address: not a direct buffer, or direct buffer access unsupported. */
  const uint8_t *s = (const uint8_t *) (*env)->GetDirectBufferAddress(env, src);
  uint8_t *d = (uint8_t *) (*env)->GetDirectBufferAddress(env, dst);
  if (s == NULL || d == NULL) {
    return HBCN_ERR_NULL;
  }
  return op(s, src_cap, src_pos, src_len, d, dst_cap, dst_pos, dst_len, level);
}

/*
 * The JNI entry points. Their names follow the Java package of the binding,
 * org.apache.hadoop.hbase.io.compress.natives.lib.jni; they are the only
 * symbols the library exports.
 */
#define HBCN_JNI(cls, method) Java_org_apache_hadoop_hbase_io_compress_natives_lib_jni_##cls##_##method

/* The ABI version is defined once, in LibraryJni.ABI_VERSION; javac -h puts it in the header. */
JNIEXPORT jint JNICALL HBCN_JNI(LibraryJni, abiVersion)(JNIEnv *env, jclass cls) {
  (void) env;
  (void) cls;
  return org_apache_hadoop_hbase_io_compress_natives_lib_jni_LibraryJni_ABI_VERSION;
}

JNIEXPORT jstring JNICALL HBCN_JNI(LibraryJni, buildId)(JNIEnv *env, jclass cls) {
  (void) cls;
  return (*env)->NewStringUTF(env, hbcn_build_id());
}

JNIEXPORT jstring JNICALL HBCN_JNI(LibraryJni, buildInfo)(JNIEnv *env, jclass cls) {
  (void) cls;
  return (*env)->NewStringUTF(env, hbcn_build_info());
}

JNIEXPORT jint JNICALL HBCN_JNI(Lz4Jni, maxCompressedLength)(JNIEnv *env, jclass cls,
                                                             jint src_len) {
  (void) env;
  (void) cls;
  return hbcn_lz4_max_compressed_length(src_len);
}

JNIEXPORT jint JNICALL HBCN_JNI(Lz4Jni, compressBytes)(
    JNIEnv *env, jclass cls, jbyteArray src, jint src_cap, jint src_off, jint src_len,
    jbyteArray dst, jint dst_cap, jint dst_off, jint dst_len, jint level) {
  (void) cls;
  return with_arrays(env, src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len,
                     level, lz4_compress_op);
}

JNIEXPORT jint JNICALL HBCN_JNI(Lz4Jni, compressDirect)(
    JNIEnv *env, jclass cls, jobject src, jint src_cap, jint src_pos, jint src_len,
    jobject dst, jint dst_cap, jint dst_pos, jint dst_len, jint level) {
  (void) cls;
  return with_buffers(env, src, src_cap, src_pos, src_len, dst, dst_cap, dst_pos, dst_len,
                      level, lz4_compress_op);
}

JNIEXPORT jint JNICALL HBCN_JNI(Lz4Jni, decompressBytes)(
    JNIEnv *env, jclass cls, jbyteArray src, jint src_cap, jint src_off, jint src_len,
    jbyteArray dst, jint dst_cap, jint dst_off, jint dst_len) {
  (void) cls;
  return with_arrays(env, src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len,
                     0, lz4_decompress_op);
}

JNIEXPORT jint JNICALL HBCN_JNI(Lz4Jni, compressBytesCopy)(
    JNIEnv *env, jclass cls, jbyteArray src, jint src_cap, jint src_off, jint src_len,
    jbyteArray dst, jint dst_cap, jint dst_off, jint dst_len, jint level) {
  (void) cls;
  return with_array_copies(env, src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len,
                           level, lz4_compress_op);
}

JNIEXPORT jint JNICALL HBCN_JNI(Lz4Jni, decompressBytesCopy)(
    JNIEnv *env, jclass cls, jbyteArray src, jint src_cap, jint src_off, jint src_len,
    jbyteArray dst, jint dst_cap, jint dst_off, jint dst_len) {
  (void) cls;
  return with_array_copies(env, src, src_cap, src_off, src_len, dst, dst_cap, dst_off, dst_len,
                           0, lz4_decompress_op);
}

JNIEXPORT jint JNICALL HBCN_JNI(Lz4Jni, decompressDirect)(
    JNIEnv *env, jclass cls, jobject src, jint src_cap, jint src_pos, jint src_len,
    jobject dst, jint dst_cap, jint dst_pos, jint dst_len) {
  (void) cls;
  return with_buffers(env, src, src_cap, src_pos, src_len, dst, dst_cap, dst_pos, dst_len,
                      0, lz4_decompress_op);
}
