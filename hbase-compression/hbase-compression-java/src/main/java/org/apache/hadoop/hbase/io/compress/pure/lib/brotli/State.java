/* Copyright 2015 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli Java decoder at
   https://github.com/google/brotli commit 717514a67b3f8abf53365d4471a102a60fff8ef5.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
final class State {
  byte[] ringBuffer;
  byte[] contextModes;
  byte[] contextMap;
  byte[] distContextMap;
  byte[] distExtraBits;
  byte[] output;
  byte[] byteBuffer; // BitReader

  short[] shortBuffer; // BitReader

  int[] intBuffer; // BitReader
  int[] rings;
  int[] blockTrees;
  int[] literalTreeGroup;
  int[] commandTreeGroup;
  int[] distanceTreeGroup;
  int[] distOffset;

  long accumulator64; // BitReader: pre-fetched bits.

  int runningState; // Default value is 0 == Decode.UNINITIALIZED
  int nextRunningState;
  int accumulator32; // BitReader: pre-fetched bits.
  int bitOffset; // BitReader: bit-reading position in accumulator.
  int halfOffset; // BitReader: offset of next item in intBuffer/shortBuffer.
  int tailBytes; // BitReader: number of bytes in unfinished half.
  int endOfStreamReached; // BitReader: input stream is finished.
  int metaBlockLength;
  int inputEnd;
  int isUncompressed;
  int isMetadata;
  int literalBlockLength;
  int numLiteralBlockTypes;
  int commandBlockLength;
  int numCommandBlockTypes;
  int distanceBlockLength;
  int numDistanceBlockTypes;
  int pos;
  int maxDistance;
  int distRbIdx;
  int trivialLiteralContext;
  int literalTreeIdx;
  int commandTreeIdx;
  int j;
  int insertLength;
  int contextMapSlice;
  int distContextMapSlice;
  int contextLookupOffset1;
  int contextLookupOffset2;
  int distanceCode;
  int numDirectDistanceCodes;
  int distancePostfixBits;
  int distance;
  int copyLength;
  int maxBackwardDistance;
  int maxRingBufferSize;
  int ringBufferSize;
  int expectedTotalSize;
  int outputOffset;
  int outputLength;
  int outputUsed;
  int ringBufferBytesWritten;
  int ringBufferBytesReady;

  /** The input: the bit reader reads the stream from input[inputPos, inputLimit). */
  byte[] input;
  int inputPos;
  int inputLimit;

  /** The most the stream may decompress to; the meta-block lengths it declares are checked. */
  long outputLimit;
  /** The sum of the lengths of the meta-blocks read so far, metadata excluded. */
  long declaredOutput;

  // Scratch space for building Huffman tables, kept for the life of the state. The largest
  // alphabet is that of the insert and copy length codes, 704 symbols.
  /** Code lengths of the alphabet being read. */
  final int[] codeLengths = new int[704];
  /** Code lengths of the code length code, 18 symbols. */
  final int[] codeLengthCodeLengths = new int[18];
  /** The symbols of a simple prefix code. */
  final int[] symbols = new int[4];
  /** Huffman table building: symbols sorted by code length. */
  final int[] huffmanSorted = new int[704];
  /** Huffman table building: number of codes of each length. */
  final int[] huffmanCount = new int[16];
  /** Huffman table building: offsets in the sorted symbols of each length. */
  final int[] huffmanOffset = new int[16];
  /** The table of the code length code: 32 entries and its offset. */
  final int[] codeLengthTable = new int[32 + 1];
  /** The table of a context map code: the largest such table, 662 entries, and its offset. */
  final int[] contextMapTable = new int[662 + 1];
  /** The move-to-front list of the inverse transform of a context map. */
  final int[] mtf = new int[256];

  /** A window larger than this, with its slack, is released when the next stream starts. */
  private static final int MAX_KEPT_RING_BUFFER = (1 << 20) + Decode.MAX_TRANSFORMED_WORD_LENGTH;
  /** A Huffman tree group larger than this, in ints, is released when the next stream starts. */
  private static final int MAX_KEPT_TREE_GROUP = 1 << 16;

  State() {
    this.ringBuffer = new byte[0];
    this.rings = new int[10];
    this.rings[0] = 16;
    this.rings[1] = 15;
    this.rings[2] = 11;
    this.rings[3] = 4;
  }

  /**
   * Prepares the state for a new stream. Every field that describes a stream is set as in a new
   * state; the arrays are kept for reuse, except buffers that grew beyond what typical streams
   * need.
   */
  void reset() {
    if (ringBuffer.length > MAX_KEPT_RING_BUFFER) {
      ringBuffer = new byte[0];
    }
    if (literalTreeGroup != null && literalTreeGroup.length > MAX_KEPT_TREE_GROUP) {
      literalTreeGroup = null;
    }
    if (commandTreeGroup != null && commandTreeGroup.length > MAX_KEPT_TREE_GROUP) {
      commandTreeGroup = null;
    }
    if (distanceTreeGroup != null && distanceTreeGroup.length > MAX_KEPT_TREE_GROUP) {
      distanceTreeGroup = null;
    }
    output = null;
    input = null;
    for (int i = 0; i < rings.length; ++i) {
      rings[i] = 0;
    }
    rings[0] = 16;
    rings[1] = 15;
    rings[2] = 11;
    rings[3] = 4;
    accumulator64 = 0;
    runningState = 0;
    nextRunningState = 0;
    accumulator32 = 0;
    bitOffset = 0;
    halfOffset = 0;
    tailBytes = 0;
    endOfStreamReached = 0;
    metaBlockLength = 0;
    inputEnd = 0;
    isUncompressed = 0;
    isMetadata = 0;
    literalBlockLength = 0;
    numLiteralBlockTypes = 0;
    commandBlockLength = 0;
    numCommandBlockTypes = 0;
    distanceBlockLength = 0;
    numDistanceBlockTypes = 0;
    pos = 0;
    maxDistance = 0;
    distRbIdx = 0;
    trivialLiteralContext = 0;
    literalTreeIdx = 0;
    commandTreeIdx = 0;
    j = 0;
    insertLength = 0;
    contextMapSlice = 0;
    distContextMapSlice = 0;
    contextLookupOffset1 = 0;
    contextLookupOffset2 = 0;
    distanceCode = 0;
    numDirectDistanceCodes = 0;
    distancePostfixBits = 0;
    distance = 0;
    copyLength = 0;
    maxBackwardDistance = 0;
    maxRingBufferSize = 0;
    ringBufferSize = 0;
    expectedTotalSize = 0;
    outputOffset = 0;
    outputLength = 0;
    outputUsed = 0;
    ringBufferBytesWritten = 0;
    ringBufferBytesReady = 0;
    inputPos = 0;
    inputLimit = 0;
    outputLimit = 0;
    declaredOutput = 0;
  }
}
