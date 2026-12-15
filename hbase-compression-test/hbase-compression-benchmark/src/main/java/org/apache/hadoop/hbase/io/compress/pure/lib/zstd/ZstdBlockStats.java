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
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.apache.hadoop.hbase.io.compress.benchmark.Algo;
import org.apache.hadoop.hbase.io.compress.benchmark.Impl;
import org.apache.hadoop.hbase.io.compress.benchmark.InputClass;
import org.apache.hadoop.hbase.io.compress.benchmark.Inputs;
import org.apache.hadoop.hbase.io.compress.benchmark.KernelCodec;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Development tool, not part of any product: statistics of the Zstandard blocks the benchmarks
 * decode. For each algorithm, input class and writer it compresses the benchmark inputs, walks the
 * frames (block types, literal section types and sizes, Huffman table logs, sequence counts and
 * table modes) and decodes them with a decoder that records every sequence (lengths, offsets,
 * repeat codes, bits) before handing the work to the real one.
 * <p>
 * Usage: {@code ZstdBlockStats [variants]}; prints one block of text per combination.
 */
@InterfaceAudience.Private
public final class ZstdBlockStats {

  private ZstdBlockStats() {
  }

  /** Sequence statistics, filled by {@link StatsDecoder}. */
  static final class SequenceStats {
    long calls;
    long sequences;
    long[] literalLength = new long[4]; // 0, 1-16, 17-32, more
    long[] matchLength = new long[3]; // up to 16, 17-32, more
    long fastShape; // literal length <= 16 and match length <= 32
    long repeats;
    long[] offset = new long[3]; // under 8, 8-15, 16 or more
    long bits; // bits consumed by values and state updates
    long extraBits;
    long zeroExtraFields; // value fields with no extra bits (of 3 per sequence)
    long longBits; // sequences with more extra bits than the reload threshold
    long literalBytes;
    long matchBytes;
    long[][] fseLog = new long[3][10]; // literal length, offset, match length table logs
    long[] worstBits = new long[64]; // per block, the most bits one sequence may take
    long blocksTwoFit; // blocks whose tables allow two sequences in 56 bits
    long[] sequenceBits = new long[64]; // per sequence, values and state updates
    long pairsFit; // consecutive pairs of a block taking at most 56 bits
    long pairs;
    long[] offsetBits = new long[32]; // per sequence, extra bits of the offset
  }

  /** The most extra bits, and the most state bits, of the first 2^log entries of a table. */
  static int[] worst(long[] decode, int log) {
    int extra = 0;
    int state = 0;
    for (int i = 0; i < 1 << log; i++) {
      extra = Math.max(extra, (int) (decode[i] >>> 32) & 0xFF);
      state = Math.max(state, (int) (decode[i] >>> 40) & 0xFF);
    }
    return new int[] { extra, state };
  }

  /** Records the sequences of each call, then decodes with the tier's decoder. */
  static final class StatsDecoder implements ZstdArraySequenceDecoder {
    final SequenceStats s = new SequenceStats();

    @Override
    public void buildDecodeTable(FiniteStateEntropy.Table table, int[] base, int[] extraBits,
      long[] decode) {
      ZstdArraySequenceDecoder.INSTANCE.buildDecodeTable(table, base, extraBits, decode);
    }

    @Override
    public int decode(byte[] input, int inputOffset, int inputLimit, int sequenceCount,
      long[] llDecode, int llLog, long[] ofDecode, int ofLog, long[] mlDecode, int mlLog,
      int[] previousOffsets, byte[] output, int outputOffset, int outputLimit, int outputStart,
      byte[] literals, int literalsOffset, int literalsLimit) {
      record(input, inputOffset, inputLimit, sequenceCount, llDecode, llLog, ofDecode, ofLog,
        mlDecode, mlLog, previousOffsets.clone());
      return ZstdArraySequenceDecoder.INSTANCE.decode(input, inputOffset, inputLimit, sequenceCount,
        llDecode, llLog, ofDecode, ofLog, mlDecode, mlLog, previousOffsets, output, outputOffset,
        outputLimit, outputStart, literals, literalsOffset, literalsLimit);
    }

