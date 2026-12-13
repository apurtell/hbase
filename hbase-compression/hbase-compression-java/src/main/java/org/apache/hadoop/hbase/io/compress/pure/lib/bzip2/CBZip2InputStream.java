/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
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
 * This package is based on the work done by Keiron Liddle, Aftex Software
 * <keiron@aftexsw.com> to whom the Ant project is very grateful for his
 * great code.
 */
package org.apache.hadoop.hbase.io.compress.pure.lib.bzip2;

import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.BASE_BLOCK_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.G_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.MAX_ALPHA_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.MAX_SELECTORS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.N_GROUPS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.RUN_B;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Objects;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Decompresses data in the bzip2 format.
 * <p>
 * The input is one or more bzip2 streams, one after another. Each starts with the "BZh" signature
 * and a block size digit; the leading "BZ" may be absent. At the end of each stream this decoder
 * checks for another stream in the input. When the input reports its end there, so does this
 * decoder, and when more input arrives later, a later read continues with the stream that input
 * starts. So the decoder reads concatenated streams from one input, and also streams supplied one
 * at a time, as the WAL value decompression supplies them. The end of a stream is read as soon as
 * the stream's last byte is returned, so the input of a stream is consumed with the stream.
 * <p>
 * One instance reads from one input at a time and can be used for any number of inputs, one after
 * another: {@link #start(InputStream)} begins reading an input. The working memory is kept from one
 * input to the next, so a caller that reads many inputs, such as a pooled decompressor, allocates
 * it once. It is allocated when first needed and grows with the blocks decoded, up to what the
 * block size of a stream requires, at most about four times the block size.
 * <p>
 * Malformed input fails with an IOException, from format validation as the input is decoded and
 * from the checksums of each block and stream.
 * <p>
 * Instances of this class are not thread safe.
 */
@InterfaceAudience.Private
public class CBZip2InputStream extends InputStream {

  /** Length of the Huffman decoding tables, which are indexed by code length. */
  private static final int MAX_CODE_LEN = 23;

  /** The longest code length the format allows. */
  private static final int MAX_CODE_LENGTH = 20;

  /**
   * Codes up to this length are decoded with one table lookup. Longer codes, which are rare, are
   * decoded bit by bit.
   */
  private static final int LOOKUP_BITS = 10;

  /** A run of more than 2^21 repeats cannot fit in a block. */
  private static final int MAX_RUN_SYMBOL_WEIGHT = 2 * 1024 * 1024;

  private static final int INPUT_BUFFER_SIZE = 8192;

  /** Initial capacity of the block array, which grows as a block is decoded. */
  private static final int INITIAL_BLOCK_CAPACITY = 16 * 1024;

  private static final int[] CRC_TABLE = Crc32.table();

  // Input

  private InputStream in;
  private final byte[] inBuf = new byte[INPUT_BUFFER_SIZE];
  private final byte[] oneByte = new byte[1];
  private int inPos;
  private int inLimit;
  private long bsBuff;
  private int bsLive;

  // State of the current stream

  /**
   * Whether a block is being returned. If not, the next read expects the start of a stream, or the
   * end of the input.
   */
  private boolean inBlock;

  /**
   * In the range 1 .. 9 while a stream is read. The block size of the current stream is 100000 *
   * this number.
   */
  private int blockSize100k;
  private int computedCombinedCRC;

  // State of the current block

  private int storedBlockCRC;
  private boolean blockRandomised;
  private int origPtr;

  /**
   * Index of the last char in the block, so the block size == last + 1.
   */
  private int last;
  private int nInUse;
  private int nSelectors;

  // State of the output of the current block

  /** Position of the next byte of the block in the inverse transform. */
  private int tPos;
  /** How many bytes of the block are still to be taken from the inverse transform. */
  private int remaining;
  private int prevChar;
  private int runCount;
  /** How many more copies of prevChar to return, from a run of the first stage of encoding. */
  private int repeat;
  private int rNToGo;
  private int rTPos;
  private int crc;

  // Working memory

  private final boolean[] inUse = new boolean[256];
  private final byte[] seqToUnseq = new byte[256];
  private final int[] unzftab = new int[256];
  private final int[][] limit = new int[N_GROUPS][MAX_ALPHA_SIZE];
  private final int[][] base = new int[N_GROUPS][MAX_ALPHA_SIZE];
  private final int[][] perm = new int[N_GROUPS][MAX_ALPHA_SIZE];
  private final int[] minLens = new int[N_GROUPS];
  /**
   * For each coding table, indexed by the next LOOKUP_BITS bits of input: the symbol whose code
   * starts those bits, shifted left by 8, and the code's length, or 0 if the code is longer.
   */
  private final int[][] lookup = new int[N_GROUPS][1 << LOOKUP_BITS];
  private final int[] cftab = new int[257];
  private final byte[] yy = new byte[256];
  private final char[][] len = new char[N_GROUPS][MAX_ALPHA_SIZE];
  private final byte[] pos = new byte[N_GROUPS];
  private byte[] selector = new byte[0];
  private byte[] selectorMtf = new byte[0];

  /**
   * The block. While a block is decoded each entry holds a byte of the transformed block. Then the
   * inverse transform links each entry to the next in its upper 24 bits, as libbz2 does.
   */
  private int[] tt = new int[0];

  /**
   * Creates a decoder with no input. Call {@link #start(InputStream)} to give it one.
   */
  public CBZip2InputStream() {
  }

  /**
   * Constructs a new CBZip2InputStream which decompresses bytes read from the specified stream.
   * @throws NullPointerException if <tt>in == null</tt>
   */
  public CBZip2InputStream(final InputStream in) {
    start(in);
  }

  /**
   * Begins reading the given input, which starts with a bzip2 stream. Any input this instance was
   * reading is abandoned, along with any data it had buffered from it.
   */
  public void start(final InputStream in) {
    this.in = Objects.requireNonNull(in, "in is null");
    this.inPos = 0;
    this.inLimit = 0;
    this.bsBuff = 0;
    this.bsLive = 0;
    this.inBlock = false;
  }

  /**
   * Stops reading the current input, which this instance no longer refers to. The input is not
   * closed.
   */
  public void release() {
    this.in = null;
    this.inBlock = false;
  }

  @Override
  public int read() throws IOException {
    int n = read(oneByte, 0, 1);
    return n > 0 ? oneByte[0] & 0xff : -1;
  }

  /**
   * Reads decompressed data.
   * @return the number of bytes read, or -1 at the end of the input. A later read returns more data
   *         if the input has more by then.
   * @throws IOException if the input is malformed or an I/O error occurs.
   */
  @Override
  public int read(final byte[] dest, final int offs, final int len) throws IOException {
    if (offs < 0 || len < 0 || len > dest.length - offs) {
      throw new IndexOutOfBoundsException(
        "offs(" + offs + "), len(" + len + "), dest.length(" + dest.length + ")");
    }
    if (this.in == null) {
      throw new IOException("stream closed");
    }
    if (len == 0) {
      return 0;
    }

    final int end = offs + len;
    int destPos = offs;
    while (true) {
      if (inBlock) {
        destPos = readBlock(dest, destPos, end);
        if (remaining == 0 && repeat == 0) {
          // The block is complete. Check it and read on to the next block or the end of the
          // stream now, so the end of a stream is consumed with its last byte.
          endBlock();
          nextBlock();
        }
        if (destPos == end) {
          return len;
        }
      } else {
        if (destPos > offs) {
          return destPos - offs;
        }
        if (!startStream()) {
          return -1;
        }
        nextBlock();
      }
    }
  }

  @Override
  public int available() {
    return inBlock ? 1 : 0;
  }

  @Override
  public void close() throws IOException {
    InputStream inShadow = this.in;
    if (inShadow != null) {
      release();
      inShadow.close();
    }
  }

  // Input of whole bytes and of bits

  /**
   * Refills the input buffer from the input.
   * @return false at the end of the input
   */
  private boolean fill() throws IOException {
    int n = in.read(inBuf, 0, inBuf.length);
    if (n == 0) {
      // Not expected of an InputStream, but take a byte at a time in that case
      int b = in.read();
      if (b >= 0) {
        inBuf[0] = (byte) b;
        n = 1;
      } else {
        n = -1;
      }
    }
    if (n < 0) {
      inPos = 0;
      inLimit = 0;
      return false;
    }
    inPos = 0;
    inLimit = n;
    return true;
  }

  /** Reads a whole byte, or returns -1 at the end of the input. */
  private int readByte() throws IOException {
    if (inPos == inLimit && !fill()) {
      return -1;
    }
    return inBuf[inPos++] & 0xff;
  }

  private int bsR(final int n) throws IOException {
    long bsBuffShadow = this.bsBuff;
    int bsLiveShadow = this.bsLive;
    while (bsLiveShadow < n) {
      if (inPos == inLimit && !fill()) {
        throw new IOException("unexpected end of stream");
      }
      bsBuffShadow = (bsBuffShadow << 8) | (inBuf[inPos++] & 0xff);
      bsLiveShadow += 8;
    }
    bsLiveShadow -= n;
    this.bsBuff = bsBuffShadow;
    this.bsLive = bsLiveShadow;
    return (int) ((bsBuffShadow >> bsLiveShadow) & ((1L << n) - 1));
  }

  private boolean bsGetBit() throws IOException {
    return bsR(1) != 0;
  }

  private int bsGetUByte() throws IOException {
    return bsR(8);
  }

  private int bsGetInt() throws IOException {
    return (bsR(16) << 16) | bsR(16);
  }

  // Streams and blocks

  /**
   * Reads the header of the next stream.
   * @return false if the input ends instead
   */
  private boolean startStream() throws IOException {
    // A stream ends on a byte boundary. Drop the padding bits after the end of the last one.
    this.bsBuff = 0;
    this.bsLive = 0;
    int b = readByte();
    if (b < 0) {
      return false;
    }
    if (b == 'B') {
      if (readByte() != 'Z') {
        throw new IOException("Stream is not BZip2 formatted: expected 'Z' after 'B'");
      }
      b = readByte();
    }
    if (b != 'h') {
      throw new IOException("Stream is not BZip2 formatted: expected 'h'");
    }
    int blockSize = readByte();
    if ((blockSize < '1') || (blockSize > '9')) {
      throw new IOException("Stream is not BZip2 formatted: illegal blocksize");
    }
    this.blockSize100k = blockSize - '0';
    this.computedCombinedCRC = 0;
    return true;
  }

  /**
   * Reads the next block of the current stream and prepares to return its data, or reads the end of
   * the stream and checks it.
   */
  private void nextBlock() throws IOException {
    this.inBlock = false;
    final int magic0 = bsGetUByte();
    final int magic1 = bsGetUByte();
    final int magic2 = bsGetUByte();
    final int magic3 = bsGetUByte();
    final int magic4 = bsGetUByte();
    final int magic5 = bsGetUByte();

    if (
      magic0 == 0x17 && magic1 == 0x72 && magic2 == 0x45 && magic3 == 0x38 && magic4 == 0x50
        && magic5 == 0x90
    ) {
      // End of the stream
      final int storedCombinedCRC = bsGetInt();
      if (storedCombinedCRC != this.computedCombinedCRC) {
        throw new IOException("crc error");
      }
    } else if (
      magic0 != 0x31 || magic1 != 0x41 || magic2 != 0x59 || magic3 != 0x26 || magic4 != 0x53
        || magic5 != 0x59
    ) {
      throw new IOException("bad block header");
    } else {
      this.storedBlockCRC = bsGetInt();
      this.blockRandomised = bsR(1) == 1;
      getAndMoveToFrontDecode();
      setupBlock();
      this.inBlock = true;
    }
  }

  private void endBlock() throws IOException {
    final int computedBlockCRC = ~this.crc;
    if (this.storedBlockCRC != computedBlockCRC) {
      this.inBlock = false;
      throw new IOException("crc error");
    }
    this.computedCombinedCRC = (this.computedCombinedCRC << 1) | (this.computedCombinedCRC >>> 31);
    this.computedCombinedCRC ^= computedBlockCRC;
  }

  private void makeMaps() {
    final boolean[] inUse = this.inUse;
    final byte[] seqToUnseq = this.seqToUnseq;

    int nInUseShadow = 0;

    for (int i = 0; i < 256; i++) {
      if (inUse[i]) {
        seqToUnseq[nInUseShadow++] = (byte) i;
      }
    }

    this.nInUse = nInUseShadow;
  }

  /**
   * Called by createHuffmanDecodingTables() exclusively.
   */
  private static void hbCreateDecodeTables(final int[] limit, final int[] base, final int[] perm,
    final char[] length, final int minLen, final int maxLen, final int alphaSize) {
    for (int i = minLen, pp = 0; i <= maxLen; i++) {
      for (int j = 0; j < alphaSize; j++) {
        if (length[j] == i) {
          perm[pp++] = j;
        }
      }
    }

    for (int i = MAX_CODE_LEN; --i > 0;) {
      base[i] = 0;
      limit[i] = 0;
    }

    for (int i = 0; i < alphaSize; i++) {
      base[(int) length[i] + 1]++;
    }

    for (int i = 1, b = base[0]; i < MAX_CODE_LEN; i++) {
      b += base[i];
      base[i] = b;
    }

    for (int i = minLen, vec = 0, b = base[i]; i <= maxLen; i++) {
      final int nb = base[i + 1];
      vec += nb - b;
      b = nb;
      limit[i] = vec - 1;
      vec <<= 1;
    }

    for (int i = minLen + 1; i <= maxLen; i++) {
      base[i] = ((limit[i - 1] + 1) << 1) - base[i];
    }
  }

  /**
   * Reads the symbol map, the selectors and the coding tables of a block, with format validation,
   * and builds the decoding tables.
   * @return the size of the block's alphabet
   */
  private int recvDecodingTables() throws IOException {
    final boolean[] inUse = this.inUse;
    final byte[] pos = this.pos;

    int inUse16 = 0;

    /* Receive the mapping table */
    for (int i = 0; i < 16; i++) {
      if (bsGetBit()) {
        inUse16 |= 1 << i;
      }
    }

    for (int i = 256; --i >= 0;) {
      inUse[i] = false;
    }

    for (int i = 0; i < 16; i++) {
      if ((inUse16 & (1 << i)) != 0) {
        final int i16 = i << 4;
        for (int j = 0; j < 16; j++) {
          if (bsGetBit()) {
            inUse[i16 + j] = true;
          }
        }
      }
    }

    makeMaps();
    if (this.nInUse == 0) {
      throw new IOException("bzip2 block uses no symbols");
    }
    final int alphaSize = this.nInUse + 2;

    /* Now the selectors */
    final int nGroups = bsR(3);
    if (nGroups < 2 || nGroups > N_GROUPS) {
      throw new IOException("invalid number of bzip2 coding tables: " + nGroups);
    }
    final int nSelectorsInBlock = bsR(15);
    if (nSelectorsInBlock < 1) {
      throw new IOException("bzip2 block has no selectors");
    }
    // A block of the largest size needs no more than MAX_SELECTORS selectors. Some encoders round
    // the number up; the extra ones are read and not used, as libbz2 does.
    final int nSelectorsShadow = Math.min(nSelectorsInBlock, MAX_SELECTORS);
    if (this.selector.length < nSelectorsShadow) {
      this.selector = new byte[nSelectorsShadow];
      this.selectorMtf = new byte[nSelectorsShadow];
    }
    final byte[] selector = this.selector;
    final byte[] selectorMtf = this.selectorMtf;

    for (int i = 0; i < nSelectorsInBlock; i++) {
      int j = 0;
      while (bsGetBit()) {
        if (++j >= nGroups) {
          throw new IOException("invalid bzip2 selector");
        }
      }
      if (i < nSelectorsShadow) {
        selectorMtf[i] = (byte) j;
      }
    }
    this.nSelectors = nSelectorsShadow;

    /* Undo the MTF values for the selectors. */
    for (int v = nGroups; --v >= 0;) {
      pos[v] = (byte) v;
    }

    for (int i = 0; i < nSelectorsShadow; i++) {
      int v = selectorMtf[i] & 0xff;
      final byte tmp = pos[v];
      while (v > 0) {
        // nearly all times v is zero, 4 in most other cases
        pos[v] = pos[v - 1];
        v--;
      }
      pos[0] = tmp;
      selector[i] = tmp;
    }

    final char[][] len = this.len;

    /* Now the coding tables */
    for (int t = 0; t < nGroups; t++) {
      int curr = bsR(5);
      final char[] lenT = len[t];
      for (int i = 0; i < alphaSize; i++) {
        while (true) {
          if (curr < 1 || curr > MAX_CODE_LENGTH) {
            throw new IOException("invalid bzip2 code length");
          }
          if (!bsGetBit()) {
            break;
          }
          curr += bsGetBit() ? -1 : 1;
        }
        lenT[i] = (char) curr;
      }
    }

    // finally create the Huffman tables
    createHuffmanDecodingTables(alphaSize, nGroups);
    return alphaSize;
  }

  /**
   * Called by recvDecodingTables() exclusively.
   */
  private void createHuffmanDecodingTables(final int alphaSize, final int nGroups) {
    final char[][] len = this.len;
    final int[] minLens = this.minLens;
    final int[][] limit = this.limit;
    final int[][] base = this.base;
    final int[][] perm = this.perm;

    for (int t = 0; t < nGroups; t++) {
      int minLen = 32;
      int maxLen = 0;
      final char[] lenT = len[t];
      for (int i = alphaSize; --i >= 0;) {
        final char lent = lenT[i];
        if (lent > maxLen) {
          maxLen = lent;
        }
        if (lent < minLen) {
          minLen = lent;
        }
      }
      hbCreateDecodeTables(limit[t], base[t], perm[t], len[t], minLen, maxLen, alphaSize);
      minLens[t] = minLen;
      createLookupTable(lookup[t], lenT, minLen, maxLen, alphaSize);
    }
  }

  /**
   * Fills the lookup table for the canonical code of the given code lengths. Codes are assigned in
   * order of length, and within a length in order of symbol, as the encoder assigns them.
   */
  private static void createLookupTable(final int[] table, final char[] length, final int minLen,
    final int maxLen, final int alphaSize) {
    Arrays.fill(table, 0);
    int code = 0;
    for (int n = minLen; n <= maxLen; n++) {
      for (int sym = 0; sym < alphaSize; sym++) {
        if (length[sym] == n) {
          if (n <= LOOKUP_BITS) {
            final int shift = LOOKUP_BITS - n;
            final int start = code << shift;
            final int end = (code + 1) << shift;
            if (end <= table.length) {
              Arrays.fill(table, start, end, (sym << 8) | n);
            }
          }
          code++;
        }
      }
      code <<= 1;
    }
  }

  /**
   * Makes sure the block array can hold at least {@code needed} entries, keeping what it holds.
   * Grows it to the next power of two, but not past what the block size allows.
   */
  private int[] growBlock(final int needed, final int filled) throws IOException {
    final int limitLast = this.blockSize100k * BASE_BLOCK_SIZE;
    if (needed > limitLast) {
      throw new IOException("block overrun");
    }
    int capacity = Math.max(INITIAL_BLOCK_CAPACITY, Integer.highestOneBit(needed - 1) << 1);
    int[] newTt = new int[Math.max(needed, Math.min(capacity, limitLast))];
    System.arraycopy(this.tt, 0, newTt, 0, filled);
    this.tt = newTt;
    return newTt;
  }

  /**
   * Decodes the Huffman coded, move-to-front coded symbols of a block into the bytes of the
   * transformed block, with format validation.
   */
  @SuppressWarnings("checkstyle:MethodLength")
  private void getAndMoveToFrontDecode() throws IOException {
    this.origPtr = bsR(24);
    final int alphaSize = recvDecodingTables();

    final byte[] inBuf = this.inBuf;
    final int[] unzftab = this.unzftab;
    final byte[] selector = this.selector;
    final byte[] seqToUnseq = this.seqToUnseq;
    final byte[] yy = this.yy;
    final int[] minLens = this.minLens;
    final int[][] limit = this.limit;
    final int[][] base = this.base;
    final int[][] perm = this.perm;
    final int nSelectorsShadow = this.nSelectors;
    final int limitLast = this.blockSize100k * BASE_BLOCK_SIZE;
    int[] tt = this.tt;

    // The move-to-front list holds the bytes the block uses, in the order of the symbol map
    for (int i = 256; --i >= 0;) {
      yy[i] = seqToUnseq[i];
      unzftab[i] = 0;
    }

    final int eob = this.nInUse + 1;
    int groupNo = -1;
    int groupPos = 0;
    int lastShadow = -1;
    int bsBuffShadow = (int) this.bsBuff;
    int bsLiveShadow = this.bsLive;
    int inPosShadow = this.inPos;
    int inLimitShadow = this.inLimit;
    int[] baseZt = null;
    int[] limitZt = null;
    int[] permZt = null;
    int[] lookupZt = null;
    int minLensZt = 0;
    final int[][] lookup = this.lookup;
    int runWeight = 1;
    int runLength = -1;

    while (true) {
      // Decode the next symbol, from the coding table of its group of 50
      if (groupPos == 0) {
        if (++groupNo >= nSelectorsShadow) {
          throw new IOException("bzip2 block has more symbols than its selectors cover");
        }
        groupPos = G_SIZE;
        final int zt = selector[groupNo] & 0xff;
        baseZt = base[zt];
        limitZt = limit[zt];
        permZt = perm[zt];
        lookupZt = lookup[zt];
        minLensZt = minLens[zt];
      }
      groupPos--;

      // A code of up to LOOKUP_BITS bits is decoded with one lookup, when that many bits are
      // available from the input already buffered. Otherwise, and for longer codes, the code is
      // decoded bit by bit, reading more input as needed.
      while (bsLiveShadow < LOOKUP_BITS && inPosShadow < inLimitShadow) {
        bsBuffShadow = (bsBuffShadow << 8) | (inBuf[inPosShadow++] & 0xff);
        bsLiveShadow += 8;
      }
      int nextSym;
      final int entry = bsLiveShadow >= LOOKUP_BITS
        ? lookupZt[(bsBuffShadow >> (bsLiveShadow - LOOKUP_BITS)) & ((1 << LOOKUP_BITS) - 1)]
        : 0;
      if (entry != 0) {
        bsLiveShadow -= entry & 0xff;
        nextSym = entry >>> 8;
      } else {
        int zn = minLensZt;
        while (bsLiveShadow < zn) {
          if (inPosShadow == inLimitShadow) {
            if (!fill()) {
              throw new IOException("unexpected end of stream");
            }
            inPosShadow = this.inPos;
            inLimitShadow = this.inLimit;
          }
          bsBuffShadow = (bsBuffShadow << 8) | (inBuf[inPosShadow++] & 0xff);
          bsLiveShadow += 8;
        }
        int zvec = (bsBuffShadow >> (bsLiveShadow - zn)) & ((1 << zn) - 1);
        bsLiveShadow -= zn;

        while (zvec > limitZt[zn]) {
          if (++zn > MAX_CODE_LENGTH) {
            throw new IOException("invalid bzip2 Huffman code");
          }
          if (bsLiveShadow < 1) {
            if (inPosShadow == inLimitShadow) {
              if (!fill()) {
                throw new IOException("unexpected end of stream");
              }
              inPosShadow = this.inPos;
              inLimitShadow = this.inLimit;
            }
            bsBuffShadow = (bsBuffShadow << 8) | (inBuf[inPosShadow++] & 0xff);
            bsLiveShadow += 8;
          }
          bsLiveShadow--;
          zvec = (zvec << 1) | ((bsBuffShadow >> bsLiveShadow) & 1);
        }
        final int index = zvec - baseZt[zn];
        if (index < 0 || index >= alphaSize) {
          throw new IOException("invalid bzip2 Huffman code");
        }
        nextSym = permZt[index];
      }

      if (nextSym <= RUN_B) {
        // RUN_A or RUN_B: one digit of the length of a run of the byte at the front, in bijective
        // base 2
        if (runWeight >= MAX_RUN_SYMBOL_WEIGHT) {
          throw new IOException("bzip2 run is longer than a block");
        }
        runLength += (nextSym + 1) * runWeight;
        runWeight <<= 1;
        continue;
      }

      if (runLength >= 0) {
        // A run ends. Store runLength + 1 copies of the byte at the front.
        final int ch = yy[0] & 0xff;
        final int count = runLength + 1;
        unzftab[ch] += count;
        if (lastShadow + count >= limitLast) {
          throw new IOException("block overrun");
        }
        if (lastShadow + count >= tt.length) {
          tt = growBlock(lastShadow + count + 1, lastShadow + 1);
        }
        Arrays.fill(tt, lastShadow + 1, lastShadow + count + 1, ch);
        lastShadow += count;
        runLength = -1;
        runWeight = 1;
      }

      if (nextSym == eob) {
        break;
      }

      // A move-to-front index from 1 to nInUse - 1
      if (++lastShadow >= limitLast) {
        throw new IOException("block overrun");
      }
      if (lastShadow >= tt.length) {
        tt = growBlock(lastShadow + 1, lastShadow);
      }
      final int mtf = nextSym - 1;
      final byte tmp = yy[mtf];
      final int ch = tmp & 0xff;
      unzftab[ch]++;
      tt[lastShadow] = ch;

      /*
       * This loop is hammered during decompression, hence avoid native method call overhead of
       * System.arraycopy for very small ranges to copy.
       */
      if (mtf <= 16) {
        for (int j = mtf; j > 0;) {
          yy[j] = yy[--j];
        }
      } else {
        System.arraycopy(yy, 0, yy, 1, mtf);
      }
      yy[0] = tmp;
    }

    this.last = lastShadow;
    this.bsLive = bsLiveShadow;
    this.bsBuff = bsBuffShadow;
    this.inPos = inPosShadow;
  }

  /**
   * Computes the inverse transform of the block, after format validation of the start position, and
   * prepares to return the block's data.
   */
  private void setupBlock() throws IOException {
    if ((this.origPtr < 0) || (this.origPtr > this.last)) {
      throw new IOException("stream corrupted");
    }

    final int[] cftab = this.cftab;
    final int[] tt = this.tt;
    cftab[0] = 0;
    System.arraycopy(this.unzftab, 0, cftab, 1, 256);

    for (int i = 1, c = 0; i <= 256; i++) {
      c += cftab[i];
      cftab[i] = c;
    }

    for (int i = 0, lastShadow = this.last; i <= lastShadow; i++) {
      final int c = tt[i] & 0xff;
      tt[cftab[c]++] |= i << 8;
    }

    this.tPos = tt[this.origPtr] >>> 8;
    this.remaining = this.last + 1;
    this.prevChar = 256; // not a byte
    this.runCount = 0;
    this.repeat = 0;
    this.rNToGo = 0;
    this.rTPos = 0;
    this.crc = 0xffffffff;
  }

  /**
   * Returns bytes of the current block into dest, from destPos up to end, undoing the first stage
   * of the encoding, in which runs of 4 to 255 equal bytes became the byte four times and a count.
   * @return the position in dest after the last byte returned
   */
  private int readBlock(final byte[] dest, int destPos, final int end) {
    final int[] tt = this.tt;
    final int[] crcTable = CRC_TABLE;
    int tPosShadow = this.tPos;
    int remainingShadow = this.remaining;
    int prev = this.prevChar;
    int count = this.runCount;
    int repeatShadow = this.repeat;
    int crcShadow = this.crc;
    final boolean randomised = this.blockRandomised;

    while (destPos < end) {
      if (repeatShadow > 0) {
        final int n = Math.min(repeatShadow, end - destPos);
        final byte b = (byte) prev;
        for (int i = 0; i < n; i++) {
          dest[destPos + i] = b;
          crcShadow = (crcShadow << 8) ^ crcTable[((crcShadow >>> 24) ^ prev) & 0xff];
        }
        destPos += n;
        repeatShadow -= n;
        continue;
      }
      if (remainingShadow == 0) {
        break;
      }
      final int entry = tt[tPosShadow];
      int ch = entry & 0xff;
      tPosShadow = entry >>> 8;
      remainingShadow--;
      if (randomised) {
        ch = derandomise(ch);
      }
      if (count == 4) {
        // A count of further copies of the byte that appeared four times
        repeatShadow = ch;
        count = 0;
        continue;
      }
      if (ch == prev) {
        count++;
      } else {
        prev = ch;
        count = 1;
      }
      dest[destPos++] = (byte) ch;
      crcShadow = (crcShadow << 8) ^ crcTable[((crcShadow >>> 24) ^ ch) & 0xff];
    }

    this.tPos = tPosShadow;
    this.remaining = remainingShadow;
    this.prevChar = prev;
    this.runCount = count;
    this.repeat = repeatShadow;
    this.crc = crcShadow;
    return destPos;
  }

  /** Undoes the randomisation of a byte of a randomised block, which old encoders could write. */
  private int derandomise(int ch) {
    if (this.rNToGo == 0) {
      this.rNToGo = R_NUMS[this.rTPos];
      if (++this.rTPos == 512) {
        this.rTPos = 0;
      }
    }
    this.rNToGo--;
    return ch ^ ((this.rNToGo == 1) ? 1 : 0);
  }

  private static final int[] R_NUMS =
    { 619, 720, 127, 481, 931, 816, 813, 233, 566, 247, 985, 724, 205, 454, 863, 491, 741, 242, 949,
      214, 733, 859, 335, 708, 621, 574, 73, 654, 730, 472, 419, 436, 278, 496, 867, 210, 399, 680,
      480, 51, 878, 465, 811, 169, 869, 675, 611, 697, 867, 561, 862, 687, 507, 283, 482, 129, 807,
      591, 733, 623, 150, 238, 59, 379, 684, 877, 625, 169, 643, 105, 170, 607, 520, 932, 727, 476,
      693, 425, 174, 647, 73, 122, 335, 530, 442, 853, 695, 249, 445, 515, 909, 545, 703, 919, 874,
      474, 882, 500, 594, 612, 641, 801, 220, 162, 819, 984, 589, 513, 495, 799, 161, 604, 958, 533,
      221, 400, 386, 867, 600, 782, 382, 596, 414, 171, 516, 375, 682, 485, 911, 276, 98, 553, 163,
      354, 666, 933, 424, 341, 533, 870, 227, 730, 475, 186, 263, 647, 537, 686, 600, 224, 469, 68,
      770, 919, 190, 373, 294, 822, 808, 206, 184, 943, 795, 384, 383, 461, 404, 758, 839, 887, 715,
      67, 618, 276, 204, 918, 873, 777, 604, 560, 951, 160, 578, 722, 79, 804, 96, 409, 713, 940,
      652, 934, 970, 447, 318, 353, 859, 672, 112, 785, 645, 863, 803, 350, 139, 93, 354, 99, 820,
      908, 609, 772, 154, 274, 580, 184, 79, 626, 630, 742, 653, 282, 762, 623, 680, 81, 927, 626,
      789, 125, 411, 521, 938, 300, 821, 78, 343, 175, 128, 250, 170, 774, 972, 275, 999, 639, 495,
      78, 352, 126, 857, 956, 358, 619, 580, 124, 737, 594, 701, 612, 669, 112, 134, 694, 363, 992,
      809, 743, 168, 974, 944, 375, 748, 52, 600, 747, 642, 182, 862, 81, 344, 805, 988, 739, 511,
      655, 814, 334, 249, 515, 897, 955, 664, 981, 649, 113, 974, 459, 893, 228, 433, 837, 553, 268,
      926, 240, 102, 654, 459, 51, 686, 754, 806, 760, 493, 403, 415, 394, 687, 700, 946, 670, 656,
      610, 738, 392, 760, 799, 887, 653, 978, 321, 576, 617, 626, 502, 894, 679, 243, 440, 680, 879,
      194, 572, 640, 724, 926, 56, 204, 700, 707, 151, 457, 449, 797, 195, 791, 558, 945, 679, 297,
      59, 87, 824, 713, 663, 412, 693, 342, 606, 134, 108, 571, 364, 631, 212, 174, 643, 304, 329,
      343, 97, 430, 751, 497, 314, 983, 374, 822, 928, 140, 206, 73, 263, 980, 736, 876, 478, 430,
      305, 170, 514, 364, 692, 829, 82, 855, 953, 676, 246, 369, 970, 294, 750, 807, 827, 150, 790,
      288, 923, 804, 378, 215, 828, 592, 281, 565, 555, 710, 82, 896, 831, 547, 261, 524, 462, 293,
      465, 502, 56, 661, 821, 976, 991, 658, 869, 905, 758, 745, 193, 768, 550, 608, 933, 378, 286,
      215, 979, 792, 961, 61, 688, 793, 644, 986, 403, 106, 366, 905, 644, 372, 567, 466, 434, 645,
      210, 389, 550, 919, 135, 780, 773, 635, 389, 707, 100, 626, 958, 165, 504, 920, 176, 193, 713,
      857, 265, 203, 50, 668, 108, 645, 990, 626, 197, 510, 357, 358, 850, 858, 364, 936, 638 };
}
