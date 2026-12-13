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
package org.apache.hadoop.hbase.io.compress.pure.lib.bzip2;

import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.BASE_BLOCK_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.G_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.MAX_ALPHA_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.N_GROUPS;
import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.RUN_A;
import static org.apache.hadoop.hbase.io.compress.pure.lib.bzip2.BZip2Constants.RUN_B;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Objects;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Compresses data into the bzip2 format, without the leading "BZ" signature, which the caller
 * writes.
 * <p>
 * One instance writes one stream at a time and can be used for any number of streams, one after
 * another: {@link #start(OutputStream, int)} begins a stream and {@link #finish()} completes it.
 * The working memory is kept from one stream to the next, so a caller that writes many streams,
 * such as a pooled compressor, allocates it once. It is allocated when first needed and grows with
 * the blocks the instance compresses, up to what the block size of a stream requires, so a stream
 * with little data needs little memory. At the largest block size, 900 KB, the working memory is
 * about ten times the block size.
 * <p>
 * Blocks are sorted with the main sort of bzip2, or with its fallback sort for blocks smaller than
 * 10000 bytes and for blocks the main sort finds too repetitive, as libbz2 does. Blocks are never
 * randomised.
 * <p>
 * Instances of this class are not thread safe.
 */
// forked from Apache Hadoop
@InterfaceAudience.Private
public class CBZip2OutputStream extends OutputStream {
  /**
   * The maximum supported block size <tt> == 9</tt>.
   */
  private static final int MAX_BLOCK_SIZE = 9;
  private static final int N_ITERS = 4;
  private static final int NUM_OVERSHOOT_BYTES = 20;

  private static final int SET_MASK = (1 << 21);
  private static final int CLEAR_MASK = (~SET_MASK);
  private static final int GREATER_ICOST = 15;
  private static final int LESSER_ICOST = 0;
  private static final int SMALL_THRESH = 20;
  private static final int DEPTH_THRESH = 10;
  private static final int WORK_FACTOR = 30;

  /**
   * If you are ever unlucky/improbable enough to get a stack overflow whilst sorting, increase the
   * following constant and try again. In practice I have never seen the stack go above 27 elems, so
   * the following limit seems very generous.
   */
  private static final int QSORT_STACK_SIZE = 1000;

  /**
   * Blocks smaller than this are sorted with the fallback sort, which needs no 64K-entry frequency
   * table and is faster on small blocks. The same threshold as libbz2.
   */
  private static final int FALLBACK_THRESHOLD = 10000;
  private static final int FALLBACK_QSORT_SMALL_THRESH = 10;
  private static final int FALLBACK_QSORT_STACK_SIZE = 100;

  /** Initial capacity of the block buffer, which grows as data is written. */
  private static final int INITIAL_BLOCK_CAPACITY = 4096;

  /** Size of the buffer that collects the compressed bytes before they are written out. */
  private static final int OUTPUT_BUFFER_SIZE = 8192;

  /**
   * Knuth's increments seem to work better than Incerpi-Sedgewick here. Possibly because the number
   * of elems to sort is usually small, typically &lt;= 20.
   */
  private static final int[] INCS =
    { 1, 4, 13, 40, 121, 364, 1093, 3280, 9841, 29524, 88573, 265720, 797161, 2391484 };

  private void hbMakeCodeLengths(final byte[] len, final int[] freq, final int alphaSize,
    final int maxLen) {
    /*
     * Nodes and heap entries run from 1. Entry 0 for both the heap and nodes is a sentinel.
     */
    final int[] heap = this.heap;
    final int[] weight = this.weight;
    final int[] parent = this.parent;

    for (int i = alphaSize; --i >= 0;) {
      weight[i + 1] = (freq[i] == 0 ? 1 : freq[i]) << 8;
    }

    for (boolean tooLong = true; tooLong;) {
      tooLong = false;

      int nNodes = alphaSize;
      int nHeap = 0;
      heap[0] = 0;
      weight[0] = 0;
      parent[0] = -2;

      for (int i = 1; i <= alphaSize; i++) {
        parent[i] = -1;
        nHeap++;
        heap[nHeap] = i;

        int zz = nHeap;
        int tmp = heap[zz];
        while (weight[tmp] < weight[heap[zz >> 1]]) {
          heap[zz] = heap[zz >> 1];
          zz >>= 1;
        }
        heap[zz] = tmp;
      }

      while (nHeap > 1) {
        int n1 = heap[1];
        heap[1] = heap[nHeap];
        nHeap--;

        int yy;
        int zz = 1;
        int tmp = heap[1];

        while (true) {
          yy = zz << 1;

          if (yy > nHeap) {
            break;
          }

          if ((yy < nHeap) && (weight[heap[yy + 1]] < weight[heap[yy]])) {
            yy++;
          }

          if (weight[tmp] < weight[heap[yy]]) {
            break;
          }

          heap[zz] = heap[yy];
          zz = yy;
        }

        heap[zz] = tmp;

        int n2 = heap[1];
        heap[1] = heap[nHeap];
        nHeap--;

        zz = 1;
        tmp = heap[1];

        while (true) {
          yy = zz << 1;

          if (yy > nHeap) {
            break;
          }

          if ((yy < nHeap) && (weight[heap[yy + 1]] < weight[heap[yy]])) {
            yy++;
          }

          if (weight[tmp] < weight[heap[yy]]) {
            break;
          }

          heap[zz] = heap[yy];
          zz = yy;
        }

        heap[zz] = tmp;
        nNodes++;
        parent[n1] = nNodes;
        parent[n2] = nNodes;

        final int weightN1 = weight[n1];
        final int weightN2 = weight[n2];
        weight[nNodes] = ((weightN1 & 0xffffff00) + (weightN2 & 0xffffff00))
          | (1 + (Math.max((weightN1 & 0x000000ff), (weightN2 & 0x000000ff))));

        parent[nNodes] = -1;
        nHeap++;
        heap[nHeap] = nNodes;

        zz = nHeap;
        tmp = heap[zz];
        final int weightTmp = weight[tmp];
        while (weightTmp < weight[heap[zz >> 1]]) {
          heap[zz] = heap[zz >> 1];
          zz >>= 1;
        }
        heap[zz] = tmp;
      }

      for (int i = 1; i <= alphaSize; i++) {
        int j = 0;
        int k = i;

        for (int parentK; (parentK = parent[k]) >= 0;) {
          k = parentK;
          j++;
        }

        len[i - 1] = (byte) j;
        if (j > maxLen) {
          tooLong = true;
        }
      }

      if (tooLong) {
        for (int i = 1; i < alphaSize; i++) {
          int j = weight[i] >> 8;
          j = 1 + (j >> 1);
          weight[i] = j << 8;
        }
      }
    }
  }

  // State of the current stream

  /** Where the current stream is written, or null when no stream is open. */
  private OutputStream out;

  /**
   * In the range 1 .. 9 while a stream is open. The block size of the current stream is 100000 *
   * this number.
   */
  private int blockSize100k;
  private int allowableBlockSize;
  private int combinedCRC;
  private final Crc32 crc32 = new Crc32();

  // Bit and byte output

  private int bsBuff;
  private int bsLive;
  private final byte[] outBuf = new byte[OUTPUT_BUFFER_SIZE];
  private int outPos;

  // State of the current block

  /**
   * Index of the last char in the block, so the block size == last + 1.
   */
  private int last;

  /**
   * Index in fmap[] of original string after sorting.
   */
  private int origPtr;

  private int nInUse;
  private int nMTF;

  /*
   * Used when sorting. If too many long comparisons happen, the main sort stops and the block is
   * sorted with the fallback sort.
   */
  private int workDone;
  private int workLimit;

  private int currentChar = -1;
  private int runLength;

  // Working memory. Small tables are allocated with the instance. The block-sized arrays are
  // allocated when first needed and grow with the blocks, up to what the block size requires. The
  // tables only the main sort uses are allocated the first time it runs.

  private final boolean[] inUse = new boolean[256];
  private final byte[] unseqToSeq = new byte[256];
  private final int[] mtfFreq = new int[MAX_ALPHA_SIZE];
  private final byte[] generateMTFValuesYy = new byte[256];
  private final byte[][] sendMTFValuesLen = new byte[N_GROUPS][MAX_ALPHA_SIZE];
  private final int[][] sendMTFValuesRfreq = new int[N_GROUPS][MAX_ALPHA_SIZE];
  private final int[] sendMTFValuesFave = new int[N_GROUPS];
  private final short[] sendMTFValuesCost = new short[N_GROUPS];
  private final int[][] sendMTFValuesCode = new int[N_GROUPS][MAX_ALPHA_SIZE];
  private final byte[] sendMTFValues2Pos = new byte[N_GROUPS];
  private final boolean[] sentMTFValues4InUse16 = new boolean[16];
  private final int[] heap = new int[MAX_ALPHA_SIZE + 2];
  private final int[] weight = new int[MAX_ALPHA_SIZE * 2];
  private final int[] parent = new int[MAX_ALPHA_SIZE * 2];
  private final int[] fallbackFtab = new int[257];
  private final int[] fallbackStackLo = new int[FALLBACK_QSORT_STACK_SIZE];
  private final int[] fallbackStackHi = new int[FALLBACK_QSORT_STACK_SIZE];

  private byte[] selector = new byte[0];
  private byte[] selectorMtf = new byte[0];

  /** The block, from index 1, with room after it for the overshoot area of the main sort. */
  private byte[] block;
  private int[] fmap = new int[0];
  /**
   * Shared by the main sort, which uses it as the quadrant array, and the move-to-front coding,
   * which uses it for the coded symbols. Both are used only temporarily and independently.
   */
  private char[] sfmap = new char[0];
  private int[] eclass = new int[0];
  private int[] bhtab = new int[0];

  private int[] ftab;
  private int[] stackLl;
  private int[] stackHh;
  private int[] stackDd;
  private int[] mainSortRunningOrder;
  private int[] mainSortCopy;
  private boolean[] mainSortBigDone;

  /**
   * Creates a compressor with no stream open. Call {@link #start(OutputStream, int)} to begin one.
   */
  public CBZip2OutputStream() {
  }

  /**
   * Constructs a new <tt>CBZip2OutputStream</tt> with a block size of 900k.
   * <p>
   * <b>Attention: </b>The caller is responsible to write the two BZip2 magic bytes <tt>"BZ"</tt> to
   * the specified stream prior to calling this constructor.
   * </p>
   * @param out * the destination stream.
   * @throws IOException          if an I/O error occurs in the specified stream.
   * @throws NullPointerException if <code>out == null</code>.
   */
  public CBZip2OutputStream(final OutputStream out) throws IOException {
    start(out, MAX_BLOCK_SIZE);
  }

  /**
   * Begins a new stream, written to the given output, with the given block size. The caller is
   * responsible for writing the two signature bytes "BZ" before this call. Any stream this instance
   * was writing and did not finish is abandoned.
   * @param out           the destination
   * @param blockSize100k the block size in units of 100 KB, 1 to 9
   * @throws IllegalArgumentException if the block size is out of range
   */
  public void start(final OutputStream out, final int blockSize100k) throws IOException {
    if (blockSize100k < 1 || blockSize100k > MAX_BLOCK_SIZE) {
      throw new IllegalArgumentException(
        "blockSize(" + blockSize100k + ") must be between 1 and " + MAX_BLOCK_SIZE);
    }
    this.out = Objects.requireNonNull(out, "out is null");
    this.blockSize100k = blockSize100k;
    this.bsBuff = 0;
    this.bsLive = 0;
    this.outPos = 0;
    this.combinedCRC = 0;
    this.currentChar = -1;
    this.runLength = 0;
    if (this.block == null) {
      this.block = new byte[Math.min(INITIAL_BLOCK_CAPACITY, maxBlockArrayLength())];
    }

    /*
     * Write `magic' bytes h indicating file-format == huffmanised, followed by a digit indicating
     * blockSize100k.
     */
    bsPutUByte('h');
    bsPutUByte((int) '0' + this.blockSize100k);

    initBlock();
  }

  /** Returns whether a stream is open, that is started and not yet finished. */
  public boolean isStarted() {
    return out != null;
  }

  /** The length of the block array the block size of the current stream needs at most. */
  private int maxBlockArrayLength() {
    return this.blockSize100k * BASE_BLOCK_SIZE + 1 + NUM_OVERSHOOT_BYTES;
  }

  /**
   * Returns a capacity for an array that must hold at least {@code needed} entries: the next power
   * of two, but no more than {@code max}, and never less than {@code needed}.
   */
  private static int capacity(int needed, int max) {
    int c = needed <= 1024 ? 1024 : Integer.highestOneBit(needed - 1) << 1;
    return Math.max(needed, Math.min(c, max));
  }

  private byte[] growBlock(int needed) {
    byte[] newBlock = new byte[capacity(needed, maxBlockArrayLength())];
    System.arraycopy(this.block, 0, newBlock, 0, this.last + 2);
    this.block = newBlock;
    return newBlock;
  }

  @Override
  public void write(final int b) throws IOException {
    if (this.out != null) {
      write0(b);
    } else {
      throw new IOException("closed");
    }
  }

  private void writeRun() throws IOException {
    final int lastShadow = this.last;

    if (lastShadow < this.allowableBlockSize) {
      final int currentCharShadow = this.currentChar;
      final boolean[] inUseShadow = this.inUse;
      inUseShadow[currentCharShadow] = true;
      final byte ch = (byte) currentCharShadow;

      int runLengthShadow = this.runLength;
      this.crc32.updateCRC(currentCharShadow, runLengthShadow);

      byte[] block = this.block;
      if (lastShadow + 6 >= block.length) {
        block = growBlock(lastShadow + 7);
      }

      switch (runLengthShadow) {
        case 1:
          block[lastShadow + 2] = ch;
          this.last = lastShadow + 1;
          break;

        case 2:
          block[lastShadow + 2] = ch;
          block[lastShadow + 3] = ch;
          this.last = lastShadow + 2;
          break;

        case 3:
          block[lastShadow + 2] = ch;
          block[lastShadow + 3] = ch;
          block[lastShadow + 4] = ch;
          this.last = lastShadow + 3;
          break;

        default:
          runLengthShadow -= 4;
          inUseShadow[runLengthShadow] = true;
          block[lastShadow + 2] = ch;
          block[lastShadow + 3] = ch;
          block[lastShadow + 4] = ch;
          block[lastShadow + 5] = ch;
          block[lastShadow + 6] = (byte) runLengthShadow;
          this.last = lastShadow + 5;
          break;
      }
    } else {
      endBlock();
      initBlock();
      writeRun();
    }
  }

  /**
   * Completes the current stream, writing everything that is buffered to the output. The output is
   * not closed. The working memory is kept for the next stream. Does nothing if no stream is open.
   */
  public void finish() throws IOException {
    if (out != null) {
      try {
        if (this.runLength > 0) {
          writeRun();
        }
        this.currentChar = -1;
        endBlock();
        endCompression();
        drain();
      } finally {
        this.out = null;
      }
    }
  }

  @Override
  public void close() throws IOException {
    OutputStream outShadow = this.out;
    if (outShadow != null) {
      try {
        finish();
      } finally {
        outShadow.close();
      }
    }
  }

  /**
   * Writes the compressed bytes buffered so far to the output and flushes it. The bits of a byte
   * that is not complete yet, and the block being collected, stay buffered.
   */
  @Override
  public void flush() throws IOException {
    OutputStream outShadow = this.out;
    if (outShadow != null) {
      drain();
      outShadow.flush();
    }
  }

  private void initBlock() {
    // blockNo++;
    this.crc32.initialiseCRC();
    this.last = -1;
    // ch = 0;

    boolean[] inUse = this.inUse;
    for (int i = 256; --i >= 0;) {
      inUse[i] = false;
    }

    /* 20 is just a paranoia constant */
    this.allowableBlockSize = (this.blockSize100k * BASE_BLOCK_SIZE) - 20;
  }

  private void endBlock() throws IOException {
    int blockCRC = this.crc32.getFinalCRC();
    this.combinedCRC = (this.combinedCRC << 1) | (this.combinedCRC >>> 31);
    this.combinedCRC ^= blockCRC;

    // empty block at end of file
    if (this.last == -1) {
      return;
    }

    /* sort the block and establish posn of original string */
    blockSort();

    /*
     * A 6-byte block header, the value chosen arbitrarily as 0x314159265359 :-). A 32 bit value
     * does not really give a strong enough guarantee that the value will not appear by chance in
     * the compressed data stream. Worst-case probability of this event, for a 900k block, is about
     * 2.0e-3 for 32 bits, 1.0e-5 for 40 bits and 4.0e-8 for 48 bits. For a compressed file of size
     * 100Gb -- about 100000 blocks -- only a 48-bit marker will do. NB: normal compression/
     * decompression do not rely on these statistical properties. They are only important when
     * trying to recover blocks from damaged files.
     */
    bsPutUByte(0x31);
    bsPutUByte(0x41);
    bsPutUByte(0x59);
    bsPutUByte(0x26);
    bsPutUByte(0x53);
    bsPutUByte(0x59);

    /* Now the block's CRC, so it is in a known place. */
    bsPutInt(blockCRC);

    /* Now a single bit indicating randomisation, which this compressor never uses. */
    bsW(1, 0);

    /* Finally, block's contents proper. */
    moveToFrontCodeAndSend();
  }

  private void endCompression() throws IOException {
    /*
     * Now another magic 48-bit number, 0x177245385090, to indicate the end of the last block.
     * (sqrt(pi), if you want to know. I did want to use e, but it contains too much repetition --
     * 27 18 28 18 28 46 -- for me to feel statistically comfortable. Call me paranoid.)
     */
    bsPutUByte(0x17);
    bsPutUByte(0x72);
    bsPutUByte(0x45);
    bsPutUByte(0x38);
    bsPutUByte(0x50);
    bsPutUByte(0x90);

    bsPutInt(this.combinedCRC);
    bsFinishedWithStream();
  }

  @Override
  public void write(final byte[] buf, int offs, final int len) throws IOException {
    if (offs < 0) {
      throw new IndexOutOfBoundsException("offs(" + offs + ") < 0.");
    }
    if (len < 0) {
      throw new IndexOutOfBoundsException("len(" + len + ") < 0.");
    }
    if (offs + len > buf.length) {
      throw new IndexOutOfBoundsException(
        "offs(" + offs + ") + len(" + len + ") > buf.length(" + buf.length + ").");
    }
    if (this.out == null) {
      throw new IOException("stream closed");
    }

    for (int hi = offs + len; offs < hi;) {
      write0(buf[offs++]);
    }
  }

  private void write0(int b) throws IOException {
    if (this.currentChar != -1) {
      b &= 0xff;
      if (this.currentChar == b) {
        if (++this.runLength > 254) {
          writeRun();
          this.currentChar = -1;
          this.runLength = 0;
        }
        // else nothing to do
      } else {
        writeRun();
        this.runLength = 1;
        this.currentChar = b;
      }
    } else {
      this.currentChar = b & 0xff;
      this.runLength++;
    }
  }

  private static void hbAssignCodes(final int[] code, final byte[] length, final int minLen,
    final int maxLen, final int alphaSize) {
    int vec = 0;
    for (int n = minLen; n <= maxLen; n++) {
      for (int i = 0; i < alphaSize; i++) {
        if ((length[i] & 0xff) == n) {
          code[i] = vec;
          vec++;
        }
      }
      vec <<= 1;
    }
  }

  // Byte output. Compressed bytes are collected in outBuf and written to the output when it is
  // full, at the end of a stream, and on flush. The coding loops that write many bits first make
  // sure that outBuf has room for what they write, then write to it directly.

  /** Writes the collected compressed bytes to the output. */
  private void drain() throws IOException {
    if (this.outPos > 0) {
      this.out.write(this.outBuf, 0, this.outPos);
      this.outPos = 0;
    }
  }

  /**
   * Returns the position in outBuf at which the caller may write the given number of bytes, which
   * is the given position unless the collected bytes had to be written out first.
   */
  private int reserve(int pos, int bytes) throws IOException {
    if (pos > OUTPUT_BUFFER_SIZE - bytes) {
      this.outPos = pos;
      drain();
      return 0;
    }
    return pos;
  }

  private void bsFinishedWithStream() throws IOException {
    int pos = reserve(this.outPos, 8);
    while (this.bsLive > 0) {
      int ch = this.bsBuff >> 24;
      this.outBuf[pos++] = (byte) ch; // write 8-bit
      this.bsBuff <<= 8;
      this.bsLive -= 8;
    }
    this.bsLive = 0;
    this.outPos = pos;
  }

  private void bsW(final int n, final int v) throws IOException {
    int bsLiveShadow = this.bsLive;
    int bsBuffShadow = this.bsBuff;

    if (bsLiveShadow >= 8) {
      final byte[] buf = this.outBuf;
      int pos = reserve(this.outPos, 4);
      while (bsLiveShadow >= 8) {
        buf[pos++] = (byte) (bsBuffShadow >> 24); // write 8-bit
        bsBuffShadow <<= 8;
        bsLiveShadow -= 8;
      }
      this.outPos = pos;
    }

    this.bsBuff = bsBuffShadow | (v << (32 - bsLiveShadow - n));
    this.bsLive = bsLiveShadow + n;
  }

  private void bsPutUByte(final int c) throws IOException {
    bsW(8, c);
  }

  private void bsPutInt(final int u) throws IOException {
    bsW(8, (u >> 24) & 0xff);
    bsW(8, (u >> 16) & 0xff);
    bsW(8, (u >> 8) & 0xff);
    bsW(8, u & 0xff);
  }

  private void sendMTFValues() throws IOException {
    final byte[][] len = this.sendMTFValuesLen;
    final int alphaSize = this.nInUse + 2;

    for (int t = N_GROUPS; --t >= 0;) {
      byte[] lenT = len[t];
      for (int v = alphaSize; --v >= 0;) {
        lenT[v] = GREATER_ICOST;
      }
    }

    /* Decide how many coding tables to use */
    // assert (this.nMTF > 0) : this.nMTF;
    final int nGroups = (this.nMTF < 200) ? 2
      : (this.nMTF < 600) ? 3
      : (this.nMTF < 1200) ? 4
      : (this.nMTF < 2400) ? 5
      : 6;

    /* Generate an initial set of coding tables */
    sendMTFValues0(nGroups, alphaSize);

    /*
     * Iterate up to N_ITERS times to improve the tables.
     */
    final int nSelectors = sendMTFValues1(nGroups, alphaSize);

    /* Compute MTF values for the selectors. */
    sendMTFValues2(nGroups, nSelectors);

    /* Assign actual codes for the tables. */
    sendMTFValues3(nGroups, alphaSize);

    /* Transmit the mapping table. */
    sendMTFValues4();

    /* Now the selectors. */
    sendMTFValues5(nGroups, nSelectors);

    /* Now the coding tables. */
    sendMTFValues6(nGroups, alphaSize);

    /* And finally, the block data proper */
    sendMTFValues7();
  }

  private void sendMTFValues0(final int nGroups, final int alphaSize) {
    final byte[][] len = this.sendMTFValuesLen;
    final int[] mtfFreq = this.mtfFreq;

    int remF = this.nMTF;
    int gs = 0;

    for (int nPart = nGroups; nPart > 0; nPart--) {
      final int tFreq = remF / nPart;
      int ge = gs - 1;
      int aFreq = 0;

      for (final int a = alphaSize - 1; (aFreq < tFreq) && (ge < a);) {
        aFreq += mtfFreq[++ge];
      }

      if ((ge > gs) && (nPart != nGroups) && (nPart != 1) && (((nGroups - nPart) & 1) != 0)) {
        aFreq -= mtfFreq[ge--];
      }

      final byte[] lenNp = len[nPart - 1];
      for (int v = alphaSize; --v >= 0;) {
        if ((v >= gs) && (v <= ge)) {
          lenNp[v] = LESSER_ICOST;
        } else {
          lenNp[v] = GREATER_ICOST;
        }
      }

      gs = ge + 1;
      remF -= aFreq;
    }
  }

  private int sendMTFValues1(final int nGroups, final int alphaSize) {
    final int[][] rfreq = this.sendMTFValuesRfreq;
    final int[] fave = this.sendMTFValuesFave;
    final short[] cost = this.sendMTFValuesCost;
    final char[] sfmap = this.sfmap;
    final int nMTFShadow = this.nMTF;
    final int maxSelectors = (nMTFShadow + G_SIZE - 1) / G_SIZE;
    if (this.selector.length < maxSelectors) {
      this.selector = new byte[maxSelectors];
      this.selectorMtf = new byte[maxSelectors];
    }
    final byte[] selector = this.selector;
    final byte[][] len = this.sendMTFValuesLen;
    final byte[] len0 = len[0];
    final byte[] len1 = len[1];
    final byte[] len2 = len[2];
    final byte[] len3 = len[3];
    final byte[] len4 = len[4];
    final byte[] len5 = len[5];

    int nSelectors = 0;

    for (int iter = 0; iter < N_ITERS; iter++) {
      for (int t = nGroups; --t >= 0;) {
        fave[t] = 0;
        int[] rfreqt = rfreq[t];
        for (int i = alphaSize; --i >= 0;) {
          rfreqt[i] = 0;
        }
      }

      nSelectors = 0;

      for (int gs = 0; gs < this.nMTF;) {
        /* Set group start & end marks. */

        /*
         * Calculate the cost of this group as coded by each of the coding tables.
         */

        final int ge = Math.min(gs + G_SIZE - 1, nMTFShadow - 1);

        if (nGroups == N_GROUPS) {
          // unrolled version of the else-block

          short cost0 = 0;
          short cost1 = 0;
          short cost2 = 0;
          short cost3 = 0;
          short cost4 = 0;
          short cost5 = 0;

          for (int i = gs; i <= ge; i++) {
            final int icv = sfmap[i];
            cost0 += len0[icv] & 0xff;
            cost1 += len1[icv] & 0xff;
            cost2 += len2[icv] & 0xff;
            cost3 += len3[icv] & 0xff;
            cost4 += len4[icv] & 0xff;
            cost5 += len5[icv] & 0xff;
          }

          cost[0] = cost0;
          cost[1] = cost1;
          cost[2] = cost2;
          cost[3] = cost3;
          cost[4] = cost4;
          cost[5] = cost5;
        } else {
          for (int t = nGroups; --t >= 0;) {
            cost[t] = 0;
          }

          for (int i = gs; i <= ge; i++) {
            final int icv = sfmap[i];
            for (int t = nGroups; --t >= 0;) {
              cost[t] += len[t][icv] & 0xff;
            }
          }
        }

        /*
         * Find the coding table which is best for this group, and record its identity in the
         * selector table.
         */
        int bt = -1;
        for (int t = nGroups, bc = 999999999; --t >= 0;) {
          final int costT = cost[t];
          if (costT < bc) {
            bc = costT;
            bt = t;
          }
        }

        fave[bt]++;
        selector[nSelectors] = (byte) bt;
        nSelectors++;

        /*
         * Increment the symbol frequencies for the selected table.
         */
        final int[] rfreqBt = rfreq[bt];
        for (int i = gs; i <= ge; i++) {
          rfreqBt[sfmap[i]]++;
        }

        gs = ge + 1;
      }

      /*
       * Recompute the tables based on the accumulated frequencies.
       */
      for (int t = 0; t < nGroups; t++) {
        hbMakeCodeLengths(len[t], rfreq[t], alphaSize, 20);
      }
    }

    return nSelectors;
  }

  private void sendMTFValues2(final int nGroups, final int nSelectors) {
    // assert (nGroups < 8) : nGroups;

    byte[] pos = this.sendMTFValues2Pos;
    final byte[] selector = this.selector;
    final byte[] selectorMtf = this.selectorMtf;

    for (int i = nGroups; --i >= 0;) {
      pos[i] = (byte) i;
    }

    for (int i = 0; i < nSelectors; i++) {
      final byte llI = selector[i];
      byte tmp = pos[0];
      int j = 0;

      while (llI != tmp) {
        j++;
        byte tmp2 = tmp;
        tmp = pos[j];
        pos[j] = tmp2;
      }

      pos[0] = tmp;
      selectorMtf[i] = (byte) j;
    }
  }

  private void sendMTFValues3(final int nGroups, final int alphaSize) {
    int[][] code = this.sendMTFValuesCode;
    byte[][] len = this.sendMTFValuesLen;

    for (int t = 0; t < nGroups; t++) {
      int minLen = 32;
      int maxLen = 0;
      final byte[] lenT = len[t];
      for (int i = alphaSize; --i >= 0;) {
        final int l = lenT[i] & 0xff;
        if (l > maxLen) {
          maxLen = l;
        }
        if (l < minLen) {
          minLen = l;
        }
      }

      // assert (maxLen <= 20) : maxLen;
      // assert (minLen >= 1) : minLen;

      hbAssignCodes(code[t], len[t], minLen, maxLen, alphaSize);
    }
  }

  private void sendMTFValues4() throws IOException {
    final boolean[] inUse = this.inUse;
    final boolean[] inUse16 = this.sentMTFValues4InUse16;

    for (int i = 16; --i >= 0;) {
      inUse16[i] = false;
      final int i16 = i * 16;
      for (int j = 16; --j >= 0;) {
        if (inUse[i16 + j]) {
          inUse16[i] = true;
          break;
        }
      }
    }

    for (int i = 0; i < 16; i++) {
      bsW(1, inUse16[i] ? 1 : 0);
    }

    final byte[] buf = this.outBuf;
    // At most 256 bits follow
    int pos = reserve(this.outPos, 40);
    int bsLiveShadow = this.bsLive;
    int bsBuffShadow = this.bsBuff;

    for (int i = 0; i < 16; i++) {
      if (inUse16[i]) {
        final int i16 = i * 16;
        for (int j = 0; j < 16; j++) {
          // inlined: bsW(1, inUse[i16 + j] ? 1 : 0);
          while (bsLiveShadow >= 8) {
            buf[pos++] = (byte) (bsBuffShadow >> 24); // write 8-bit
            bsBuffShadow <<= 8;
            bsLiveShadow -= 8;
          }
          if (inUse[i16 + j]) {
            bsBuffShadow |= 1 << (32 - bsLiveShadow - 1);
          }
          bsLiveShadow++;
        }
      }
    }

    this.outPos = pos;
    this.bsBuff = bsBuffShadow;
    this.bsLive = bsLiveShadow;
  }

  private void sendMTFValues5(final int nGroups, final int nSelectors) throws IOException {
    bsW(3, nGroups);
    bsW(15, nSelectors);

    final byte[] buf = this.outBuf;
    final byte[] selectorMtf = this.selectorMtf;

    int pos = this.outPos;
    int bsLiveShadow = this.bsLive;
    int bsBuffShadow = this.bsBuff;

    for (int i = 0; i < nSelectors; i++) {
      // Each selector takes at most 6 bits
      pos = reserve(pos, 8);
      for (int j = 0, hj = selectorMtf[i] & 0xff; j < hj; j++) {
        // inlined: bsW(1, 1);
        while (bsLiveShadow >= 8) {
          buf[pos++] = (byte) (bsBuffShadow >> 24);
          bsBuffShadow <<= 8;
          bsLiveShadow -= 8;
        }
        bsBuffShadow |= 1 << (32 - bsLiveShadow - 1);
        bsLiveShadow++;
      }

      // inlined: bsW(1, 0);
      while (bsLiveShadow >= 8) {
        buf[pos++] = (byte) (bsBuffShadow >> 24);
        bsBuffShadow <<= 8;
        bsLiveShadow -= 8;
      }
      // bsBuffShadow |= 0 << (32 - bsLiveShadow - 1);
      bsLiveShadow++;
    }

    this.outPos = pos;
    this.bsBuff = bsBuffShadow;
    this.bsLive = bsLiveShadow;
  }

  private void sendMTFValues6(final int nGroups, final int alphaSize) throws IOException {
    final byte[][] len = this.sendMTFValuesLen;
    final byte[] buf = this.outBuf;

    int pos = this.outPos;
    int bsLiveShadow = this.bsLive;
    int bsBuffShadow = this.bsBuff;

    for (int t = 0; t < nGroups; t++) {
      // A table takes at most 5 + 258 * 41 bits
      pos = reserve(pos, 1400);
      byte[] lenT = len[t];
      int curr = lenT[0] & 0xff;

      // inlined: bsW(5, curr);
      while (bsLiveShadow >= 8) {
        buf[pos++] = (byte) (bsBuffShadow >> 24); // write 8-bit
        bsBuffShadow <<= 8;
        bsLiveShadow -= 8;
      }
      bsBuffShadow |= curr << (32 - bsLiveShadow - 5);
      bsLiveShadow += 5;

      for (int i = 0; i < alphaSize; i++) {
        int lti = lenT[i] & 0xff;
        while (curr < lti) {
          // inlined: bsW(2, 2);
          while (bsLiveShadow >= 8) {
            buf[pos++] = (byte) (bsBuffShadow >> 24); // write 8-bit
            bsBuffShadow <<= 8;
            bsLiveShadow -= 8;
          }
          bsBuffShadow |= 2 << (32 - bsLiveShadow - 2);
          bsLiveShadow += 2;

          curr++; /* 10 */
        }

        while (curr > lti) {
          // inlined: bsW(2, 3);
          while (bsLiveShadow >= 8) {
            buf[pos++] = (byte) (bsBuffShadow >> 24); // write 8-bit
            bsBuffShadow <<= 8;
            bsLiveShadow -= 8;
          }
          bsBuffShadow |= 3 << (32 - bsLiveShadow - 2);
          bsLiveShadow += 2;

          curr--; /* 11 */
        }

        // inlined: bsW(1, 0);
        while (bsLiveShadow >= 8) {
          buf[pos++] = (byte) (bsBuffShadow >> 24); // write 8-bit
          bsBuffShadow <<= 8;
          bsLiveShadow -= 8;
        }
        // bsBuffShadow |= 0 << (32 - bsLiveShadow - 1);
        bsLiveShadow++;
      }
    }

    this.outPos = pos;
    this.bsBuff = bsBuffShadow;
    this.bsLive = bsLiveShadow;
  }

  private void sendMTFValues7() throws IOException {
    final byte[][] len = this.sendMTFValuesLen;
    final int[][] code = this.sendMTFValuesCode;
    final byte[] buf = this.outBuf;
    final byte[] selector = this.selector;
    final char[] sfmap = this.sfmap;
    final int nMTFShadow = this.nMTF;

    int selCtr = 0;

    int pos = this.outPos;
    int bsLiveShadow = this.bsLive;
    int bsBuffShadow = this.bsBuff;

    for (int gs = 0; gs < nMTFShadow;) {
      // A group of 50 symbols takes at most 50 * 20 bits
      pos = reserve(pos, 132);
      final int ge = Math.min(gs + G_SIZE - 1, nMTFShadow - 1);
      final int selectorSelCtr = selector[selCtr] & 0xff;
      final int[] codeSelCtr = code[selectorSelCtr];
      final byte[] lenSelCtr = len[selectorSelCtr];

      while (gs <= ge) {
        final int sfmapI = sfmap[gs];

        // inlined: bsW(lenSelCtr[sfmapI] & 0xff,
        // codeSelCtr[sfmapI]);
        while (bsLiveShadow >= 8) {
          buf[pos++] = (byte) (bsBuffShadow >> 24);
          bsBuffShadow <<= 8;
          bsLiveShadow -= 8;
        }
        final int n = lenSelCtr[sfmapI] & 0xFF;
        bsBuffShadow |= codeSelCtr[sfmapI] << (32 - bsLiveShadow - n);
        bsLiveShadow += n;

        gs++;
      }

      gs = ge + 1;
      selCtr++;
    }

    this.outPos = pos;
    this.bsBuff = bsBuffShadow;
    this.bsLive = bsLiveShadow;
  }

  private void moveToFrontCodeAndSend() throws IOException {
    bsW(24, this.origPtr);
    generateMTFValues();
    sendMTFValues();
  }

  /**
   * This is the most hammered method of this class.
   * <p>
   * This is the version using unrolled loops. Normally I never use such ones in Java code. The
   * unrolling has shown a noticeable performance improvement on JRE 1.4.2 (Linux i586 / HotSpot
   * Client). Of course it depends on the JIT compiler of the vm.
   * </p>
   * @return whether the sort has done more work than allowed, and should be abandoned
   */
  @SuppressWarnings({ "checkstyle:InnerAssignment", "checkstyle:EmptyBlock",
    "checkstyle:MethodLength" })
  private boolean mainSimpleSort(final int lo, final int hi, final int d) {
    final int bigN = hi - lo + 1;
    if (bigN < 2) {
      return this.workDone > this.workLimit;
    }

    int hp = 0;
    while (INCS[hp] < bigN) {
      hp++;
    }

    final int[] fmap = this.fmap;
    final char[] quadrant = this.sfmap;
    final byte[] block = this.block;
    final int lastShadow = this.last;
    final int lastPlus1 = lastShadow + 1;
    final int workLimitShadow = this.workLimit;
    int workDoneShadow = this.workDone;

    // Following block contains unrolled code which could be shortened by
    // coding it in additional loops.

    HP: while (--hp >= 0) {
      final int h = INCS[hp];
      final int mj = lo + h - 1;

      for (int i = lo + h; i <= hi;) {
        // copy
        for (int k = 3; (i <= hi) && (--k >= 0); i++) {
          final int v = fmap[i];
          final int vd = v + d;
          int j = i;

          // for (int a;
          // (j > mj) && mainGtU((a = fmap[j - h]) + d, vd,
          // block, quadrant, lastShadow);
          // j -= h) {
          // fmap[j] = a;
          // }
          //
          // unrolled version:

          // start inline mainGTU
          boolean onceRunned = false;
          int a = 0;

          HAMMER: while (true) {
            if (onceRunned) {
              fmap[j] = a;
              if ((j -= h) <= mj) {
                break;
              }
            } else {
              onceRunned = true;
            }

            a = fmap[j - h];
            int i1 = a + d;
            int i2 = vd;

            // following could be done in a loop, but
            // unrolled it for performance:
            if (block[i1 + 1] == block[i2 + 1]) {
              if (block[i1 + 2] == block[i2 + 2]) {
                if (block[i1 + 3] == block[i2 + 3]) {
                  if (block[i1 + 4] == block[i2 + 4]) {
                    if (block[i1 + 5] == block[i2 + 5]) {
                      if (block[(i1 += 6)] == block[(i2 += 6)]) {
                        int x = lastShadow;
                        while (x > 0) {
                          x -= 4;

                          if (block[i1 + 1] == block[i2 + 1]) {
                            if (quadrant[i1] == quadrant[i2]) {
                              if (block[i1 + 2] == block[i2 + 2]) {
                                if (quadrant[i1 + 1] == quadrant[i2 + 1]) {
                                  if (block[i1 + 3] == block[i2 + 3]) {
                                    if (quadrant[i1 + 2] == quadrant[i2 + 2]) {
                                      if (block[i1 + 4] == block[i2 + 4]) {
                                        if (quadrant[i1 + 3] == quadrant[i2 + 3]) {
                                          if ((i1 += 4) >= lastPlus1) {
                                            i1 -= lastPlus1;
                                          }
                                          if ((i2 += 4) >= lastPlus1) {
                                            i2 -= lastPlus1;
                                          }
                                          workDoneShadow++;
                                        } else if ((quadrant[i1 + 3] > quadrant[i2 + 3])) {
                                          continue HAMMER;
                                        } else {
                                          break HAMMER;
                                        }
                                      } else if ((block[i1 + 4] & 0xff) > (block[i2 + 4] & 0xff)) {
                                        continue HAMMER;
                                      } else {
                                        break HAMMER;
                                      }
                                    } else if ((quadrant[i1 + 2] > quadrant[i2 + 2])) {
                                      continue HAMMER;
                                    } else {
                                      break HAMMER;
                                    }
                                  } else if ((block[i1 + 3] & 0xff) > (block[i2 + 3] & 0xff)) {
                                    continue HAMMER;
                                  } else {
                                    break HAMMER;
                                  }
                                } else if ((quadrant[i1 + 1] > quadrant[i2 + 1])) {
                                  continue HAMMER;
                                } else {
                                  break HAMMER;
                                }
                              } else if ((block[i1 + 2] & 0xff) > (block[i2 + 2] & 0xff)) {
                                continue HAMMER;
                              } else {
                                break HAMMER;
                              }
                            } else if ((quadrant[i1] > quadrant[i2])) {
                              continue HAMMER;
                            } else {
                              break HAMMER;
                            }
                          } else if ((block[i1 + 1] & 0xff) > (block[i2 + 1] & 0xff)) {
                            continue HAMMER;
                          } else {
                            break HAMMER;
                          }
                        }
                        break;
                      } // while x > 0
                      else {
                        if ((block[i1] & 0xff) <= (block[i2] & 0xff)) {
                          break;
                        }
                      }
                    } else if ((block[i1 + 5] & 0xff) > (block[i2 + 5] & 0xff)) {
                      // ignored
                    } else {
                      break;
                    }
                  } else if ((block[i1 + 4] & 0xff) > (block[i2 + 4] & 0xff)) {
                    // ignored
                  } else {
                    break;
                  }
                } else if ((block[i1 + 3] & 0xff) > (block[i2 + 3] & 0xff)) {
                  // ignored
                } else {
                  break;
                }
              } else if ((block[i1 + 2] & 0xff) > (block[i2 + 2] & 0xff)) {
                // ignored
              } else {
                break;
              }
            } else if ((block[i1 + 1] & 0xff) > (block[i2 + 1] & 0xff)) {
              // ignored
            } else {
              break;
            }
          }

          fmap[j] = v;
        }

        if ((i <= hi) && (workDoneShadow > workLimitShadow)) {
          break HP;
        }
      }
    }

    this.workDone = workDoneShadow;
    return workDoneShadow > workLimitShadow;
  }

  private static void vswap(int[] fmap, int p1, int p2, int n) {
    n += p1;
    while (p1 < n) {
      int t = fmap[p1];
      fmap[p1++] = fmap[p2];
      fmap[p2++] = t;
    }
  }

  private static byte med3(byte a, byte b, byte c) {
    return (a < b) ? (b < c ? b : a < c ? c : a) : (b > c ? b : a > c ? c : a);
  }

  private void blockSort() {
    final int nblock = this.last + 1;
    if (this.fmap.length < nblock) {
      this.fmap = new int[capacity(nblock, this.blockSize100k * BASE_BLOCK_SIZE)];
    }
    // The main sort reads the block, and the quadrant array it keeps in sfmap, up to
    // NUM_OVERSHOOT_BYTES + 1 entries past the end of the block. Both arrays get as much room
    // again, as the fixed size arrays of the original implementation had. The move-to-front
    // coding uses sfmap for at most nblock + 1 symbols.
    final int needed = nblock + 2 * (NUM_OVERSHOOT_BYTES + 1);
    if (this.sfmap.length < needed) {
      this.sfmap = new char[capacity(needed, maxBlockArrayLength())];
    }
    if (this.block.length < needed) {
      growBlock(needed);
    }

    // The byte before the first in the block, for the rotation that starts at the first
    this.block[0] = this.block[nblock];

    if (nblock < FALLBACK_THRESHOLD || !mainSort()) {
      fallbackSort(nblock);
    }

    int[] fmap = this.fmap;
    this.origPtr = -1;
    for (int i = 0, lastShadow = this.last; i <= lastShadow; i++) {
      if (fmap[i] == 0) {
        this.origPtr = i;
        break;
      }
    }
  }

  /**
   * Method "mainQSort3", file "blocksort.c", BZip2 1.0.2
   * @return whether the sort has done more work than allowed, and should be abandoned
   */
  private boolean mainQSort3(final int loSt, final int hiSt, final int dSt) {
    final int[] stackLl = this.stackLl;
    final int[] stackHh = this.stackHh;
    final int[] stackDd = this.stackDd;
    final int[] fmap = this.fmap;
    final byte[] block = this.block;

    stackLl[0] = loSt;
    stackHh[0] = hiSt;
    stackDd[0] = dSt;

    for (int sp = 1; --sp >= 0;) {
      final int lo = stackLl[sp];
      final int hi = stackHh[sp];
      final int d = stackDd[sp];

      if ((hi - lo < SMALL_THRESH) || (d > DEPTH_THRESH)) {
        if (mainSimpleSort(lo, hi, d)) {
          return true;
        }
      } else {
        final int d1 = d + 1;
        final int med =
          med3(block[fmap[lo] + d1], block[fmap[hi] + d1], block[fmap[(lo + hi) >>> 1] + d1])
            & 0xff;

        int unLo = lo;
        int unHi = hi;
        int ltLo = lo;
        int gtHi = hi;

        while (true) {
          while (unLo <= unHi) {
            final int n = ((int) block[fmap[unLo] + d1] & 0xff) - med;
            if (n == 0) {
              final int temp = fmap[unLo];
              fmap[unLo++] = fmap[ltLo];
              fmap[ltLo++] = temp;
            } else if (n < 0) {
              unLo++;
            } else {
              break;
            }
          }

          while (unLo <= unHi) {
            final int n = ((int) block[fmap[unHi] + d1] & 0xff) - med;
            if (n == 0) {
              final int temp = fmap[unHi];
              fmap[unHi--] = fmap[gtHi];
              fmap[gtHi--] = temp;
            } else if (n > 0) {
              unHi--;
            } else {
              break;
            }
          }

          if (unLo <= unHi) {
            final int temp = fmap[unLo];
            fmap[unLo++] = fmap[unHi];
            fmap[unHi--] = temp;
          } else {
            break;
          }
        }

        if (gtHi < ltLo) {
          stackLl[sp] = lo;
          stackHh[sp] = hi;
          stackDd[sp] = d1;
          sp++;
        } else {
          int n = Math.min((ltLo - lo), (unLo - ltLo));
          vswap(fmap, lo, unLo - n, n);
          int m = Math.min((hi - gtHi), (gtHi - unHi));
          vswap(fmap, unLo, hi - m + 1, m);

          n = lo + unLo - ltLo - 1;
          m = hi - (gtHi - unHi) + 1;

          stackLl[sp] = lo;
          stackHh[sp] = n;
          stackDd[sp] = d;
          sp++;

          stackLl[sp] = n + 1;
          stackHh[sp] = m - 1;
          stackDd[sp] = d1;
          sp++;

          stackLl[sp] = m;
          stackHh[sp] = hi;
          stackDd[sp] = d;
          sp++;
        }
      }
    }
    return false;
  }

  /**
   * The main sort of bzip2. Gives up when the block is so repetitive that sorting it takes more
   * comparisons than allowed.
   * @return whether the block was sorted
   */
  @SuppressWarnings("checkstyle:MethodLength")
  private boolean mainSort() {
    if (this.ftab == null) {
      this.ftab = new int[65537];
      this.stackLl = new int[QSORT_STACK_SIZE];
      this.stackHh = new int[QSORT_STACK_SIZE];
      this.stackDd = new int[QSORT_STACK_SIZE];
      this.mainSortRunningOrder = new int[256];
      this.mainSortCopy = new int[256];
      this.mainSortBigDone = new boolean[256];
    }
    final int[] runningOrder = this.mainSortRunningOrder;
    final int[] copy = this.mainSortCopy;
    final boolean[] bigDone = this.mainSortBigDone;
    final int[] ftab = this.ftab;
    final byte[] block = this.block;
    final int[] fmap = this.fmap;
    final char[] quadrant = this.sfmap;
    final int lastShadow = this.last;
    this.workLimit = WORK_FACTOR * lastShadow;
    this.workDone = 0;
    final int workLimitShadow = this.workLimit;

    // Set up the 2-byte frequency table
    for (int i = 65537; --i >= 0;) {
      ftab[i] = 0;
    }

    /*
     * In the various block-sized structures, live data runs from 0 to last+NUM_OVERSHOOT_BYTES
     * inclusive. First, set up the overshoot area for block.
     */
    for (int i = 0; i < NUM_OVERSHOOT_BYTES; i++) {
      block[lastShadow + i + 2] = block[(i % (lastShadow + 1)) + 1];
    }
    for (int i = lastShadow + NUM_OVERSHOOT_BYTES + 1; --i >= 0;) {
      quadrant[i] = 0;
    }
    block[0] = block[lastShadow + 1];

    // Complete the initial radix sort:

    int c1 = block[0] & 0xff;
    for (int i = 0; i <= lastShadow; i++) {
      final int c2 = block[i + 1] & 0xff;
      ftab[(c1 << 8) + c2]++;
      c1 = c2;
    }

    for (int i = 1; i <= 65536; i++) {
      ftab[i] += ftab[i - 1];
    }

    c1 = block[1] & 0xff;
    for (int i = 0; i < lastShadow; i++) {
      final int c2 = block[i + 2] & 0xff;
      fmap[--ftab[(c1 << 8) + c2]] = i;
      c1 = c2;
    }

    fmap[--ftab[((block[lastShadow + 1] & 0xff) << 8) + (block[1] & 0xff)]] = lastShadow;

    /*
     * Now ftab contains the first loc of every small bucket. Calculate the running order, from
     * smallest to largest big bucket.
     */
    for (int i = 256; --i >= 0;) {
      bigDone[i] = false;
      runningOrder[i] = i;
    }

    for (int h = 364; h != 1;) {
      h /= 3;
      for (int i = h; i <= 255; i++) {
        final int vv = runningOrder[i];
        final int a = ftab[(vv + 1) << 8] - ftab[vv << 8];
        final int b = h - 1;
        int j = i;
        for (int ro = runningOrder[j - h]; (ftab[(ro + 1) << 8] - ftab[ro << 8]) > a; ro =
          runningOrder[j - h]) {
          runningOrder[j] = ro;
          j -= h;
          if (j <= b) {
            break;
          }
        }
        runningOrder[j] = vv;
      }
    }

    /*
     * The main sorting loop.
     */
    for (int i = 0; i <= 255; i++) {
      /*
       * Process big buckets, starting with the least full.
       */
      final int ss = runningOrder[i];

      // Step 1:
      /*
       * Complete the big bucket [ss] by quick sorting any unsorted small buckets [ss, j]. Hopefully
       * previous pointer-scanning phases have already completed many of the small buckets [ss, j],
       * so we don't have to sort them at all.
       */
      for (int j = 0; j <= 255; j++) {
        final int sb = (ss << 8) + j;
        final int ftabSb = ftab[sb];
        if ((ftabSb & SET_MASK) != SET_MASK) {
          final int lo = ftabSb & CLEAR_MASK;
          final int hi = (ftab[sb + 1] & CLEAR_MASK) - 1;
          if (hi > lo) {
            if (mainQSort3(lo, hi, 2) || this.workDone > workLimitShadow) {
              return false;
            }
          }
          ftab[sb] = ftabSb | SET_MASK;
        }
      }

      // Step 2:
      // Now scan this big bucket to synthesise the
      // sorted order for small buckets [t, ss] for all t != ss.

      for (int j = 0; j <= 255; j++) {
        copy[j] = ftab[(j << 8) + ss] & CLEAR_MASK;
      }

      for (int j = ftab[ss << 8] & CLEAR_MASK, hj = (ftab[(ss + 1) << 8] & CLEAR_MASK); j
          < hj; j++) {
        final int fmapJ = fmap[j];
        c1 = block[fmapJ] & 0xff;
        if (!bigDone[c1]) {
          fmap[copy[c1]] = (fmapJ == 0) ? lastShadow : (fmapJ - 1);
          copy[c1]++;
        }
      }

      for (int j = 256; --j >= 0;) {
        ftab[(j << 8) + ss] |= SET_MASK;
      }

      // Step 3:
      /*
       * The ss big bucket is now done. Record this fact, and update the quadrant descriptors.
       * Remember to update quadrants in the overshoot area too, if necessary. The "if (i < 255)"
       * test merely skips this updating for the last bucket processed, since updating for the last
       * bucket is pointless.
       */
      bigDone[ss] = true;

      if (i < 255) {
        final int bbStart = ftab[ss << 8] & CLEAR_MASK;
        final int bbSize = (ftab[(ss + 1) << 8] & CLEAR_MASK) - bbStart;
        int shifts = 0;

        while ((bbSize >> shifts) > 65534) {
          shifts++;
        }

        for (int j = 0; j < bbSize; j++) {
          final int a2update = fmap[bbStart + j];
          final char qVal = (char) (j >> shifts);
          quadrant[a2update] = qVal;
          if (a2update < NUM_OVERSHOOT_BYTES) {
            quadrant[a2update + lastShadow + 1] = qVal;
          }
        }
      }
    }
    return true;
  }

  // The fallback sort of bzip2 (function "fallbackSort", file "blocksort.c", bzip2 1.0.6), which
  // refines buckets of rotations sorted by their first 1, 2, 4, ... bytes until all are distinct.
  // Its time does not depend on how repetitive the block is. Here the block stays in place, and
  // the equivalence classes have their own array. The bucket boundaries are bits in bhtab.

  private static void setBh(int[] bhtab, int i) {
    bhtab[i >> 5] |= 1 << (i & 31);
  }

  private static void clearBh(int[] bhtab, int i) {
    bhtab[i >> 5] &= ~(1 << (i & 31));
  }

  private static boolean isSetBh(int[] bhtab, int i) {
    return (bhtab[i >> 5] & (1 << (i & 31))) != 0;
  }

  private void fallbackSort(final int nblock) {
    final byte[] block = this.block;
    final int[] fmap = this.fmap;
    if (this.eclass.length < nblock) {
      this.eclass = new int[capacity(nblock, this.blockSize100k * BASE_BLOCK_SIZE)];
    }
    final int[] eclass = this.eclass;
    // Room for a bit per position, the sentinel bits after the block, and a spare word
    final int nBhtab = ((nblock + 64) >> 5) + 2;
    if (this.bhtab.length < nBhtab) {
      this.bhtab = new int[nBhtab];
    }
    final int[] bhtab = this.bhtab;
    final int[] ftab = this.fallbackFtab;

    /*
     * Initial 1-char radix sort to generate initial fmap and initial BH bits.
     */
    for (int i = 0; i < 257; i++) {
      ftab[i] = 0;
    }
    for (int i = 0; i < nblock; i++) {
      ftab[block[i + 1] & 0xff]++;
    }
    for (int i = 1; i < 257; i++) {
      ftab[i] += ftab[i - 1];
    }
    for (int i = 0; i < nblock; i++) {
      final int j = block[i + 1] & 0xff;
      final int k = ftab[j] - 1;
      ftab[j] = k;
      fmap[k] = i;
    }

    Arrays.fill(bhtab, 0, nBhtab, 0);
    for (int i = 0; i < 256; i++) {
      setBh(bhtab, ftab[i]);
    }

    /*
     * Inductively refine the buckets. Kind-of an "exponential radix sort" (!), inspired by the
     * Manber-Myers suffix array construction algorithm.
     */

    /*-- set sentinel bits for block-end detection --*/
    for (int i = 0; i < 32; i++) {
      setBh(bhtab, nblock + 2 * i);
      clearBh(bhtab, nblock + 2 * i + 1);
    }

    /*-- the log(N) loop --*/
    int h = 1;
    while (true) {
      int j = 0;
      for (int i = 0; i < nblock; i++) {
        if (isSetBh(bhtab, i)) {
          j = i;
        }
        int k = fmap[i] - h;
        if (k < 0) {
          k += nblock;
        }
        eclass[k] = j;
      }

      int nNotDone = 0;
      int r = -1;
      while (true) {
        /*-- find the next non-singleton bucket --*/
        int k = r + 1;
        while (isSetBh(bhtab, k) && (k & 0x1f) != 0) {
          k++;
        }
        if (isSetBh(bhtab, k)) {
          while (bhtab[k >> 5] == 0xffffffff) {
            k += 32;
          }
          while (isSetBh(bhtab, k)) {
            k++;
          }
        }
        final int l = k - 1;
        if (l >= nblock) {
          break;
        }
        while (!isSetBh(bhtab, k) && (k & 0x1f) != 0) {
          k++;
        }
        if (!isSetBh(bhtab, k)) {
          while (bhtab[k >> 5] == 0) {
            k += 32;
          }
          while (!isSetBh(bhtab, k)) {
            k++;
          }
        }
        r = k - 1;
        if (r >= nblock) {
          break;
        }

        /*-- now [l, r] bracket current bucket --*/
        if (r > l) {
          nNotDone += (r - l + 1);
          fallbackQSort3(fmap, eclass, l, r);

          /*-- scan bucket and generate header bits-- */
          int cc = -1;
          for (int i = l; i <= r; i++) {
            final int cc1 = eclass[fmap[i]];
            if (cc != cc1) {
              setBh(bhtab, i);
              cc = cc1;
            }
          }
        }
      }

      h *= 2;
      if (h > nblock || nNotDone == 0) {
        break;
      }
    }
  }

  private void fallbackQSort3(final int[] fmap, final int[] eclass, final int loSt,
    final int hiSt) {
    final int[] stackLo = this.fallbackStackLo;
    final int[] stackHi = this.fallbackStackHi;
    int r = 0;
    int sp = 0;
    stackLo[sp] = loSt;
    stackHi[sp] = hiSt;
    sp++;

    while (sp > 0) {
      sp--;
      final int lo = stackLo[sp];
      final int hi = stackHi[sp];
      if (hi - lo < FALLBACK_QSORT_SMALL_THRESH) {
        fallbackSimpleSort(fmap, eclass, lo, hi);
        continue;
      }

      /*
       * Random partitioning. Median of 3 sometimes fails to avoid bad cases. Median of 9 seems to
       * help but looks rather expensive. This too seems to work but is cheaper. Guidance for the
       * magic constants 7621 and 32768 is taken from Sedgewick's algorithms book, chapter 35.
       */
      r = ((r * 7621) + 1) % 32768;
      final int r3 = r % 3;
      final int med;
      if (r3 == 0) {
        med = eclass[fmap[lo]];
      } else if (r3 == 1) {
        med = eclass[fmap[(lo + hi) >>> 1]];
      } else {
        med = eclass[fmap[hi]];
      }

      int unLo = lo;
      int ltLo = lo;
      int unHi = hi;
      int gtHi = hi;

      while (true) {
        while (unLo <= unHi) {
          final int n = eclass[fmap[unLo]] - med;
          if (n == 0) {
            final int t = fmap[unLo];
            fmap[unLo] = fmap[ltLo];
            fmap[ltLo] = t;
            ltLo++;
            unLo++;
            continue;
          }
          if (n > 0) {
            break;
          }
          unLo++;
        }
        while (unLo <= unHi) {
          final int n = eclass[fmap[unHi]] - med;
          if (n == 0) {
            final int t = fmap[unHi];
            fmap[unHi] = fmap[gtHi];
            fmap[gtHi] = t;
            gtHi--;
            unHi--;
            continue;
          }
          if (n < 0) {
            break;
          }
          unHi--;
        }
        if (unLo > unHi) {
          break;
        }
        final int t = fmap[unLo];
        fmap[unLo] = fmap[unHi];
        fmap[unHi] = t;
        unLo++;
        unHi--;
      }

      if (gtHi < ltLo) {
        continue;
      }

      int n = Math.min(ltLo - lo, unLo - ltLo);
      vswap(fmap, lo, unLo - n, n);
      int m = Math.min(hi - gtHi, gtHi - unHi);
      vswap(fmap, unLo, hi - m + 1, m);

      n = lo + unLo - ltLo - 1;
      m = hi - (gtHi - unHi) + 1;

      // Sort the smaller part first, which bounds the stack depth
      if (n - lo > hi - m) {
        stackLo[sp] = lo;
        stackHi[sp] = n;
        sp++;
        stackLo[sp] = m;
        stackHi[sp] = hi;
        sp++;
      } else {
        stackLo[sp] = m;
        stackHi[sp] = hi;
        sp++;
        stackLo[sp] = lo;
        stackHi[sp] = n;
        sp++;
      }
    }
  }

  private static void fallbackSimpleSort(final int[] fmap, final int[] eclass, final int lo,
    final int hi) {
    if (lo == hi) {
      return;
    }

    if (hi - lo > 3) {
      for (int i = hi - 4; i >= lo; i--) {
        final int tmp = fmap[i];
        final int ecTmp = eclass[tmp];
        int j = i + 4;
        for (; j <= hi && ecTmp > eclass[fmap[j]]; j += 4) {
          fmap[j - 4] = fmap[j];
        }
        fmap[j - 4] = tmp;
      }
    }

    for (int i = hi - 1; i >= lo; i--) {
      final int tmp = fmap[i];
      final int ecTmp = eclass[tmp];
      int j = i + 1;
      for (; j <= hi && ecTmp > eclass[fmap[j]]; j++) {
        fmap[j - 1] = fmap[j];
      }
      fmap[j - 1] = tmp;
    }
  }

  private void generateMTFValues() {
    final int lastShadow = this.last;
    final boolean[] inUse = this.inUse;
    final byte[] block = this.block;
    final int[] fmap = this.fmap;
    final char[] sfmap = this.sfmap;
    final int[] mtfFreq = this.mtfFreq;
    final byte[] unseqToSeq = this.unseqToSeq;
    final byte[] yy = this.generateMTFValuesYy;

    // make maps
    int nInUseShadow = 0;
    for (int i = 0; i < 256; i++) {
      if (inUse[i]) {
        unseqToSeq[i] = (byte) nInUseShadow;
        nInUseShadow++;
      }
    }
    this.nInUse = nInUseShadow;

    final int eob = nInUseShadow + 1;

    for (int i = eob; i >= 0; i--) {
      mtfFreq[i] = 0;
    }

    for (int i = nInUseShadow; --i >= 0;) {
      yy[i] = (byte) i;
    }

    int wr = 0;
    int zPend = 0;

    for (int i = 0; i <= lastShadow; i++) {
      final byte llI = unseqToSeq[block[fmap[i]] & 0xff];
      byte tmp = yy[0];
      int j = 0;

      while (llI != tmp) {
        j++;
        byte tmp2 = tmp;
        tmp = yy[j];
        yy[j] = tmp2;
      }
      yy[0] = tmp;

      if (j == 0) {
        zPend++;
      } else {
        if (zPend > 0) {
          zPend--;
          while (true) {
            if ((zPend & 1) == 0) {
              sfmap[wr] = RUN_A;
              wr++;
              mtfFreq[RUN_A]++;
            } else {
              sfmap[wr] = RUN_B;
              wr++;
              mtfFreq[RUN_B]++;
            }

            if (zPend >= 2) {
              zPend = (zPend - 2) >> 1;
            } else {
              break;
            }
          }
          zPend = 0;
        }
        sfmap[wr] = (char) (j + 1);
        wr++;
        mtfFreq[j + 1]++;
      }
    }

    if (zPend > 0) {
      zPend--;
      while (true) {
        if ((zPend & 1) == 0) {
          sfmap[wr] = RUN_A;
          wr++;
          mtfFreq[RUN_A]++;
        } else {
          sfmap[wr] = RUN_B;
          wr++;
          mtfFreq[RUN_B]++;
        }

        if (zPend >= 2) {
          zPend = (zPend - 2) >> 1;
        } else {
          break;
        }
      }
    }

    sfmap[wr] = (char) eob;
    mtfFreq[eob]++;
    this.nMTF = wr + 1;
  }
}
