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
package org.apache.hadoop.hbase.io.compress.pure.lib.lz4;

import static org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Constants.LAST_LITERAL_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.lz4.Lz4Constants.MIN_MATCH;

import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.Tier;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * LZ4 block decoder specialized for byte arrays.
 * <p>
 * It decodes the same format as {@link Lz4RawDecompressor}, which serves every kind of memory, and
 * accepts and rejects exactly the same inputs, with the same exceptions. Memory is addressed with
 * int indexes into the arrays, so the JIT compiles plain array accesses with no dispatch on the
 * kind of memory.
 * <p>
 * The decoder has two parts. A fast loop decodes the common sequence, whose literal and match
 * lengths both fit in the token and whose match is at a distance of eight bytes or more, with two
 * to five eight byte moves chosen by the lengths, or by default on aarch64 five moves whatever the
 * lengths (see {@link #WIDE_FAST_COPIES}), and no inner loop, as long as the sequence starts far
 * enough from the end of both buffers that none of the checks of the general decoder can fail; see
 * {@link #FAST_INPUT_MARGIN} and {@link #FAST_OUTPUT_MARGIN}. By default on aarch64 it also decodes
 * a match of 19 to 40 bytes, whose length takes one byte after the offset, with up to two more
 * moves; see {@link #LONG_FAST_MATCHES}. With both variants on, a loop of its own decodes two
 * sequences per iteration; see {@link #decompressWide}. Any other sequence goes, with nothing
 * consumed, to {@link #decodeSequence}, which decodes exactly one sequence of any kind with every
 * check, and is kept out of the fast loop's compiled code.
 * <p>
 * Every sequence but the last leaves at least {@code 12} bytes of output and {@code 8} bytes of
 * input after its literals (otherwise it is treated as the last, and must end the input exactly).
 * The copies rely on that room: they may write past the end of the element being copied, but never
 * past {@code outputLimit}, and never read past {@code inputLimit}. Every byte of output a match
 * reads was written earlier in the same call.
 * <p>
 * Format validation: lengths and offsets are checked against the remaining input and output and
 * against the data decoded so far before anything is copied. Malformed input is rejected with
 * {@link MalformedInputException}.
 * <p>
 * This is the tier 17 implementation of {@link Lz4RawArrayDecompressor}.
 */
@InterfaceAudience.Private
class Lz4RawArrayDecompressor17 implements Lz4RawArrayDecompressor {

  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  private static final int OFFSET_SIZE = 2;
  private static final int TOKEN_SIZE = 1;

  /** Output that must follow the literals of any sequence but the last. */
  private static final int OUTPUT_MARGIN = 8 + MIN_MATCH;
  /** Input that must follow the literals of any sequence but the last. */
  private static final int INPUT_MARGIN = OFFSET_SIZE + TOKEN_SIZE + LAST_LITERAL_SIZE;

  /** The longest literal run, and the longest match, whose length fits in the token. */
  private static final int MAX_SHORT_LITERAL = 14;
  private static final int MAX_SHORT_MATCH = 14 + MIN_MATCH;
  /** The longest match the fast loop decodes: a match nibble of 15 and a length byte of 21. */
  private static final int MAX_FAST_MATCH = 40;

  /**
   * Whether the fast loop decodes matches of 19 to 40 bytes. By default it does on aarch64 only. On
   * x86-64, with half as many general registers, the code for them takes registers the rest of the
   * fast loop needs, and those matches go to {@link #decodeSequence}. The system property
   * {@value Tier#LZ4_LONG_FAST_MATCHES_PROPERTY} sets it either way, for testing and diagnosis;
   * both settings decode exactly the same way. Being static final, it is a constant to the JIT.
   */
  private static final boolean LONG_FAST_MATCHES = Tier.booleanProperty(
    Tier.LZ4_LONG_FAST_MATCHES_PROPERTY, "aarch64".equals(System.getProperty("os.arch")));

  /**
   * Whether the fast loop copies a fixed number of bytes whatever the lengths: sixteen literal
   * bytes, and twenty-four match bytes for a match whose length fits in the token (or the first
   * twenty-four of a longer one). Otherwise it copies eight literal bytes, eight more only when L
   * &gt; 8, and one to three eight byte moves by the match length. The fixed copies replace tests
   * on the lengths that the branch predictor cannot learn on real data with moves that cost little
   * more; by default they are used on aarch64 only. On x86-64 the extra moves take registers the
   * rest of the fast loop needs, and on input whose tests the predictor does learn, they are
   * slower. The system property {@value Tier#LZ4_WIDE_FAST_COPIES_PROPERTY} sets it either way, for
   * testing and diagnosis; both settings decode exactly the same way. Being static final, it is a
   * constant to the JIT.
   */
  private static final boolean WIDE_FAST_COPIES = Tier.booleanProperty(
    Tier.LZ4_WIDE_FAST_COPIES_PROPERTY, "aarch64".equals(System.getProperty("os.arch")));

  /**
   * The input margin of the fast loop: it decodes a sequence only when the token's index ip is at
   * or before inputLimit minus this, the output index op is at or before outputLimit minus
   * {@link #FAST_OUTPUT_MARGIN}, the literal length L is at most 14 (a literal nibble below 15),
   * the match length M is at most 18 (a match nibble below 15) or, with {@link #LONG_FAST_MATCHES},
   * at most 40 (a match nibble of 15 followed by one length byte of at most 21), and the offset is
   * at least 8. It then does exactly what {@link #decodeSequence} would do, with no access outside
   * the buffers:
   * <ul>
   * <li>Not the last literals. decodeSequence treats the literals as the last when L &gt;
   * outputLimit - OUTPUT_MARGIN - op or L &gt; inputLimit - INPUT_MARGIN - (ip + 1). Here
   * outputLimit - 12 - op &gt;= 54 &gt; 14 &gt;= L and inputLimit - 8 - (ip + 1) &gt;= 24 - 9 = 15
   * &gt; L, so neither holds, and the literals are followed by an offset.</li>
   * <li>Literal copy. Eight bytes are copied, and eight more when L &gt; 8 or with
   * {@link #WIDE_FAST_COPIES}: at most sixteen bytes read from [ip + 1, ip + 17), and ip + 17 &lt;=
   * inputLimit - 7, and at most sixteen written to [op, op + 16), and op + 16 &lt;= outputLimit -
   * 50. The first L of them are the literals; the rest are overwritten by the match or by later
   * sequences before anything reads them, since no match reads output at or past the current output
   * index.</li>
   * <li>Offset. It is read from [ip + 1 + L, ip + 3 + L), within [ip + 1, ip + 17).
   * {@link #decompressWide} reads it with the two bytes after it, [ip + 1 + L, ip + 5 + L), and ip
   * + 5 + L &lt;= ip + 19 &lt;= inputLimit - 5, and takes the match length byte and the next token
   * from those bytes, where decodeSequence reads them. Let mo = op + L &lt;= outputLimit - 52 be
   * the match's output index. A sequence whose offset is below 8 (including 0) or whose match would
   * start before outputOffset is left to decodeSequence, which decides about it as it does for any
   * sequence, with the same exception.</li>
   * <li>Match length. With a match nibble of 15 the length byte is read from ip + 3 + L &lt;= ip +
   * 17 &lt;= inputLimit - 7, where decodeSequence, which requires each length byte to lie at or
   * before inputLimit - 7 (a token and the last literals follow it), reads it too. A byte above 21
   * (M &gt; 40), including 255, leaves the sequence to decodeSequence.</li>
   * <li>Match. decodeSequence copies a match with eight byte moves and no further check when offset
   * &gt;= 8 and M &lt;= outputLimit - OUTPUT_MARGIN - mo. Here outputLimit - 12 - mo &gt;= 40 &gt;=
   * M, so that is its path. The fast loop makes one eight byte move and one more for each further
   * eight bytes of M (a second when M &gt; 8, up to a fifth when M &gt; 32), and with
   * {@link #WIDE_FAST_COPIES} at least three whatever M, so it writes at most 40 bytes to [mo, mo +
   * 40), and mo + 40 &lt;= outputLimit - 12, and the bytes written cover the match. Bytes written
   * past mo + M lie at or past the next sequence's output index, and like the literal bytes past op
   * + L, nothing reads them before they are written again. With match = mo - offset &gt;=
   * outputOffset and offset &gt;= 8, the k-th move (k = 0 .. 4) reads [match + 8k, match + 8k + 8),
   * which ends at or before mo + 8k: output decoded earlier in this call, or written by the moves
   * before it. So the moves in order give the same bytes as a byte-by-byte copy, and the first M
   * bytes written are the match.</li>
   * <li>Next sequence. The sequence consumed 1 + L + 2 &lt;= 17 bytes of input, and one more for a
   * length byte, so the next token index is at most inputLimit - 6: the fast loop never runs off
   * the end of the input, and the input cannot end inside it (the last sequence holds only
   * literals, which the margin test sends to decodeSequence). Both margins are tested again before
   * each sequence.</li>
   * </ul>
   * A sequence left to decodeSequence after the fast loop has written some of its bytes is decoded
   * again from the same ip and op; those bytes lie at or past op, so nothing has read them.
   */
  private static final int FAST_INPUT_MARGIN = TOKEN_SIZE + MAX_SHORT_LITERAL + INPUT_MARGIN + 1;
  /**
   * The output margin of the fast loop; see {@link #FAST_INPUT_MARGIN}. It covers at most 14
   * literal bytes, then the longest match the fast loop takes, then the 12 bytes of room
   * decodeSequence needs to copy that match with no check near the end of the output:
   * <ul>
   * <li>with {@link #LONG_FAST_MATCHES}, matches of up to 40 bytes: 14 + 40 + 12 = 66;</li>
   * <li>without, matches of up to 18 bytes: 14 + 18 + 12 = 44 would be enough.</li>
   * </ul>
   * Both variants use 66, which the proof above assumes: with 44 when long matches are off, HBase
   * block decoding measured no faster on any input, and slower on one.
   */
  private static final int FAST_OUTPUT_MARGIN = MAX_SHORT_LITERAL + MAX_FAST_MATCH + OUTPUT_MARGIN;

  /**
   * The most a sequence the fast loop decodes moves the input index: a token, 14 literal bytes, an
   * offset and a length byte. When {@link #decompressWide} starts a pair of sequences at ip &lt;=
   * inputLimit - FAST_INPUT_MARGIN - this and op &lt;= outputLimit - FAST_OUTPUT_MARGIN -
   * {@link #PAIR_OUTPUT_STEP}, the second sequence of the pair, if the first was decoded in the
   * fast loop, starts at most this many input bytes and {@link #PAIR_OUTPUT_STEP} output bytes
   * further, so within the fast loop's margins, and the proof at {@link #FAST_INPUT_MARGIN} holds
   * for it with no further test.
   */
  private static final int PAIR_INPUT_STEP = TOKEN_SIZE + MAX_SHORT_LITERAL + OFFSET_SIZE + 1;
  /**
   * The most a sequence the fast loop decodes moves the output index: 14 literal bytes and a match
   * of up to 40; see {@link #PAIR_INPUT_STEP}.
   */
  private static final int PAIR_OUTPUT_STEP = MAX_SHORT_LITERAL + MAX_FAST_MATCH;

  // For a match at a distance shorter than eight bytes, how far to move the source after the
  // first four bytes, and back after the next four, so that the distance becomes a multiple of the
  // pattern length of at least eight
  private static final int[] INCREMENT_32 = { 4, 1, 2, 1, 4, 4, 4, 4 };
  private static final int[] DECREMENT_64 = { 0, 0, 0, -1, 0, 1, 2, 3 };

  /**
   * Decodes the block in {@code input[inputOffset, inputLimit)} into
   * {@code output[outputOffset, outputLimit)} and returns the decoded length, or -1 if the output
   * is empty and the input is not the encoding of empty data. The caller has checked that both
   * ranges lie within their arrays.
   */
  @Override
  public int decompress(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit) {
    return LONG_FAST_MATCHES && WIDE_FAST_COPIES
      ? decompressWide(input, inputOffset, inputLimit, output, outputOffset, outputLimit)
      : decompress0(input, inputOffset, inputLimit, output, outputOffset, outputLimit);
  }

  /** The body of {@link #decompress}; see {@link Tier} for why it is static. */
  private static int decompress0(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit) {
    if (inputOffset == inputLimit) {
      throw new MalformedInputException(0, "input is empty");
    }
    if (outputOffset == outputLimit) {
      if (inputLimit - inputOffset == 1 && input[inputOffset] == 0) {
        return 0;
      }
      return -1;
    }

    // The caller has checked that both ranges lie within their arrays, so the limits are between 0
    // and the array lengths, and these differences cannot overflow
    final int fastInputLimit = inputLimit - FAST_INPUT_MARGIN;
    final int fastOutputLimit = outputLimit - FAST_OUTPUT_MARGIN;
    int ip = inputOffset;
    int op = outputOffset;
    while (ip < inputLimit) {
      while (ip <= fastInputLimit && op <= fastOutputLimit) {
        final int token = input[ip] & 0xFF;
        final int literalLength = token >>> 4;
        final int matchNibble = token & 0xF;
        if (literalLength == 0xF || matchNibble == 0xF) {
          if (!LONG_FAST_MATCHES || literalLength == 0xF) {
            break;
          }
          // A match of 19 to 40 bytes: one length byte after the offset, and three to five moves
          MEM.putLong(output, op, MEM.getLong(input, ip + TOKEN_SIZE));
          if (WIDE_FAST_COPIES || literalLength > 8) {
            MEM.putLong(output, op + 8, MEM.getLong(input, ip + TOKEN_SIZE + 8));
          }
          final int offsetIndex = ip + TOKEN_SIZE + literalLength;
          final int matchOutput = op + literalLength;
          final int offset = MEM.getShort(input, offsetIndex) & 0xFFFF;
          final int match = matchOutput - offset;
          final int lengthByte = input[offsetIndex + OFFSET_SIZE] & 0xFF;
          if (
            offset < 8 || match < outputOffset || lengthByte > MAX_FAST_MATCH - MAX_SHORT_MATCH - 1
          ) {
            break;
          }
          MEM.putLong(output, matchOutput, MEM.getLong(output, match));
          MEM.putLong(output, matchOutput + 8, MEM.getLong(output, match + 8));
          MEM.putLong(output, matchOutput + 16, MEM.getLong(output, match + 16));
          if (lengthByte > 24 - MAX_SHORT_MATCH - 1) {
            MEM.putLong(output, matchOutput + 24, MEM.getLong(output, match + 24));
            if (lengthByte > 32 - MAX_SHORT_MATCH - 1) {
              MEM.putLong(output, matchOutput + 32, MEM.getLong(output, match + 32));
            }
          }
          ip = offsetIndex + OFFSET_SIZE + 1;
          op = matchOutput + MAX_SHORT_MATCH + 1 + lengthByte;
          continue;
        }
        MEM.putLong(output, op, MEM.getLong(input, ip + TOKEN_SIZE));
        if (WIDE_FAST_COPIES || literalLength > 8) {
          MEM.putLong(output, op + 8, MEM.getLong(input, ip + TOKEN_SIZE + 8));
        }
        final int offsetIndex = ip + TOKEN_SIZE + literalLength;
        final int matchOutput = op + literalLength;
        final int offset = MEM.getShort(input, offsetIndex) & 0xFFFF;
        final int match = matchOutput - offset;
        if (offset < 8 || match < outputOffset) {
          break;
        }
        MEM.putLong(output, matchOutput, MEM.getLong(output, match));
        if (WIDE_FAST_COPIES || matchNibble > 8 - MIN_MATCH) {
          MEM.putLong(output, matchOutput + 8, MEM.getLong(output, match + 8));
          if (WIDE_FAST_COPIES || matchNibble > 16 - MIN_MATCH) {
            MEM.putLong(output, matchOutput + 16, MEM.getLong(output, match + 16));
          }
        }
        ip = offsetIndex + OFFSET_SIZE;
        op = matchOutput + matchNibble + MIN_MATCH;
      }
      // After a fast sequence ip is at most inputLimit - 6, so there is a token here
      final long next =
        decodeSequence(input, ip, inputOffset, inputLimit, output, op, outputOffset, outputLimit);
      ip = (int) (next >>> 32);
      op = (int) next;
    }
    return op - outputOffset;
  }

  /**
   * The body of {@link #decompress} when both {@link #LONG_FAST_MATCHES} and
   * {@link #WIDE_FAST_COPIES} are set: the same fast loop with both variants, written so that it
   * decodes two sequences per iteration and takes each token from the four byte load that reads the
   * previous sequence's offset. The loop runs while ip and op are at least {@link #PAIR_INPUT_STEP}
   * and {@link #PAIR_OUTPUT_STEP} bytes inside the fast loop's limits; see {@link #PAIR_INPUT_STEP}
   * for why the second sequence of a pair needs no test of the limits. Any sequence it does not
   * take goes to decodeSequence.
   */
  private static int decompressWide(byte[] input, int inputOffset, int inputLimit, byte[] output,
    int outputOffset, int outputLimit) {
    if (inputOffset == inputLimit) {
      throw new MalformedInputException(0, "input is empty");
    }
    if (outputOffset == outputLimit) {
      if (inputLimit - inputOffset == 1 && input[inputOffset] == 0) {
        return 0;
      }
      return -1;
    }

    // The caller has checked that both ranges lie within their arrays, so the limits are between 0
    // and the array lengths, and these differences cannot overflow
    final int fastInputLimit = inputLimit - FAST_INPUT_MARGIN;
    final int fastOutputLimit = outputLimit - FAST_OUTPUT_MARGIN;
    final int pairInputLimit = fastInputLimit - PAIR_INPUT_STEP;
    final int pairOutputLimit = fastOutputLimit - PAIR_OUTPUT_STEP;
    int ip = inputOffset;
    int op = outputOffset;
    while (ip < inputLimit) {
      int token = input[ip] & 0xFF;
      while (ip <= pairInputLimit && op <= pairOutputLimit) {
        {
          final int literalLength = token >>> 4;
          final int matchNibble = token & 0xF;
          if (literalLength == 0xF || matchNibble == 0xF) {
            if (literalLength == 0xF) {
              break;
            }
            MEM.putLong(output, op, MEM.getLong(input, ip + TOKEN_SIZE));
            MEM.putLong(output, op + 8, MEM.getLong(input, ip + TOKEN_SIZE + 8));
            final int offsetIndex = ip + TOKEN_SIZE + literalLength;
            final int matchOutput = op + literalLength;
            // The offset, the match length byte and the next token
            final int word = MEM.getInt(input, offsetIndex);
            final int offset = word & 0xFFFF;
            final int match = matchOutput - offset;
            final int lengthByte = (word >>> 16) & 0xFF;
            if (
              offset < 8 || match < outputOffset
                || lengthByte > MAX_FAST_MATCH - MAX_SHORT_MATCH - 1
            ) {
              break;
            }
            MEM.putLong(output, matchOutput, MEM.getLong(output, match));
            MEM.putLong(output, matchOutput + 8, MEM.getLong(output, match + 8));
            MEM.putLong(output, matchOutput + 16, MEM.getLong(output, match + 16));
            if (lengthByte > 24 - MAX_SHORT_MATCH - 1) {
              MEM.putLong(output, matchOutput + 24, MEM.getLong(output, match + 24));
              if (lengthByte > 32 - MAX_SHORT_MATCH - 1) {
                MEM.putLong(output, matchOutput + 32, MEM.getLong(output, match + 32));
              }
            }
            ip = offsetIndex + OFFSET_SIZE + 1;
            op = matchOutput + MAX_SHORT_MATCH + 1 + lengthByte;
            token = word >>> 24;
          } else {
            MEM.putLong(output, op, MEM.getLong(input, ip + TOKEN_SIZE));
            MEM.putLong(output, op + 8, MEM.getLong(input, ip + TOKEN_SIZE + 8));
            final int offsetIndex = ip + TOKEN_SIZE + literalLength;
            final int matchOutput = op + literalLength;
            // The offset and the next token
            final int word = MEM.getInt(input, offsetIndex);
            final int offset = word & 0xFFFF;
            final int match = matchOutput - offset;
            if (offset < 8 || match < outputOffset) {
              break;
            }
            MEM.putLong(output, matchOutput, MEM.getLong(output, match));
            MEM.putLong(output, matchOutput + 8, MEM.getLong(output, match + 8));
            MEM.putLong(output, matchOutput + 16, MEM.getLong(output, match + 16));
            ip = offsetIndex + OFFSET_SIZE;
            op = matchOutput + matchNibble + MIN_MATCH;
            token = (word >>> 16) & 0xFF;
          }
        }
        {
          final int literalLength = token >>> 4;
          final int matchNibble = token & 0xF;
          if (literalLength == 0xF || matchNibble == 0xF) {
            if (literalLength == 0xF) {
              break;
            }
            MEM.putLong(output, op, MEM.getLong(input, ip + TOKEN_SIZE));
            MEM.putLong(output, op + 8, MEM.getLong(input, ip + TOKEN_SIZE + 8));
            final int offsetIndex = ip + TOKEN_SIZE + literalLength;
            final int matchOutput = op + literalLength;
            // The offset, the match length byte and the next token
            final int word = MEM.getInt(input, offsetIndex);
            final int offset = word & 0xFFFF;
            final int match = matchOutput - offset;
            final int lengthByte = (word >>> 16) & 0xFF;
            if (
              offset < 8 || match < outputOffset
                || lengthByte > MAX_FAST_MATCH - MAX_SHORT_MATCH - 1
            ) {
              break;
            }
            MEM.putLong(output, matchOutput, MEM.getLong(output, match));
            MEM.putLong(output, matchOutput + 8, MEM.getLong(output, match + 8));
            MEM.putLong(output, matchOutput + 16, MEM.getLong(output, match + 16));
            if (lengthByte > 24 - MAX_SHORT_MATCH - 1) {
              MEM.putLong(output, matchOutput + 24, MEM.getLong(output, match + 24));
              if (lengthByte > 32 - MAX_SHORT_MATCH - 1) {
                MEM.putLong(output, matchOutput + 32, MEM.getLong(output, match + 32));
              }
            }
            ip = offsetIndex + OFFSET_SIZE + 1;
            op = matchOutput + MAX_SHORT_MATCH + 1 + lengthByte;
            token = word >>> 24;
          } else {
            MEM.putLong(output, op, MEM.getLong(input, ip + TOKEN_SIZE));
            MEM.putLong(output, op + 8, MEM.getLong(input, ip + TOKEN_SIZE + 8));
            final int offsetIndex = ip + TOKEN_SIZE + literalLength;
            final int matchOutput = op + literalLength;
            // The offset and the next token
            final int word = MEM.getInt(input, offsetIndex);
            final int offset = word & 0xFFFF;
            final int match = matchOutput - offset;
            if (offset < 8 || match < outputOffset) {
              break;
            }
            MEM.putLong(output, matchOutput, MEM.getLong(output, match));
            MEM.putLong(output, matchOutput + 8, MEM.getLong(output, match + 8));
            MEM.putLong(output, matchOutput + 16, MEM.getLong(output, match + 16));
            ip = offsetIndex + OFFSET_SIZE;
            op = matchOutput + matchNibble + MIN_MATCH;
            token = (word >>> 16) & 0xFF;
          }
        }
      }
      // After a fast sequence ip is at most inputLimit - 6, so there is a token here
      final long next =
        decodeSequence(input, ip, inputOffset, inputLimit, output, op, outputOffset, outputLimit);
      ip = (int) (next >>> 32);
      op = (int) next;
    }
    return op - outputOffset;
  }

  /**
   * Decodes the one sequence whose token is at {@code input[ip]}, writing from {@code output[op]},
   * with every check, and returns the index of the next token in the high 32 bits and the next
   * output index in the low 32 bits. After the last literals the returned input index is
   * {@code inputLimit}.
   * <p>
   * The fast loop of {@link #decompress0} calls this for every sequence it does not take. It is a
   * separate method, and large, so that the JIT keeps it, with its loops, out of the fast loop's
   * compiled code.
   */
  @SuppressWarnings("checkstyle:ParameterNumber")
  private static long decodeSequence(byte[] input, int ip, int inputOffset, int inputLimit,
    byte[] output, int op, int outputOffset, int outputLimit) {
    final int token = input[ip++] & 0xFF;

    // literal length
    int literalLength = token >>> 4;
    if (literalLength == 0xF) {
      if (ip >= inputLimit) {
        throw new MalformedInputException(ip - inputOffset);
      }
      int value;
      do {
        value = input[ip++] & 0xFF;
        literalLength += value;
        // a run of length bytes long enough to overflow the length is not valid
        if (literalLength < 0) {
          throw new MalformedInputException(ip - inputOffset);
        }
      } while (value == 255 && ip < inputLimit - 15);
    }
    if (literalLength < 0) {
      throw new MalformedInputException(ip - inputOffset);
    }

    if (
      literalLength > outputLimit - OUTPUT_MARGIN - op
        || literalLength > inputLimit - INPUT_MARGIN - ip
    ) {
      // the last literals, which must end the input
      if (literalLength > outputLimit - op) {
        throw new MalformedInputException(ip - inputOffset,
          "attempt to write last literal outside of destination buffer");
      }
      if (literalLength != inputLimit - ip) {
        throw new MalformedInputException(ip - inputOffset, "all input must be consumed");
      }
      System.arraycopy(input, ip, output, op, literalLength);
      return pack(inputLimit, op + literalLength);
    }

    // copy literals; the room after them was checked above
    System.arraycopy(input, ip, output, op, literalLength);
    ip += literalLength;
    op += literalLength;

    // match offset; the room after the literals covers these two bytes
    final int offset = MEM.getShort(input, ip) & 0xFFFF;
    ip += OFFSET_SIZE;
    int match = op - offset;
    if (offset == 0 || match < outputOffset) {
      throw new MalformedInputException(ip - inputOffset, "offset outside destination buffer");
    }

    // match length
    int matchLength = token & 0xF;
    if (matchLength == 0xF) {
      int value;
      do {
        // a block with a match ends with a token and at least the last literals
        if (ip >= inputLimit - (TOKEN_SIZE + LAST_LITERAL_SIZE)) {
          throw new MalformedInputException(ip - inputOffset);
        }
        value = input[ip++] & 0xFF;
        matchLength += value;
        // a run of length bytes long enough to overflow the length is not valid
        if (matchLength < 0) {
          throw new MalformedInputException(ip - inputOffset);
        }
      } while (value == 255);
    }
    matchLength += MIN_MATCH;
    if (matchLength < 0) {
      throw new MalformedInputException(ip - inputOffset);
    }

    final boolean nearEnd = matchLength > outputLimit - OUTPUT_MARGIN - op;
    if (nearEnd && matchLength > outputLimit - LAST_LITERAL_SIZE - op) {
      throw new MalformedInputException(ip - inputOffset,
        String.format("last %s bytes must be literals", LAST_LITERAL_SIZE));
    }
    final int matchEnd = op + matchLength;
    if (offset >= matchLength) {
      // The source ends at or before the destination starts: a plain copy
      System.arraycopy(output, match, output, op, matchLength);
      return pack(ip, matchEnd);
    }
    if (offset >= 8 && !nearEnd) {
      // Eight byte moves in order are correct for any overlap at this distance, and the room
      // after the match covers the last move
      do {
        MEM.putLong(output, op, MEM.getLong(output, match));
        op += 8;
        match += 8;
      } while (op < matchEnd);
      return pack(ip, matchEnd);
    }

    // Close to the end of the output, or a pattern shorter than eight bytes. The first eight
    // bytes; the room after the literals covers them
    if (offset < 8) {
      output[op] = output[match];
      output[op + 1] = output[match + 1];
      output[op + 2] = output[match + 2];
      output[op + 3] = output[match + 3];
      match += INCREMENT_32[offset];
      MEM.putInt(output, op + 4, MEM.getInt(output, match));
      match -= DECREMENT_64[offset];
    } else {
      MEM.putLong(output, op, MEM.getLong(output, match));
      match += 8;
    }
    op += 8;
    if (nearEnd) {
      while (op < outputLimit - 8) {
        MEM.putLong(output, op, MEM.getLong(output, match));
        op += 8;
        match += 8;
      }
      while (op < matchEnd) {
        output[op++] = output[match++];
      }
    } else {
      while (op < matchEnd) {
        MEM.putLong(output, op, MEM.getLong(output, match));
        op += 8;
        match += 8;
      }
    }
    return pack(ip, matchEnd);
  }

  /** Packs the next input and output indexes, both non-negative, into one long. */
  private static long pack(int ip, int op) {
    return ((long) ip << 32) | (op & 0xFFFFFFFFL);
  }
}