    private void record(byte[] in, int start, int limit, int count, long[] llDecode, int llLog,
      long[] ofDecode, int ofLog, long[] mlDecode, int mlLog, int[] history) {
      s.calls++;
      s.fseLog[0][llLog]++;
      s.fseLog[1][ofLog]++;
      s.fseLog[2][mlLog]++;
      int[] wl = worst(llDecode, llLog);
      int[] wo = worst(ofDecode, ofLog);
      int[] wm = worst(mlDecode, mlLog);
      int worstBits = wl[0] + wl[1] + wo[0] + wo[1] + wm[0] + wm[1];
      s.worstBits[Math.min(worstBits, 63)]++;
      if (2 * worstBits <= 56) {
        s.blocksTwoFit++;
      }
      long previousBits = -1;
      // backward bit stream: bit i of the stream is bit (i & 7) of byte start + (i >> 3); reading
      // starts below the end mark, most significant bit first
      int last = in[limit - 1] & 0xFF;
      long[] pos = { (long) (limit - start - 1) * 8 + Util.highestBit(last) };
      int llState = (int) read(in, start, pos, llLog);
      int ofState = (int) read(in, start, pos, ofLog);
      int mlState = (int) read(in, start, pos, mlLog);
      int o0 = history[0];
      int o1 = history[1];
      int o2 = history[2];
      for (int n = 0; n < count; n++) {
        long ll = llDecode[llState];
        long ml = mlDecode[mlState];
        long of = ofDecode[ofState];
        int ofBits = (int) (of >>> 32) & 0xFF;
        int mlBits = (int) (ml >>> 32) & 0xFF;
        int llBits = (int) (ll >>> 32) & 0xFF;
        long before = pos[0];
        int offset = (int) of + (int) read(in, start, pos, ofBits);
        int matchLength = (int) ml + (int) read(in, start, pos, mlBits);
        int literalLength = (int) ll + (int) read(in, start, pos, llBits);
        // as the decoder resolves repeat codes
        if (ofBits <= 1) {
          s.repeats++;
          if ((int) ll == 0) {
            offset++;
          }
          if (offset != 0) {
            int temp = offset == 3 ? o0 - 1 : offset == 1 ? o1 : o2;
            if (temp == 0) {
              temp = 1;
            }
            if (offset != 1) {
              o2 = o1;
            }
            o1 = o0;
            o0 = temp;
            offset = temp;
          } else {
            offset = o0;
          }
        } else {
          o2 = o1;
          o1 = o0;
          o0 = offset;
        }
        s.extraBits += ofBits + mlBits + llBits;
        s.zeroExtraFields += (ofBits == 0 ? 1 : 0) + (mlBits == 0 ? 1 : 0) + (llBits == 0 ? 1 : 0);
        if (ofBits + mlBits + llBits > 31) {
          s.longBits++;
        }
        if (n < count - 1) {
          llState = (int) (ll >>> 48) + (int) read(in, start, pos, (int) (ll >>> 40) & 0xFF);
          mlState = (int) (ml >>> 48) + (int) read(in, start, pos, (int) (ml >>> 40) & 0xFF);
          ofState = (int) (of >>> 48) + (int) read(in, start, pos, (int) (of >>> 40) & 0xFF);
        }
        s.bits += before - pos[0];
        int sequenceBits = (int) (before - pos[0]);
        s.sequenceBits[Math.min(sequenceBits, 63)]++;
        s.offsetBits[ofBits]++;
        if (previousBits >= 0) {
          s.pairs++;
          if (previousBits + sequenceBits <= 56) {
            s.pairsFit++;
          }
          previousBits = -1;
        } else {
          previousBits = sequenceBits;
        }
        s.sequences++;
        s.literalLength[literalLength == 0 ? 0
          : literalLength <= 16 ? 1
          : literalLength <= 32 ? 2
          : 3]++;
        s.matchLength[matchLength <= 16 ? 0 : matchLength <= 32 ? 1 : 2]++;
        if (literalLength <= 16 && matchLength <= 32) {
          s.fastShape++;
        }
        s.offset[offset < 8 ? 0 : offset < 16 ? 1 : 2]++;
        s.literalBytes += literalLength;
        s.matchBytes += matchLength;
      }
    }

