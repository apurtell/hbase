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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.luben.zstd.Zstd;
import java.util.Arrays;
import java.util.Objects;
import java.util.SplittableRandom;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Compares the sequence decoder of the selected tier with
 * {@link ZstdArraySequenceDecoderReference}, a copy of the decoder before its fast path for short
 * sequences, by decoding the same Zstandard frames with a frame decompressor using each.
 * <p>
 * Valid frames, written by zstd-jni at levels from negative to high, must decode with both to the
 * data that was compressed. Frames from inputs built to give many sequences close to the limits of
 * the fast path (literal runs, match lengths and offsets around its bounds, and blocks ending at
 * every distance from them) are decoded into outputs of exactly the needed size and of one byte
 * less. Corrupted frames, with flipped bits, truncation or spliced data, must give the same result
 * from both: the same output, or the same exception and message. Input and output are slices in the
 * middle of larger arrays whose other bytes are checked afterwards, or end at the end of their
 * arrays, so that any access past them fails.
 * <p>
 * All inputs are generated from fixed seeds. The tier is the one the JVM selects, or the one the
 * test execution forces.
 */
@Tag(SmallTests.TAG)
public class TestZstdSequenceDecoderDifferential {

  private static final Logger LOG =
    LoggerFactory.getLogger(TestZstdSequenceDecoderDifferential.class);

  private static final long SEED = 0x5a53657144696666L;
  private static final int GUARD = 41;
  private static final byte GUARD_BYTE = (byte) 0x5C;
  private static final int[] LEVELS = { -5, -1, 1, 2, 3, 5, 8, 12, 19 };

  /** What a decode did: the decoded bytes, or the exception and its message. */
  static final class Outcome {
    final byte[] bytes;
    final String error;

