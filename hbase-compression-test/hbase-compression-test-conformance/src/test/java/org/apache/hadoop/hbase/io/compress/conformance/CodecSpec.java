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
package org.apache.hadoop.hbase.io.compress.conformance;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.HBaseConfiguration;
import org.apache.hadoop.io.compress.CompressionCodec;
import org.apache.hadoop.util.ReflectionUtils;

/**
 * A codec taking part in the conformance matrix: a codec class with the settings it is used with,
 * the format it writes, and the library behind it.
 */
public final class CodecSpec {

  /** Whether the codec is one of the Java codecs under test or an existing codec. */
  public enum Role {
    NEW,
    EXISTING
  }

  private static final Configuration BASE = HBaseConfiguration.create();

  private final Algo algo;
  private final String id;
  private final Role role;
  private final String className;
  private final Map<String, String> settings;
  private final String format;
  private final Set<String> alsoReads;
  private final String library;
  private final boolean reader;
  private final boolean writer;
  private final boolean streamOnly;
  private final boolean pureJava;
  private final Supplier<String> unavailable;
  private final Map<Surface, String> limitations;
  private final String note;

  private CodecSpec(Builder b) {
    this.algo = b.algo;
    this.id = b.id;
    this.role = b.role;
    this.className = b.className;
    this.settings = Collections.unmodifiableMap(new LinkedHashMap<>(b.settings));
    this.format = b.format;
    this.alsoReads = Collections.unmodifiableSet(new LinkedHashSet<>(b.alsoReads));
    this.library = b.library;
    this.reader = b.reader;
    this.writer = b.writer;
    this.streamOnly = b.streamOnly;
    this.pureJava = b.pureJava;
    this.unavailable = b.unavailable;
    this.limitations = Collections.unmodifiableMap(new EnumMap<>(b.limitations));
    this.note = b.note;
  }

  public Algo getAlgo() {
    return algo;
  }

  /** A short name, unique within the algorithm, used in the report. */
  public String getId() {
    return id;
  }

  public Role getRole() {
    return role;
  }

  public boolean isNew() {
    return role == Role.NEW;
  }

  public String getClassName() {
    return className;
  }

  public Map<String, String> getSettings() {
    return settings;
  }

  /**
   * The format the codec writes. A codec is expected to read the output of codecs that write its
   * format or one it also reads, see {@link #reads(String)}, and expected not to read any other.
   */
  public String getFormat() {
    return format;
  }

  /**
   * Whether the codec, as a reader, is expected to read the given format: its own, or one it also
   * reads, as the Java Zstandard codec reads both Zstandard formats.
   */
  public boolean reads(String writerFormat) {
    return format.equals(writerFormat) || alsoReads.contains(writerFormat);
  }

  /** The formats other than its own that the codec reads. */
  public Set<String> getAlsoReads() {
    return alsoReads;
  }

  public String getLibrary() {
    return library;
  }

  /**
   * Whether the codec also takes part as a reader. Variants that differ only in compression
   * settings, such as levels, are writers only, since the settings do not affect reading.
   */
  public boolean isReader() {
    return reader;
  }

  /** Whether the codec takes part as a writer. */
  public boolean isWriter() {
    return writer;
  }

  /**
   * Whether the codec is used only on the surfaces that create compressors directly from the codec.
   * Variants of a codec class that differ in their settings are, because the surfaces that go
   * through {@code Compression.Algorithm} take compressors from a pool shared by every
   * configuration of the class.
   */
  public boolean isStreamOnly() {
    return streamOnly;
  }

  /**
   * Whether the codec runs only Java code, so that its output does not depend on the platform or on
   * the version of a native library. The output of a codec backed by native code may differ from
   * one platform to another, for the same input and settings, and still be valid.
   */
  public boolean isPureJava() {
    return pureJava;
  }

  /** Why the codec cannot be used in this JVM, or null if it can. */
  public String unavailableReason() {
    return unavailable == null ? null : unavailable.get();
  }

  /** Why the codec cannot be used on the surface, or null if it can. */
  public String limitation(Surface surface) {
    return limitations.get(surface);
  }

  public String getNote() {
    return note;
  }

  /** A configuration for this codec on the given surface, on the writing or the reading side. */
  public Configuration conf(Surface surface, boolean writing) {
    Configuration conf = new Configuration(BASE);
    conf.set(algo.getCodecClassKey(), className);
    for (Map.Entry<String, String> e : settings.entrySet()) {
      conf.set(e.getKey(), e.getValue());
    }
    int bufferSize = writing ? surface.getWriterBufferSize() : surface.getReaderBufferSize();
    if (bufferSize > 0 && algo.isBlockFramed()) {
      conf.setInt(algo.getHBaseBufferSizeKey(), bufferSize);
      if (algo.getHadoopBufferSizeKey() != null) {
        conf.setInt(algo.getHadoopBufferSizeKey(), bufferSize);
      }
    }
    if (algo.getAllowByteBuffKey() != null) {
      conf.setBoolean(algo.getAllowByteBuffKey(), surface.allowsByteBuffDecompression());
    }
    return conf;
  }

  /** A new instance of the codec class, configured with the given configuration. */
  public CompressionCodec newCodec(Configuration conf) {
    try {
      Class<?> c = Class.forName(className);
      return (CompressionCodec) ReflectionUtils.newInstance(c, conf);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public String toString() {
    return algo + "/" + id;
  }

  static Builder builder(Algo algo, String id, Role role, String className) {
    return new Builder(algo, id, role, className);
  }

  static final class Builder {
    private final Algo algo;
    private final String id;
    private final Role role;
    private final String className;
    private final Map<String, String> settings = new LinkedHashMap<>();
    private String format;
    private final Set<String> alsoReads = new LinkedHashSet<>();
    private String library;
    private boolean reader = true;
    private boolean writer = true;
    private boolean streamOnly;
    private boolean pureJava;
    private Supplier<String> unavailable;
    private final Map<Surface, String> limitations = new EnumMap<>(Surface.class);
    private String note;

    private Builder(Algo algo, String id, Role role, String className) {
      this.algo = algo;
      this.id = id;
      this.role = role;
      this.className = className;
    }

    Builder set(String key, String value) {
      settings.put(key, value);
      return this;
    }

    Builder format(String format) {
      this.format = format;
      return this;
    }

    /** A format other than the one it writes that the codec reads. */
    Builder alsoReads(String format) {
      alsoReads.add(format);
      return this;
    }

    Builder library(String library) {
      this.library = library;
      return this;
    }

    /** A writer-only variant, used only on the surfaces that create compressors directly. */
    Builder variant() {
      this.reader = false;
      this.streamOnly = true;
      return this;
    }

    /** A reader only: a codec that reads the format but cannot write it. */
    Builder readerOnly() {
      this.writer = false;
      return this;
    }

    /** The codec runs only Java code. */
    Builder pureJava() {
      this.pureJava = true;
      return this;
    }

    Builder unavailableWhen(Supplier<String> unavailable) {
      this.unavailable = unavailable;
      return this;
    }

    Builder limitation(Surface surface, String reason) {
      limitations.put(surface, reason);
      return this;
    }

    Builder note(String note) {
      this.note = note;
      return this;
    }

    CodecSpec build() {
      if (format == null || library == null) {
        throw new IllegalStateException("format and library are required for " + id);
      }
      return new CodecSpec(this);
    }
  }
}