    private static long read(byte[] in, int start, long[] pos, int n) {
      long v = 0;
      for (int j = 0; j < n; j++) {
        long i = --pos[0];
        int bit = i < 0 ? 0 : (in[start + (int) (i >>> 3)] >>> (int) (i & 7)) & 1;
        v = (v << 1) | bit;
      }
      return v;
    }
  }

  /** Block statistics from walking the frames. */
  static final class BlockStats {
    long frames;
    long blocks;
    long[] blockType = new long[3]; // raw, RLE, compressed
    long[] literalsType = new long[4]; // raw, RLE, Huffman, treeless
    long huffmanOneStream;
    long huffmanFourStreams;
    long[] tableLog = new long[13];
    long literalBytes;
    long huffmanLiteralBytes;
    long outputBytes;
    long compressedBytes;
    long blocksWithSequences;
    long sequences;
    long[][] modes = new long[3][4]; // literal length, offset, match length x mode
  }

  static void walk(byte[] f, BlockStats b) {
    b.frames++;
    b.compressedBytes += f.length;
    int p = 4;
    int fhd = f[p++] & 0xFF;
    int fcsFlag = fhd >>> 6;
    boolean single = (fhd & 0x20) != 0;
    int dictFlag = fhd & 3;
    if (!single) {
      p++;
    }
    p += new int[] { 0, 1, 2, 4 }[dictFlag];
    p += fcsFlag == 0 ? (single ? 1 : 0) : 1 << fcsFlag;
    boolean lastBlock = false;
    while (!lastBlock) {
      int h = (f[p] & 0xFF) | (f[p + 1] & 0xFF) << 8 | (f[p + 2] & 0xFF) << 16;
      p += 3;
      lastBlock = (h & 1) != 0;
      int type = (h >>> 1) & 3;
      int size = h >>> 3;
      b.blocks++;
      b.blockType[type]++;
      if (type == 0) {
        p += size;
        continue;
      }
      if (type == 1) {
        p += 1;
        continue;
      }
      int end = p + size;
      int q = p;
      int b0 = f[q] & 0xFF;
      int litType = b0 & 3;
      int sizeFormat = (b0 >>> 2) & 3;
      b.literalsType[litType]++;
      int regenerated;
      int compressed;
      if (litType < 2) {
        if ((sizeFormat & 1) == 0) {
          regenerated = b0 >>> 3;
          q += 1;
        } else if (sizeFormat == 1) {
          regenerated = (b0 >>> 4) + ((f[q + 1] & 0xFF) << 4);
          q += 2;
        } else {
          regenerated = (b0 >>> 4) + ((f[q + 1] & 0xFF) << 4) + ((f[q + 2] & 0xFF) << 12);
          q += 3;
        }
        q += litType == 0 ? regenerated : 1;
      } else {
        long hdr = (f[q] & 0xFFL) | (f[q + 1] & 0xFFL) << 8 | (f[q + 2] & 0xFFL) << 16
          | (f[q + 3] & 0xFFL) << 24 | (f[q + 4] & 0xFFL) << 32;
        int headerSize;
        if (sizeFormat < 2) {
          regenerated = (int) (hdr >>> 4) & 0x3FF;
          compressed = (int) (hdr >>> 14) & 0x3FF;
          headerSize = 3;
        } else if (sizeFormat == 2) {
          regenerated = (int) (hdr >>> 4) & 0x3FFF;
          compressed = (int) (hdr >>> 18) & 0x3FFF;
          headerSize = 4;
        } else {
          regenerated = (int) (hdr >>> 4) & 0x3FFFF;
          compressed = (int) (hdr >>> 22) & 0x3FFFF;
          headerSize = 5;
        }
        if (sizeFormat == 0) {
          b.huffmanOneStream++;
        } else {
          b.huffmanFourStreams++;
        }
        b.huffmanLiteralBytes += regenerated;
        q += headerSize;
        if (litType == 2) {
          Huffman huffman = new Huffman();
          huffman.readTable(f, q, compressed);
          b.tableLog[huffman.getTableLog()]++;
        }
        q += compressed;
      }
      b.literalBytes += regenerated;
      int s0 = f[q] & 0xFF;
      int sequences;
      if (s0 == 0) {
        sequences = 0;
        q += 1;
      } else if (s0 < 128) {
        sequences = s0;
        q += 1;
      } else if (s0 < 255) {
        sequences = ((s0 - 128) << 8) + (f[q + 1] & 0xFF);
        q += 2;
      } else {
        sequences = (f[q + 1] & 0xFF) + ((f[q + 2] & 0xFF) << 8) + 0x7F00;
        q += 3;
      }
      if (sequences > 0) {
        b.blocksWithSequences++;
        b.sequences += sequences;
        int modes = f[q] & 0xFF;
        b.modes[0][modes >>> 6]++;
        b.modes[1][(modes >>> 4) & 3]++;
        b.modes[2][(modes >>> 2) & 3]++;
      }
      p = end;
    }
  }

