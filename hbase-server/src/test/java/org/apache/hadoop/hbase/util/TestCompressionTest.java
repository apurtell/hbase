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
package org.apache.hadoop.hbase.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.testclassification.MiscTests;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.io.DataOutputBuffer;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.io.compress.CompressionOutputStream;
import org.apache.hadoop.io.compress.Compressor;
import org.apache.hadoop.io.compress.DefaultCodec;
import org.apache.hadoop.util.NativeCodeLoader;
import org.apache.hadoop.util.ReflectionUtils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Tag(MiscTests.TAG)
@Tag(SmallTests.TAG)
public class TestCompressionTest {

  private static final Logger LOG = LoggerFactory.getLogger(TestCompressionTest.class);

  /**
   * A codec that cannot provide a compressor, standing in for a codec that is not available.
   */
  public static class UnavailableCodec extends DefaultCodec {
    @Override
    public Compressor createCompressor() {
      throw new UnsupportedOperationException("This codec is not available");
    }
  }

  @Test
  public void testExceptionCaching() {
    // A codec class that does not exist is rejected when the algorithm is configured with it
    Configuration conf = new Configuration();
    conf.set(Compression.LZMA_CODEC_CLASS_KEY, "org.apache.hadoop.hbase.io.compress.NoSuchCodec");
    assertThrows(RuntimeException.class, () -> Compression.Algorithm.LZMA.reload(conf));

    // Configure LZMA with a codec that fails to provide a compressor. HBase provides no LZMA codec,
    // so LZMA is not usable without an operator supplied codec in any case.
    conf.set(Compression.LZMA_CODEC_CLASS_KEY, UnavailableCodec.class.getName());
    Compression.Algorithm.LZMA.reload(conf);

    try {
      CompressionTest.testCompression(Compression.Algorithm.LZMA);
      fail(); // always throws
    } catch (IOException e) {
      // there should be a 'cause'.
      assertNotNull(e.getCause());
    }

    // this is testing the caching of the test results.
    try {
      CompressionTest.testCompression(Compression.Algorithm.LZMA);
      fail(); // always throws
    } catch (IOException e) {
      // there should be NO cause because it's a direct exception not wrapped
      assertNull(e.getCause());
    }

    assertFalse(CompressionTest.testCompression("LZMA"));
  }

  @Test
  public void testTestCompression() {
    assertTrue(CompressionTest.testCompression("NONE"));
    assertTrue(CompressionTest.testCompression("GZ"));
    // The defaults for these are HBase's Java codecs, which hbase-server depends on
    assertTrue(CompressionTest.testCompression("SNAPPY"));
    assertTrue(CompressionTest.testCompression("LZ4"));
    assertTrue(CompressionTest.testCompression("LZO"));
    assertTrue(CompressionTest.testCompression("BZIP2"));

    if (NativeCodeLoader.isNativeCodeLoaded()) {
      nativeCodecTest("ZSTD", "zstd", "org.apache.hadoop.io.compress.ZStandardCodec");
    } else {
      // Hadoop nativelib is not available
      LOG.debug("Native code not loaded");
      // This check is useless as it fails with
      // ...DoNotRetryIOException: Compression algorithm 'lzo' previously failed test.
      // assertFalse("LZO", CompressionTest.testCompression("LZO"));
      assertFalse(CompressionTest.testCompression("ZSTD"));
    }
  }

  private boolean isCompressionAvailable(String codecClassName) {
    try {
      Thread.currentThread().getContextClassLoader().loadClass(codecClassName);
      return true;
    } catch (Exception ex) {
      return false;
    }
  }

  /**
   * Verify CompressionTest.testCompression() on a native codec.
   */
  private void nativeCodecTest(String codecName, String libName, String codecClassName) {
    if (isCompressionAvailable(codecClassName)) {
      try {
        if (libName != null) {
          System.loadLibrary(libName);
        }

        try {
          Configuration conf = new Configuration();
          CompressionCodec codec = (CompressionCodec) ReflectionUtils
            .newInstance(conf.getClassByName(codecClassName), conf);

          DataOutputBuffer compressedDataBuffer = new DataOutputBuffer();
          CompressionOutputStream deflateFilter = codec.createOutputStream(compressedDataBuffer);

          byte[] data = new byte[1024];
          DataOutputStream deflateOut =
            new DataOutputStream(new BufferedOutputStream(deflateFilter));
          deflateOut.write(data, 0, data.length);
          deflateOut.flush();
          deflateFilter.finish();

          // Codec class, codec nativelib and Hadoop nativelib with codec JNIs are present
          assertTrue(CompressionTest.testCompression(codecName));
        } catch (UnsatisfiedLinkError e) {
          // Hadoop nativelib does not have codec JNIs.
          // cannot assert the codec here because the current logic of
          // CompressionTest checks only classloading, not the codec
          // usage.
          LOG.debug("No JNI for codec '" + codecName + "' " + e.getMessage());
        } catch (Exception e) {
          LOG.error(codecName, e);
        }
      } catch (UnsatisfiedLinkError e) {
        // nativelib is not available
        LOG.debug("Native lib not available: " + codecName);
        assertFalse(CompressionTest.testCompression(codecName));
      }
    } else {
      // Compression Codec class is not available
      LOG.debug("Codec class not available: " + codecName);
      assertFalse(CompressionTest.testCompression(codecName));
    }
  }
}
