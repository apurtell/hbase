/* Copyright 2015 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT

   Adapted for Apache HBase from the Brotli C encoder at
   https://github.com/google/brotli commit 028fb5a23661f123017c060daa546b55cf4bde29 (v1.2.0),
   files c/enc/metablock.c and c/enc/metablock_inc.h.
*/

package org.apache.hadoop.hbase.io.compress.pure.lib.brotli;

import java.util.Arrays;
import org.apache.yetus.audience.InterfaceAudience;

/**
 * Builds the block splits and histograms of a meta-block with greedy block splitters, one per block
 * category, and literal histograms per static context where context modeling is used.
 */
@InterfaceAudience.Private
final class MetaBlockGreedy {

  private static final int MAX_NUMBER_OF_BLOCK_TYPES = 256;
  static final int MAX_STATIC_CONTEXTS = 13;

  /**
   * Greedy block splitter for one block category (literal, command or distance), gathering
   * histograms for each of a number of context buckets (one where contexts are not used).
   */
  private static final class BlockSplitter {
    /** Alphabet size of particular block category. */
    int alphabetSize;
    int numContexts;
    int maxBlockTypes;
    /** We collect at least this many symbols for each block. */
    int minBlockSize;
    /**
     * We merge histograms A and B if entropy(A+B) < entropy(A) + entropy(B) + splitThreshold, where
     * A is the current histogram and B is the histogram of the last or the second last block type.
     */
    double splitThreshold;
    int numBlocks;
    MetaBlockSplit.BlockSplit split;
    /** Histograms, alphabetSize entries each. */
    int[] histograms;
    /** Number of histograms allocated, then the number used. */
    int histogramsSize;
    /**
     * The number of symbols that we want to collect before deciding on whether or not to merge the
     * block with a previous one or emit a new block.
     */
    int targetBlockSize;
    /** The number of symbols in the current histogram. */
    int blockSize;
    /** Index of the current histogram. */
    int currHistogramIx;
    /** Index of the histograms of the previous two block types. */
    final int[] lastHistogramIx = new int[2];
    /** Entropy of the previous two block types. */
    final double[] lastEntropy = new double[2 * MAX_STATIC_CONTEXTS];
    /** The number of times we merged the current block with the last one. */
    int mergeLastCount;
    // Scratch.
    int[] combinedHisto = new int[0];
    final double[] entropy = new double[MAX_STATIC_CONTEXTS];
    final double[] combinedEntropy = new double[2 * MAX_STATIC_CONTEXTS];

    void init(int alphabetSize, int numContexts, int minBlockSize, double splitThreshold,
      int numSymbols, MetaBlockSplit.BlockSplit split, int[] histograms) {
      int maxNumBlocks = numSymbols / minBlockSize + 1;
      this.alphabetSize = alphabetSize;
      this.numContexts = numContexts;
      this.maxBlockTypes = MAX_NUMBER_OF_BLOCK_TYPES / numContexts;
      this.minBlockSize = minBlockSize;
      this.splitThreshold = splitThreshold;
      this.numBlocks = 0;
      this.split = split;
      this.targetBlockSize = minBlockSize;
      this.blockSize = 0;
      this.currHistogramIx = 0;
      this.mergeLastCount = 0;
      // We have to allocate one more histogram than the maximum number of block types for the
      // current histogram when the meta-block is too big.
      int maxNumTypes = Math.min(maxNumBlocks, maxBlockTypes + 1);
      split.ensureCapacity(maxNumBlocks);
      split.numBlocks = maxNumBlocks;
      split.numTypes = 0;
      histogramsSize = maxNumTypes * numContexts;
      this.histograms = MetaBlockSplit.ensure(histograms, histogramsSize * alphabetSize);
      if (combinedHisto.length < 2 * numContexts * alphabetSize) {
        combinedHisto = new int[2 * numContexts * alphabetSize];
      }
      // Clear only current histogram.
      clearHistograms(0, numContexts);
      lastHistogramIx[0] = 0;
      lastHistogramIx[1] = 0;
    }

    private void clearHistograms(int first, int count) {
      Arrays.fill(histograms, first * alphabetSize, (first + count) * alphabetSize, 0);
    }

