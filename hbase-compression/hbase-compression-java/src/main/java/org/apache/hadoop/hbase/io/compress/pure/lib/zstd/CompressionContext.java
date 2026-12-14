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
package org.apache.hadoop.hbase.io.compress.pure.lib.zstd;

import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.MAX_BLOCK_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.checkArgument;

import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
class CompressionContext {
  CompressionParameters parameters;
  final RepeatedOffsets offsets = new RepeatedOffsets();
  final BlockCompressionState blockCompressionState;
  SequenceStore sequenceStore;

  final SequenceEncodingContext sequenceEncodingContext = new SequenceEncodingContext();

  final HuffmanCompressionContext huffmanContext = new HuffmanCompressionContext();

  public CompressionContext(CompressionParameters parameters, long baseAddress, int inputSize) {
    this.parameters = parameters;

    int blockSize = blockSize(parameters, inputSize);
    sequenceStore = new SequenceStore(blockSize, maxSequences(parameters, blockSize));

    blockCompressionState = new BlockCompressionState(parameters, baseAddress);
  }

  private static int blockSize(CompressionParameters parameters, int inputSize) {
    int windowSize = Math.max(1, Math.min(parameters.getWindowSize(), inputSize));
    return Math.min(MAX_BLOCK_SIZE, windowSize);
  }

  private static int maxSequences(CompressionParameters parameters, int blockSize) {
    int divider = (parameters.getSearchLength() == 3) ? 3 : 4;
    return blockSize / divider;
  }

  /**
   * Prepares this context, used before for other frames, to compress a frame of inputSize bytes at
   * inputAddress with the given parameters, with the same result as a new context. Tables and
   * buffers are kept, and grown when the parameters or the input need larger ones.
   */
  public void resetForFrame(CompressionParameters parameters, long inputAddress, int inputSize) {
    this.parameters = parameters;
    offsets.reset();
    huffmanContext.reset();
    int blockSize = blockSize(parameters, inputSize);
    int maxSequences = maxSequences(parameters, blockSize);
    if (
      sequenceStore.literalsBuffer.length < blockSize || sequenceStore.offsets.length < maxSequences
    ) {
      sequenceStore = new SequenceStore(Math.max(blockSize, sequenceStore.literalsBuffer.length),
        Math.max(maxSequences, sequenceStore.offsets.length));
    }
    blockCompressionState.resetForFrame(parameters, inputAddress, inputSize);
  }

  /**
   * Prepares this context to compress the next chunk of a frame, of inputSize bytes at
   * inputAddress, with the parameters of the frame: matches are found within the chunk, while the
   * repeat offsets and entropy tables of the previous chunk are kept.
   */
  public void resetForChunk(CompressionParameters parameters, long inputAddress, int inputSize) {
    if (parameters != this.parameters) {
      throw new IllegalArgumentException("A frame is compressed with the same parameters");
    }
    int blockSize = blockSize(parameters, inputSize);
    int maxSequences = maxSequences(parameters, blockSize);
    if (
      sequenceStore.literalsBuffer.length < blockSize || sequenceStore.offsets.length < maxSequences
    ) {
      sequenceStore = new SequenceStore(Math.max(blockSize, sequenceStore.literalsBuffer.length),
        Math.max(maxSequences, sequenceStore.offsets.length));
    }
    blockCompressionState.resetForFrame(parameters, inputAddress, inputSize);
  }

  public void slideWindow(int slideWindowSize) {
    checkArgument(slideWindowSize > 0, "slideWindowSize must be positive");
    blockCompressionState.slideWindow(slideWindowSize);
  }

  public void commit() {
    offsets.commit();
    huffmanContext.saveChanges();
  }
}