    Outcome(byte[] bytes, String error) {
      this.bytes = bytes;
      this.error = error;
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Outcome)) {
        return false;
      }
      Outcome other = (Outcome) o;
      return Arrays.equals(bytes, other.bytes) && Objects.equals(error, other.error);
    }

    @Override
    public int hashCode() {
      return Objects.hash(Arrays.hashCode(bytes), error);
    }

    @Override
    public String toString() {
      return error != null ? error : "decoded " + bytes.length + " bytes";
    }
  }

  /**
   * Decodes {@code frame} with a frame decompressor using the given sequence decoder, into an
   * output of {@code capacity} bytes. With {@code atEnd} the input and output end at the end of
   * their arrays; otherwise they are surrounded by guard bytes, which must be unchanged.
   */
  private static Outcome decode(ZstdArraySequenceDecoder sequenceDecoder, byte[] frame,
    int capacity, boolean atEnd) {
    int pad = atEnd ? 0 : GUARD;
    byte[] input = new byte[GUARD + frame.length + pad];
    Arrays.fill(input, GUARD_BYTE);
    System.arraycopy(frame, 0, input, GUARD, frame.length);
    byte[] output = new byte[GUARD + capacity + pad];
    Arrays.fill(output, GUARD_BYTE);
    Outcome outcome;
    try {
      int n = new ZstdFrameDecompressor(sequenceDecoder).decompress(input, GUARD,
        GUARD + frame.length, output, GUARD, GUARD + capacity);
      outcome = new Outcome(Arrays.copyOfRange(output, GUARD, GUARD + n), null);
    } catch (RuntimeException e) {
      outcome = new Outcome(null, e.getClass().getName() + ": " + e.getMessage());
    }
    for (int i = 0; i < output.length; i++) {
      if (i < GUARD || i >= GUARD + capacity) {
        assertEquals(GUARD_BYTE, output[i], "output guard byte " + i + " changed");
      }
    }
    for (int i = 0; i < frame.length; i++) {
      assertEquals(frame[i], input[GUARD + i], "input byte " + i + " changed");
    }
    return outcome;
  }

  private static void compare(byte[] frame, int capacity, byte[] expected, String what) {
    for (boolean atEnd : new boolean[] { false, true }) {
      Outcome reference = decode(new ZstdArraySequenceDecoderReference(), frame, capacity, atEnd);
      Outcome actual = decode(ZstdArraySequenceDecoder.INSTANCE, frame, capacity, atEnd);
      assertEquals(reference, actual, what + ", at end " + atEnd);
      if (expected != null) {
        assertTrue(reference.bytes != null, what + ": " + reference);
        assertArrayEquals(expected, reference.bytes, what);
      }
    }
  }

  /** Text with short repeats, like the keys and values of cells. */
  private static byte[] cellLike(SplittableRandom random, int n) {
    String[] words = { "row", "family", "qualifier", "value", "t042/u", "ACTIVE", ",", ":", "d" };
    byte[] b = new byte[n];
    int i = 0;
    while (i < n) {
      String w = words[random.nextInt(words.length)];
      if (random.nextInt(4) == 0) {
        w = Long.toString(random.nextLong(1L << random.nextInt(1, 40)));
      }
      for (int k = 0; k < w.length() && i < n; k++) {
        b[i++] = (byte) w.charAt(k);
      }
    }
    return b;
  }

  /**
   * Literal runs and matches with lengths and offsets around the bounds of the fast path: runs of
   * random bytes up to 40 long, then copies of 3 to 40 bytes from 1 to 40 bytes back, or from
   * further back.
   */
  private static byte[] nearBounds(SplittableRandom random, int n) {
    byte[] b = new byte[n];
    int i = 0;
    while (i < n) {
      int literals = random.nextInt(4) == 0 ? random.nextInt(14, 19) : random.nextInt(0, 41);
      for (int k = 0; k < literals && i < n; k++) {
        b[i++] = (byte) random.nextInt();
      }
      int length = random.nextInt(4) == 0 ? random.nextInt(30, 35) : random.nextInt(3, 41);
      int offset = random.nextInt(3) == 0 ? random.nextInt(6, 11) : random.nextInt(1, 41);
      if (random.nextInt(8) == 0) {
        offset = random.nextInt(1, 70000);
      }
      if (offset > i) {
        continue;
      }
      for (int k = 0; k < length && i < n; k++, i++) {
        b[i] = b[i - offset];
      }
    }
    return b;
  }

  /** Runs and short periods, for matches at offsets below eight. */
  private static byte[] shortPeriods(SplittableRandom random, int n) {
    byte[] b = new byte[n];
    int i = 0;
    while (i < n) {
      int period = random.nextInt(1, 10);
      int run = random.nextInt(1, 200);
      for (int k = 0; k < run && i < n; k++, i++) {
        b[i] = k < period ? (byte) random.nextInt(4) : b[i - period];
      }
    }
    return b;
  }

  private static byte[] input(SplittableRandom random, int kind, int n) {
    switch (kind) {
      case 0:
        return cellLike(random, n);
      case 1:
        return nearBounds(random, n);
      case 2:
        return shortPeriods(random, n);
      default:
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }
  }

  private static int size(SplittableRandom random) {
    switch (random.nextInt(4)) {
      case 0:
        return random.nextInt(1, 200);
      case 1:
        return random.nextInt(200, 4096);
      case 2:
        return random.nextInt(4096, 70000);
      default:
        // more than one block
        return random.nextInt(128 * 1024, 300 * 1024);
    }
  }

  @Test
  public void testValidFrames() {
    LOG.info("Sequence decoder {}", ZstdArraySequenceDecoder.INSTANCE.getClass().getName());
    SplittableRandom random = new SplittableRandom(SEED);
    for (int c = 0; c < 400; c++) {
      int kind = c % 4;
      byte[] data = input(random, kind, size(random));
      int level = LEVELS[random.nextInt(LEVELS.length)];
      byte[] frame = Zstd.compress(data, level);
      String what = "case " + c + ", kind " + kind + ", " + data.length + " bytes, level " + level;
      compare(frame, data.length, data, what);
      // one byte too little room fails the same way with both
      compare(frame, data.length - 1, null, what + ", one byte short");
    }
  }

  @Test
  public void testValidFramesEndingNearBounds() {
    // the last sequences of a block, at every distance from the end of the output
    SplittableRandom random = new SplittableRandom(SEED + 1);
    for (int c = 0; c < 200; c++) {
      byte[] head = nearBounds(random, random.nextInt(64, 2000));
      for (int tail = 0; tail <= 72; tail += 1 + random.nextInt(3)) {
        byte[] data = Arrays.copyOf(head, head.length + tail);
        for (int i = head.length; i < data.length; i++) {
          data[i] = random.nextInt(3) == 0 ? (byte) random.nextInt() : data[i - 1 - (i % 9)];
        }
        int level = LEVELS[random.nextInt(LEVELS.length)];
        byte[] frame = Zstd.compress(data, level);
        String what = "case " + c + ", tail " + tail + ", level " + level;
        compare(frame, data.length, data, what);
      }
    }
  }

  @Test
  public void testCorruptedFrames() {
    SplittableRandom random = new SplittableRandom(SEED + 2);
    for (int c = 0; c < 1500; c++) {
      int kind = c % 4;
      byte[] data = input(random, kind, random.nextInt(1, 70000));
      byte[] frame = Zstd.compress(data, LEVELS[random.nextInt(LEVELS.length)]);
      int capacity = random.nextInt(4) == 0 ? random.nextInt(data.length + 1) : data.length;
      switch (random.nextInt(3)) {
        case 0:
          // flipped bits, mostly in the sequences section at the end of the block
          for (int k = random.nextInt(1, 5); k > 0; k--) {
            int position = random.nextBoolean()
              ? frame.length - 1 - random.nextInt(Math.min(frame.length, 64))
              : random.nextInt(frame.length);
            frame[position] ^= (byte) (1 << random.nextInt(8));
          }
          break;
        case 1:
          // truncated
          frame = Arrays.copyOf(frame, random.nextInt(1, frame.length + 1));
          break;
        default:
          // a run of random bytes
          int start = random.nextInt(frame.length);
          int end = Math.min(frame.length, start + random.nextInt(1, 16));
          for (int i = start; i < end; i++) {
            frame[i] = (byte) random.nextInt();
          }
      }
      compare(frame, capacity, null, "case " + c + ", kind " + kind);
    }
  }
}
