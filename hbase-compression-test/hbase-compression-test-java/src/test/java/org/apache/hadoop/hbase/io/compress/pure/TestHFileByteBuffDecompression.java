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
package org.apache.hadoop.hbase.io.compress.pure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.hbase.ExtendedCell;
import org.apache.hadoop.hbase.HBaseTestingUtil;
import org.apache.hadoop.hbase.KeyValueUtil;
import org.apache.hadoop.hbase.io.ByteBuffAllocator;
import org.apache.hadoop.hbase.io.compress.ByteBuffDecompressor;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.compress.HFileTestBase;
import org.apache.hadoop.hbase.io.hfile.CacheConfig;
import org.apache.hadoop.hbase.io.hfile.HFile;
import org.apache.hadoop.hbase.io.hfile.HFileScanner;
import org.apache.hadoop.hbase.nio.ByteBuff;
import org.apache.hadoop.hbase.testclassification.IOTests;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * HFile round trips with each Java codec, reading blocks through the codec's ByteBuff decompressor,
 * with heap buffers and with pooled direct buffers small enough that blocks span several of them.
 * Each codec is wrapped so the test can count the blocks that took the ByteBuff path, and check
 * that none do when the path is configured off.
 */
@Tag(IOTests.TAG)
@Tag(SmallTests.TAG)
public class TestHFileByteBuffDecompression extends HFileTestBase {

  /** Blocks decompressed through a counting decompressor, for any codec. */
  static final AtomicInteger DECOMPRESSED = new AtomicInteger();

  public static class CountingSnappyCodec extends SnappyCodec {
    @Override
    public Class<? extends ByteBuffDecompressor> getByteBuffDecompressorType() {
      return Counting.class;
    }

    @Override
    public ByteBuffDecompressor createByteBuffDecompressor() {
      return new Counting();
    }

    static class Counting extends SnappyByteBuffDecompressor {
      Counting() {
        super(true);
      }

      @Override
      public int decompress(ByteBuff output, ByteBuff input, int inputLen) throws IOException {
        DECOMPRESSED.incrementAndGet();
        return super.decompress(output, input, inputLen);
      }
    }
  }

  public static class CountingLz4Codec extends Lz4Codec {
    @Override
    public Class<? extends ByteBuffDecompressor> getByteBuffDecompressorType() {
      return Counting.class;
    }

    @Override
    public ByteBuffDecompressor createByteBuffDecompressor() {
      return new Counting();
    }

    static class Counting extends Lz4ByteBuffDecompressor {
      Counting() {
        super(true);
      }

      @Override
      public int decompress(ByteBuff output, ByteBuff input, int inputLen) throws IOException {
        DECOMPRESSED.incrementAndGet();
        return super.decompress(output, input, inputLen);
      }
    }
  }

  public static class CountingLzoCodec extends LzoCodec {
    @Override
    public Class<? extends ByteBuffDecompressor> getByteBuffDecompressorType() {
      return Counting.class;
    }

    @Override
    public ByteBuffDecompressor createByteBuffDecompressor() {
      return new Counting();
    }

    static class Counting extends LzoByteBuffDecompressor {
      Counting() {
        super(true);
      }

      @Override
      public int decompress(ByteBuff output, ByteBuff input, int inputLen) throws IOException {
        DECOMPRESSED.incrementAndGet();
        return super.decompress(output, input, inputLen);
      }
    }
  }

  public static class CountingZstdCodec extends ZstdCodec {
    @Override
    public Class<? extends ByteBuffDecompressor> getByteBuffDecompressorType() {
      return Counting.class;
    }

    @Override
    public ByteBuffDecompressor createByteBuffDecompressor() {
      return new Counting();
    }

    static class Counting extends ZstdByteBuffDecompressor {
      Counting() {
        super(true);
      }

      @Override
      public int decompress(ByteBuff output, ByteBuff input, int inputLen) throws IOException {
        DECOMPRESSED.incrementAndGet();
        return super.decompress(output, input, inputLen);
      }
    }
  }

  private static final Object[][] CODECS = {
    { Compression.Algorithm.SNAPPY, Compression.SNAPPY_CODEC_CLASS_KEY, CountingSnappyCodec.class,
      SnappyCodec.SNAPPY_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY },
    { Compression.Algorithm.LZ4, Compression.LZ4_CODEC_CLASS_KEY, CountingLz4Codec.class,
      Lz4Codec.LZ4_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY },
    { Compression.Algorithm.LZO, Compression.LZO_CODEC_CLASS_KEY, CountingLzoCodec.class,
      LzoCodec.LZO_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY },
    { Compression.Algorithm.ZSTD, Compression.ZSTD_CODEC_CLASS_KEY, CountingZstdCodec.class,
      ZstdCodec.ZSTD_ALLOW_BYTE_BUFF_DECOMPRESSION_KEY } };