  public static void main(String[] args) throws Exception {
    int variants = args.length > 0 ? Integer.parseInt(args[0]) : 16;
    for (Algo algo : new Algo[] { Algo.ZSTD_1, Algo.ZSTD_3, Algo.ZSTD_9 }) {
      for (InputClass inputClass : new InputClass[] { InputClass.BLOCK_KV,
        InputClass.BLOCK_FAST_DIFF }) {
        for (Impl writer : new Impl[] { Impl.JNI, Impl.JAVA }) {
          report(algo, inputClass, writer, Inputs.variants(inputClass, variants));
        }
      }
    }
  }

  private static void report(Algo algo, InputClass inputClass, Impl writer,
    List<Inputs.Input> inputs) throws Exception {
    KernelCodec codec = KernelCodec.create(algo, writer);
    StatsDecoder decoder = new StatsDecoder();
    ZstdFrameDecompressor frames = new ZstdFrameDecompressor(decoder);
    BlockStats b = new BlockStats();
    for (Inputs.Input input : inputs) {
      byte[] data = input.getData();
      byte[] buf = new byte[codec.maxCompressedLength(data.length)];
      byte[] f = Arrays.copyOf(buf, codec.compress(data, data.length, buf));
      walk(f, b);
      b.outputBytes += data.length;
      byte[] out = new byte[data.length];
      int n = frames.decompress(f, 0, f.length, out, 0, out.length);
      if (n != data.length || !Arrays.equals(out, data)) {
        throw new IllegalStateException("round trip failed");
      }
    }
    SequenceStats s = decoder.s;
    double seq = s.sequences;
    System.out.printf(Locale.ROOT, "== %s %s writer=%s frames=%d%n", algo, inputClass, writer,
      b.frames);
    System.out.printf(Locale.ROOT,
      "blocks %d (raw %d, rle %d, compressed %d); per frame: output %.0f B, compressed %.0f B"
        + " (ratio %.2f)%n",
      b.blocks, b.blockType[0], b.blockType[1], b.blockType[2], b.outputBytes / (double) b.frames,
      b.compressedBytes / (double) b.frames, b.outputBytes / (double) b.compressedBytes);
    System.out.printf(Locale.ROOT,
      "literals: raw %d, rle %d, huffman %d, treeless %d; 1 stream %d, 4 streams %d;"
        + " literal bytes %.1f%% of output; table logs %s%n",
      b.literalsType[0], b.literalsType[1], b.literalsType[2], b.literalsType[3],
      b.huffmanOneStream, b.huffmanFourStreams, 100.0 * b.literalBytes / b.outputBytes,
      histogram(b.tableLog));
    System.out.printf(Locale.ROOT,
      "sequences: %d in %d blocks, %.0f per block, %.1f output bytes per sequence;"
        + " modes ll %s of %s ml %s (predefined, rle, compressed, repeat)%n",
      s.sequences, b.blocksWithSequences, seq / b.blocksWithSequences, b.outputBytes / seq,
      Arrays.toString(b.modes[0]), Arrays.toString(b.modes[1]), Arrays.toString(b.modes[2]));
    System.out.printf(Locale.ROOT,
      "literal length 0 / 1-16 / 17-32 / >32: %.1f / %.1f / %.1f / %.1f %%; mean %.1f%n",
      pct(s.literalLength[0], seq), pct(s.literalLength[1], seq), pct(s.literalLength[2], seq),
      pct(s.literalLength[3], seq), s.literalBytes / seq);
    System.out.printf(Locale.ROOT,
      "match length <=16 / 17-32 / >32: %.1f / %.1f / %.1f %%; mean %.1f;"
        + " ll<=16 and ml<=32: %.1f %%%n",
      pct(s.matchLength[0], seq), pct(s.matchLength[1], seq), pct(s.matchLength[2], seq),
      s.matchBytes / seq, pct(s.fastShape, seq));
    System.out.printf(Locale.ROOT,
      "repeat codes %.1f %%; offsets <8 / 8-15 / >=16: %.1f / %.1f / %.1f %%%n",
      pct(s.repeats, seq), pct(s.offset[0], seq), pct(s.offset[1], seq), pct(s.offset[2], seq));
    System.out.printf(Locale.ROOT,
      "bits per sequence %.1f (extra bits %.1f); value fields without extra bits %.1f of 3;"
        + " sequences above the reload threshold %.2f %%%n",
      s.bits / seq, s.extraBits / seq, s.zeroExtraFields / seq, pct(s.longBits, seq));
    System.out.printf(Locale.ROOT,
      "fse logs ll %s of %s ml %s; worst bits per sequence by tables, per block %s;"
        + " blocks allowing two sequences in 56 bits %d of %d%n",
      histogram(s.fseLog[0]), histogram(s.fseLog[1]), histogram(s.fseLog[2]),
      histogram(s.worstBits), s.blocksTwoFit, s.calls);
    long upTo28 = 0;
    long upTo32 = 0;
    for (int i = 0; i < 64; i++) {
      upTo28 += i <= 28 ? s.sequenceBits[i] : 0;
      upTo32 += i <= 32 ? s.sequenceBits[i] : 0;
    }
    long offsetOver16 = 0;
    for (int i = 17; i < 32; i++) {
      offsetOver16 += s.offsetBits[i];
    }
    System.out.printf(Locale.ROOT,
      "bits per sequence <=28 / <=32: %.1f / %.1f %%; max %d; pairs in 56 bits %.1f %%;"
        + " offset extra bits %s (over 16: %.2f %%)%n",
      pct(upTo28, seq), pct(upTo32, seq), maxIndex(s.sequenceBits), pct(s.pairsFit, s.pairs),
      histogram(s.offsetBits), pct(offsetOver16, seq));
  }

  private static int maxIndex(long[] h) {
    int m = -1;
    for (int i = 0; i < h.length; i++) {
      if (h[i] != 0) {
        m = i;
      }
    }
    return m;
  }

  private static double pct(long n, double d) {
    return 100.0 * n / d;
  }

  private static String histogram(long[] h) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < h.length; i++) {
      if (h[i] != 0) {
        sb.append(sb.length() == 0 ? "" : " ").append(i).append(':').append(h[i]);
      }
    }
    return sb.length() == 0 ? "-" : sb.toString();
  }
}
