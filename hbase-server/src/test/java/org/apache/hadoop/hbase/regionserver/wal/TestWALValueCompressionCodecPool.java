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
package org.apache.hadoop.hbase.regionserver.wal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.hbase.Cell;
import org.apache.hadoop.hbase.CellBuilderType;
import org.apache.hadoop.hbase.ExtendedCellBuilderFactory;
import org.apache.hadoop.hbase.HBaseCommonTestingUtil;
import org.apache.hadoop.hbase.HBaseConfiguration;
import org.apache.hadoop.hbase.HConstants;
import org.apache.hadoop.hbase.TableName;
import org.apache.hadoop.hbase.client.RegionInfo;
import org.apache.hadoop.hbase.client.RegionInfoBuilder;
import org.apache.hadoop.hbase.io.compress.Compression;
import org.apache.hadoop.hbase.io.util.LRUDictionary;
import org.apache.hadoop.hbase.regionserver.MultiVersionConcurrencyControl;
import org.apache.hadoop.hbase.testclassification.RegionServerTests;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.apache.hadoop.hbase.util.Bytes;
import org.apache.hadoop.hbase.util.CommonFSUtils;
import org.apache.hadoop.hbase.util.EnvironmentEdgeManager;
import org.apache.hadoop.hbase.wal.WAL;
import org.apache.hadoop.hbase.wal.WALEdit;
import org.apache.hadoop.hbase.wal.WALEditInternalHelper;
import org.apache.hadoop.hbase.wal.WALFactory;
import org.apache.hadoop.hbase.wal.WALKeyImpl;
import org.apache.hadoop.hbase.wal.WALStreamReader;
import org.apache.hadoop.io.compress.Decompressor;
import org.apache.hadoop.io.compress.DefaultCodec;
import org.apache.hadoop.io.compress.zlib.BuiltInZlibInflater;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The decompressor of WAL value compression goes back to the codec pool when the compression
 * context is cleared and when a WAL reader is closed, so that the next context borrows it rather
 * than create another. The value compression codec is replaced for the test by one that counts the
 * decompressors it creates.
 */
@Tag(RegionServerTests.TAG)
@Tag(SmallTests.TAG)
public class TestWALValueCompressionCodecPool {

  private static final HBaseCommonTestingUtil UTIL = new HBaseCommonTestingUtil();

  private static final Compression.Algorithm ALGORITHM = Compression.Algorithm.GZ;

  /** Zlib, counting the decompressors it creates. */
  public static class CountingCodec extends DefaultCodec {
    static final AtomicInteger DECOMPRESSORS = new AtomicInteger();

    @Override
    public Decompressor createDecompressor() {
      return new CountedInflater();
    }

    @Override
    public Class<? extends Decompressor> getDecompressorType() {
      return CountedInflater.class;
    }
  }

  /** A zlib decompressor that the counting codec creates. */
  public static class CountedInflater extends BuiltInZlibInflater {
    public CountedInflater() {
      CountingCodec.DECOMPRESSORS.incrementAndGet();
    }
  }

  @BeforeEach
  public void setUp() {
    Configuration conf = HBaseConfiguration.create();
    conf.set(Compression.GZ_CODEC_CLASS_KEY, CountingCodec.class.getName());
    ALGORITHM.reload(conf);
  }

  @AfterEach
  public void tearDown() {
    ALGORITHM.reload(HBaseConfiguration.create());
  }

  private static void roundTrip(CompressionContext ctx, byte[] value) throws Exception {
    byte[] compressed = ctx.getValueCompressor().compress(value, 0, value.length);
    byte[] out = new byte[value.length];
    ctx.getValueCompressor().decompress(new ByteArrayInputStream(compressed), compressed.length,
      out, 0, out.length);
    assertArrayEquals(value, out);
  }

  @Test
  public void testClearReturnsDecompressor() throws Exception {
    int created = CountingCodec.DECOMPRESSORS.get();
    byte[] value = Bytes.toBytes("value-value-value-value-value-value");
    for (int i = 0; i < 3; i++) {
      CompressionContext ctx =
        new CompressionContext(LRUDictionary.class, false, false, true, ALGORITHM);
      roundTrip(ctx, value);
      // and again after a clear, with the decompressor borrowed again
      ctx.clear();
      roundTrip(ctx, value);
      ctx.clear();
    }
    // At most one decompressor was created, the first context's, if the pool had none
    int n = CountingCodec.DECOMPRESSORS.get() - created;
    assertTrue(n <= 1, "decompressors created " + n);
  }

  @Test
  public void testReaderCloseReturnsDecompressor() throws Exception {
    Configuration conf = new Configuration(UTIL.getConfiguration());
    conf.setBoolean(HConstants.ENABLE_WAL_COMPRESSION, true);
    conf.setBoolean(CompressionContext.ENABLE_WAL_VALUE_COMPRESSION, true);
    conf.set(CompressionContext.WAL_VALUE_COMPRESSION_TYPE, ALGORITHM.getName());
    conf.setBoolean(CommonFSUtils.UNSAFE_STREAM_CAPABILITY_ENFORCE, false);
    FileSystem fs = FileSystem.getLocal(conf);
    Path dir = UTIL.getDataTestDir("wal");
    fs.mkdirs(dir);
    Path path = new Path(dir, "wal-" + EnvironmentEdgeManager.currentTime());
    TableName table = TableName.valueOf("t");
    RegionInfo region = RegionInfoBuilder.newBuilder(table).build();
    NavigableMap<byte[], Integer> scopes = new TreeMap<>(Bytes.BYTES_COMPARATOR);
    MultiVersionConcurrencyControl mvcc = new MultiVersionConcurrencyControl();
    try (ProtobufLogWriter writer = new ProtobufLogWriter()) {
      writer.init(fs, path, conf, false, fs.getDefaultBlockSize(path), null);
      for (int i = 0; i < 10; i++) {
        WALEdit edit = new WALEdit();
        WALEditInternalHelper.addExtendedCell(edit,
          ExtendedCellBuilderFactory.create(CellBuilderType.SHALLOW_COPY).setType(Cell.Type.Put)
            .setRow(Bytes.toBytes(i)).setFamily(Bytes.toBytes("f")).setQualifier(Bytes.toBytes("q"))
            .setValue(Bytes.toBytes("value-value-value-" + i)).build());
        writer.append(new WAL.Entry(new WALKeyImpl(region.getEncodedNameAsBytes(), table,
          EnvironmentEdgeManager.currentTime(), mvcc, scopes), edit));
      }
      writer.sync(false);
    }
    int created = CountingCodec.DECOMPRESSORS.get();
    for (int r = 0; r < 3; r++) {
      WALStreamReader reader = WALFactory.createStreamReader(fs, path, conf);
      int entries = 0;
      while (reader.next() != null) {
        entries++;
      }
      assertEquals(10, entries);
      reader.close();
    }
    // Each reader borrowed the decompressor the one before it returned on close
    int n = CountingCodec.DECOMPRESSORS.get() - created;
    assertTrue(n <= 1, "decompressors created " + n);
  }
}