  @BeforeAll
  public static void setUpBeforeClass() throws Exception {
    HFileTestBase.setUpBeforeClass();
  }

  @AfterAll
  public static void tearDownAfterClass() {
    // Put back the codecs the other tests in this JVM expect. There is no default LZO codec on
    // the classpath, so use the Java one, as the other LZO tests here do.
    Configuration conf = new Configuration();
    conf.set(Compression.LZO_CODEC_CLASS_KEY, LzoCodec.class.getName());
    for (Object[] c : CODECS) {
      ((Compression.Algorithm) c[0]).reload(conf);
    }
  }

  private static Configuration configure(Object[] c, boolean allow) {
    Configuration conf = new Configuration(TEST_UTIL.getConfiguration());
    conf.set((String) c[1], ((Class<?>) c[2]).getName());
    conf.setBoolean((String) c[3], allow);
    ((Compression.Algorithm) c[0]).reload(conf);
    return conf;
  }

  private static Path newPath(Object[] c) {
    return new Path(TEST_UTIL.getDataTestDir(),
      c[0] + "-" + HBaseTestingUtil.getRandomUUID().toString() + ".hfile");
  }

  /** Writes and reads an HFile with heap block buffers, through the ByteBuff path. */
  @Test
  public void testHeapBuffers() throws Exception {
    for (Object[] c : CODECS) {
      Configuration conf = configure(c, true);
      DECOMPRESSED.set(0);
      doTest(conf, newPath(c), (Compression.Algorithm) c[0]);
      assertTrue(DECOMPRESSED.get() > 0, c[0] + ": no block took the ByteBuff path");
    }
  }

  /** With the setting off, the same files are read through the stream path. */
  @Test
  public void testStreamPathWhenNotAllowed() throws Exception {
    for (Object[] c : CODECS) {
      Configuration conf = configure(c, false);
      DECOMPRESSED.set(0);
      doTest(conf, newPath(c), (Compression.Algorithm) c[0]);
      assertEquals(0, DECOMPRESSED.get(), c[0] + ": a block took the ByteBuff path");
    }
  }

  /**
   * Reads each file again with block buffers from a pool of small direct buffers, so that most
   * blocks are multi-buffer ByteBuffs, and compares the cells with the heap read.
   */
  @Test
  public void testPooledDirectBuffers() throws Exception {
    for (Object[] c : CODECS) {
      Configuration conf = configure(c, true);
      Path path = newPath(c);
      doTest(conf, path, (Compression.Algorithm) c[0]);
      List<ExtendedCell> expected = readAll(conf, path, new CacheConfig(conf));

      Configuration poolConf = new Configuration(conf);
      poolConf.setInt(ByteBuffAllocator.BUFFER_SIZE_KEY, 1024);
      poolConf.setInt(ByteBuffAllocator.MIN_ALLOCATE_SIZE_KEY, 0);
      poolConf.setInt(ByteBuffAllocator.MAX_BUFFER_COUNT_KEY, 4096);
      ByteBuffAllocator allocator = ByteBuffAllocator.create(poolConf, true);
      DECOMPRESSED.set(0);
      List<ExtendedCell> actual =
        readAll(conf, path, new CacheConfig(poolConf, null, null, allocator));
      assertTrue(DECOMPRESSED.get() > 0, c[0] + ": no block took the ByteBuff path");
      assertEquals(expected.size(), actual.size(), c[0] + ": cell count");
      for (int i = 0; i < expected.size(); i++) {
        assertEquals(expected.get(i), actual.get(i), c[0] + ": cell " + i);
      }
    }
  }

  private static List<ExtendedCell> readAll(Configuration conf, Path path, CacheConfig cacheConf)
    throws IOException {
    List<ExtendedCell> cells = new ArrayList<>();
    HFile.Reader reader = HFile.createReader(FS, path, cacheConf, true, conf);
    try (HFileScanner scanner = reader.getScanner(conf, false, false)) {
      assertTrue(scanner.seekTo(), "Initial seekTo failed");
      do {
        // Copy each cell, since its block buffer goes back to the pool
        cells.add(KeyValueUtil.copyToNewKeyValue(scanner.getCell()));
      } while (scanner.next());
    } finally {
      reader.close();
    }
    return cells;
  }
}