    /**
     * Does either of three things: (1) emits the current block with a new block type; (2) emits the
     * current block with the type of the second last block; (3) merges the current block with the
     * last block.
     */
    void finishBlock(boolean isFinal) {
      final int nc = numContexts;
      final int as = alphabetSize;
      if (blockSize < minBlockSize) {
        blockSize = minBlockSize;
      }
      if (numBlocks == 0) {
        // Create first block.
        split.lengths[0] = blockSize;
        split.types[0] = 0;
        for (int i = 0; i < nc; ++i) {
          lastEntropy[i] = FastLog.bitsEntropy(histograms, i * as, as);
          lastEntropy[nc + i] = lastEntropy[i];
        }
        ++numBlocks;
        ++split.numTypes;
        currHistogramIx += nc;
        if (currHistogramIx < histogramsSize) {
          clearHistograms(currHistogramIx, nc);
        }
        blockSize = 0;
      } else if (blockSize > 0) {
        // Try merging the set of histograms for the current block type with the respective set
        // of histograms for the last and second last block types. Decide over the split based on
        // the total reduction of entropy across all contexts.
        double diff0 = 0.0;
        double diff1 = 0.0;
        for (int i = 0; i < nc; ++i) {
          final int currHistoIx = currHistogramIx + i;
          entropy[i] = FastLog.bitsEntropy(histograms, currHistoIx * as, as);
          for (int j = 0; j < 2; ++j) {
            final int jx = j * nc + i;
            final int lastIx = lastHistogramIx[j] + i;
            final int c = jx * as;
            final int h = currHistoIx * as;
            final int l = lastIx * as;
            for (int k = 0; k < as; ++k) {
              combinedHisto[c + k] = histograms[h + k] + histograms[l + k];
            }
            combinedEntropy[jx] = FastLog.bitsEntropy(combinedHisto, c, as);
            double d = combinedEntropy[jx] - entropy[i] - lastEntropy[jx];
            if (j == 0) {
              diff0 += d;
            } else {
              diff1 += d;
            }
          }
        }
        if (split.numTypes < maxBlockTypes && diff0 > splitThreshold && diff1 > splitThreshold) {
          // Create new block.
          split.lengths[numBlocks] = blockSize;
          split.types[numBlocks] = (byte) split.numTypes;
          lastHistogramIx[1] = lastHistogramIx[0];
          lastHistogramIx[0] = split.numTypes * nc;
          for (int i = 0; i < nc; ++i) {
            lastEntropy[nc + i] = lastEntropy[i];
            lastEntropy[i] = entropy[i];
          }
          ++numBlocks;
          ++split.numTypes;
          currHistogramIx += nc;
          if (currHistogramIx < histogramsSize) {
            clearHistograms(currHistogramIx, nc);
          }
          blockSize = 0;
          mergeLastCount = 0;
          targetBlockSize = minBlockSize;
        } else if (diff1 < diff0 - 20.0) {
          // Combine this block with second last block.
          split.lengths[numBlocks] = blockSize;
          split.types[numBlocks] = split.types[numBlocks - 2];
          int t = lastHistogramIx[0];
          lastHistogramIx[0] = lastHistogramIx[1];
          lastHistogramIx[1] = t;
          for (int i = 0; i < nc; ++i) {
            System.arraycopy(combinedHisto, (nc + i) * as, histograms,
              (lastHistogramIx[0] + i) * as, as);
            lastEntropy[nc + i] = lastEntropy[i];
            lastEntropy[i] = combinedEntropy[nc + i];
            clearHistograms(currHistogramIx + i, 1);
          }
          ++numBlocks;
          blockSize = 0;
          mergeLastCount = 0;
          targetBlockSize = minBlockSize;
        } else {
          // Combine this block with last block.
          split.lengths[numBlocks - 1] += blockSize;
          for (int i = 0; i < nc; ++i) {
            System.arraycopy(combinedHisto, i * as, histograms, (lastHistogramIx[0] + i) * as, as);
            lastEntropy[i] = combinedEntropy[i];
            if (split.numTypes == 1) {
              lastEntropy[nc + i] = lastEntropy[i];
            }
            clearHistograms(currHistogramIx + i, 1);
          }
          blockSize = 0;
          if (++mergeLastCount > 1) {
            targetBlockSize += minBlockSize;
          }
        }
      }
      if (isFinal) {
        histogramsSize = split.numTypes * nc;
        split.numBlocks = numBlocks;
      }
    }

    /**
     * Adds the next symbol to the current block type and context. When the current block reaches
     * the target size, decides on merging the block.
     */
    void addSymbol(int symbol, int context) {
      ++histograms[(currHistogramIx + context) * alphabetSize + symbol];
      ++blockSize;
      if (blockSize == targetBlockSize) {
        finishBlock(false);
      }
    }
  }

  private final BlockSplitter litBlocks = new BlockSplitter();
  private final BlockSplitter cmdBlocks = new BlockSplitter();
  private final BlockSplitter distBlocks = new BlockSplitter();

  /**
   * Builds the meta-block split of the given commands into {@code mb}. With more than one context,
   * {@code staticContextMap} maps the 64 literal contexts to {@code numContexts} buckets.
   */
  void build(byte[] ringbuffer, int pos, int mask, int prevByte, int prevByte2, int[] contextLut,
    int lutOffset, int numContexts, int[] staticContextMap, int[] commands, int nCommands,
    MetaBlockSplit mb) {
    int numLiterals = 0;
    for (int i = 0; i < nCommands; ++i) {
      numLiterals += Commands.insertLen(commands, i);
    }
    litBlocks.init(MetaBlockSplit.NUM_LITERAL_SYMBOLS, numContexts, 512, 400.0, numLiterals,
      mb.literalSplit, mb.literalHistograms);
    cmdBlocks.init(MetaBlockSplit.NUM_COMMAND_SYMBOLS, 1, 1024, 500.0, nCommands, mb.commandSplit,
      mb.commandHistograms);
    distBlocks.init(MetaBlockSplit.NUM_DISTANCE_SYMBOLS, 1, 512, 100.0, nCommands, mb.distanceSplit,
      mb.distanceHistograms);
    for (int i = 0; i < nCommands; ++i) {
      final int cmdPrefix = Commands.cmdPrefix(commands, i);
      cmdBlocks.addSymbol(cmdPrefix, 0);
      for (int j = Commands.insertLen(commands, i); j != 0; --j) {
        final int literal = ringbuffer[pos & mask] & 0xFF;
        if (numContexts == 1) {
          litBlocks.addSymbol(literal, 0);
        } else {
          int context = contextLut[lutOffset + prevByte] | contextLut[lutOffset + 256 + prevByte2];
          litBlocks.addSymbol(literal, staticContextMap[context]);
        }
        prevByte2 = prevByte;
        prevByte = literal;
        ++pos;
      }
      final int copyLen = Commands.copyLen(commands, i);
      pos += copyLen;
      if (copyLen != 0) {
        prevByte2 = ringbuffer[(pos - 2) & mask] & 0xFF;
        prevByte = ringbuffer[(pos - 1) & mask] & 0xFF;
        if (cmdPrefix >= 128) {
          distBlocks.addSymbol(Commands.distPrefix(commands, i) & 0x3FF, 0);
        }
      }
    }
    litBlocks.finishBlock(true);
    cmdBlocks.finishBlock(true);
    distBlocks.finishBlock(true);
    mb.literalHistograms = litBlocks.histograms;
    mb.literalHistogramsSize = litBlocks.histogramsSize;
    mb.commandHistograms = cmdBlocks.histograms;
    mb.commandHistogramsSize = cmdBlocks.histogramsSize;
    mb.distanceHistograms = distBlocks.histograms;
    mb.distanceHistogramsSize = distBlocks.histogramsSize;
    if (numContexts > 1) {
      mapStaticContexts(numContexts, staticContextMap, mb);
    }
  }

  private static void mapStaticContexts(int numContexts, int[] staticContextMap,
    MetaBlockSplit mb) {
    final int contextBits = BitStream.LITERAL_CONTEXT_BITS;
    mb.literalContextMapSize = mb.literalSplit.numTypes << contextBits;
    mb.literalContextMap = MetaBlockSplit.ensure(mb.literalContextMap, mb.literalContextMapSize);
    for (int i = 0; i < mb.literalSplit.numTypes; ++i) {
      int offset = i * numContexts;
      for (int j = 0; j < (1 << contextBits); ++j) {
        mb.literalContextMap[(i << contextBits) + j] = offset + staticContextMap[j];
      }
    }
  }
}
