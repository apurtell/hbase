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

import static java.lang.Math.max;
import static java.lang.Math.min;
import static java.lang.Math.toIntExact;
import static java.lang.String.format;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.COMPRESSED_BLOCK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.RAW_BLOCK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.RLE_BLOCK;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_BLOCK_HEADER;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Constants.SIZE_OF_INT;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.checkArgument;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.checkState;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.fail;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.Util.verify;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameDecompressor.SKIPPABLE_FRAME_HEADER_SIZE;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameDecompressor.decodeRawBlock;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameDecompressor.decodeRleBlock;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameDecompressor.isSkippableMagic;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameDecompressor.readFrameHeader;
import static org.apache.hadoop.hbase.io.compress.pure.lib.zstd.ZstdFrameDecompressor.verifyMagic;

import org.apache.hadoop.hbase.io.compress.pure.lib.ByteAccess;
import org.apache.hadoop.hbase.io.compress.pure.lib.MalformedInputException;
import org.apache.hadoop.hbase.io.compress.pure.lib.MemoryAccess;
import org.apache.yetus.audience.InterfaceAudience;

@InterfaceAudience.Private
public class ZstdIncrementalFrameDecompressor {
  /** The memory access of the selected tier, held here so that its accessors inline. */
  private static final MemoryAccess MEM = ByteAccess.memoryAccess();

  private enum State {
    INITIAL,
    READ_FRAME_MAGIC,
    SKIP_FRAME,
    READ_FRAME_HEADER,
    READ_BLOCK_HEADER,
    READ_BLOCK,
    READ_BLOCK_CHECKSUM,
    FLUSH_OUTPUT
  }

  private final ZstdFrameDecompressor frameDecompressor = new ZstdFrameDecompressor();

  private State state = State.INITIAL;
  private FrameHeader frameHeader;
  private int blockHeader = -1;

  private int inputConsumed;
  private int outputBufferUsed;

  private int inputRequired;
  private int requestedOutputSize;

  // current window buffer
  private byte[] windowBase = new byte[0];
  private long windowAddress = 0;
  private long windowLimit = 0;
  private long windowPosition = 0;
  // the data the current frame has decoded to so far
  private long frameOutput;

  private XxHash64 partialHash;

  // what remains to be skipped of the current skippable frame
  private long skipRemaining;

  // the bytes of window data copied so far, within the window buffer or into a larger one
  private long windowBytesMoved;

  /**
   * Prepares for a new stream, keeping working memory: the window buffer, if it is no larger than
   * the given size, and the tables of the frame decoder.
   */
  public void resetStream(int maxRetainedWindowBuffer) {
    state = State.INITIAL;
    frameHeader = null;
    blockHeader = -1;
    inputConsumed = 0;
    outputBufferUsed = 0;
    inputRequired = 0;
    requestedOutputSize = 0;
    partialHash = null;
    skipRemaining = 0;
    reset();
    if (windowBase.length > maxRetainedWindowBuffer) {
      windowBase = new byte[0];
      windowLimit = 0;
    }
  }

  /** The size of the window buffer, in bytes. */
  int windowBufferCapacity() {
    return windowBase.length;
  }

  /** The bytes of window data copied within or between window buffers, which tests count. */
  long windowBytesMoved() {
    return windowBytesMoved;
  }

  public boolean isAtStoppingPoint() {
    return state == State.READ_FRAME_MAGIC;
  }

  public int getInputConsumed() {
    return inputConsumed;
  }

  public int getOutputBufferUsed() {
    return outputBufferUsed;
  }

  public int getInputRequired() {
    return inputRequired;
  }

  public int getRequestedOutputSize() {
    return requestedOutputSize;
  }

  @SuppressWarnings("checkstyle:MethodLength")
  public void partialDecompress(final Object inputBase, final long inputAddress,
    final long inputLimit, final byte[] outputArray, final int outputOffset,
    final int outputLimit) {
    if (inputRequired > inputLimit - inputAddress) {
      throw new IllegalArgumentException(
        format("Required %s input bytes, but only %s input bytes were supplied", inputRequired,
          inputLimit - inputAddress));
    }
    if (requestedOutputSize > 0 && outputOffset >= outputLimit) {
      throw new IllegalArgumentException("Not enough space in output buffer to output");
    }

    long input = inputAddress;
    int output = outputOffset;

    while (true) {
      // Flush ready output
      {
        int flushableOutputSize = computeFlushableOutputSize(frameHeader);
        if (flushableOutputSize > 0) {
          int freeOutputSize = outputLimit - output;
          if (freeOutputSize > 0) {
            int copySize = min(freeOutputSize, flushableOutputSize);
            System.arraycopy(windowBase, toIntExact(windowAddress), outputArray, output, copySize);
            if (partialHash != null) {
              partialHash.update(outputArray, output, copySize);
            }
            windowAddress += copySize;
            output += copySize;
            flushableOutputSize -= copySize;
          }
          if (flushableOutputSize > 0) {
            requestOutput(inputAddress, outputOffset, input, output, flushableOutputSize);
            return;
          }
        }
      }
      // verify data was completely flushed
      checkState(computeFlushableOutputSize(frameHeader) == 0, "Expected output to be flushed");

      if (state == State.READ_FRAME_MAGIC || state == State.INITIAL) {
        if (inputLimit - input < 4) {
          inputRequired(inputAddress, outputOffset, input, output, 4);
          return;
        }
        if (isSkippableMagic(MEM.getInt(inputBase, input))) {
          // Skipped, as the reference decoder skips skippable frames
          if (inputLimit - input < SKIPPABLE_FRAME_HEADER_SIZE) {
            inputRequired(inputAddress, outputOffset, input, output, SKIPPABLE_FRAME_HEADER_SIZE);
            return;
          }
          skipRemaining = MEM.getInt(inputBase, input + SIZE_OF_INT) & 0xFFFF_FFFFL;
          input += SKIPPABLE_FRAME_HEADER_SIZE;
          state = State.SKIP_FRAME;
        } else {
          input += verifyMagic(inputBase, input, inputLimit);
          state = State.READ_FRAME_HEADER;
        }
      }

      if (state == State.SKIP_FRAME) {
        long skip = min(skipRemaining, inputLimit - input);
        input += skip;
        skipRemaining -= skip;
        if (skipRemaining > 0) {
          inputRequired(inputAddress, outputOffset, input, output, 1);
          return;
        }
        state = State.READ_FRAME_MAGIC;
        continue;
      }

      if (state == State.READ_FRAME_HEADER) {
        if (inputLimit - input < 1) {
          inputRequired(inputAddress, outputOffset, input, output, 1);
          return;
        }
        int frameHeaderSize = determineFrameHeaderSize(inputBase, input, inputLimit);
        if (inputLimit - input < frameHeaderSize) {
          inputRequired(inputAddress, outputOffset, input, output, frameHeaderSize);
          return;
        }
        frameHeader = readFrameHeader(inputBase, input, inputLimit);
        verify(frameHeaderSize == frameHeader.headerSize, input, "Unexpected frame header size");
        input += frameHeaderSize;
        state = State.READ_BLOCK_HEADER;

        reset();
        if (frameHeader.hasChecksum) {
          partialHash = new XxHash64();
        }
      } else {
        verify(frameHeader != null, input, "Frame header is not set");
      }

      if (state == State.READ_BLOCK_HEADER) {
        long inputBufferSize = inputLimit - input;
        if (inputBufferSize < SIZE_OF_BLOCK_HEADER) {
          inputRequired(inputAddress, outputOffset, input, output, SIZE_OF_BLOCK_HEADER);
          return;
        }
        if (inputBufferSize >= SIZE_OF_INT) {
          blockHeader = MEM.getInt(inputBase, input) & 0xFF_FFFF;
        } else {
          // Only the three bytes of the header may be read: the input may end after them
          blockHeader =
            MEM.getByte(inputBase, input) & 0xFF | (MEM.getByte(inputBase, input + 1) & 0xFF) << 8
              | (MEM.getByte(inputBase, input + 2) & 0xFF) << 16;
        }
        input += SIZE_OF_BLOCK_HEADER;
        state = State.READ_BLOCK;
      } else {
        verify(blockHeader != -1, input, "Block header is not set");
      }

      boolean lastBlock = (blockHeader & 1) != 0;
      if (state == State.READ_BLOCK) {
        int blockType = (blockHeader >>> 1) & 0b11;
        int blockSize = (blockHeader >>> 3) & 0x1F_FFFF; // 21 bits
        // Checked before the size is used for anything, input buffering included: the block size
        // of every block type, and the decoded size of an RLE block
        final int blockSizeMax = frameHeader.blockSizeMax();
        verify(blockSize <= blockSizeMax, input, "Block size too large");
        // What the block can decode to: its size, for raw and RLE blocks, which must be within the
        // frame's declared content size; for compressed blocks the largest block size, or what
        // remains of the declared content size, if less
        final long remaining =
          frameHeader.contentSize >= 0 ? frameHeader.contentSize - frameOutput : Long.MAX_VALUE;
        final int blockOutput;
        if (blockType == COMPRESSED_BLOCK) {
          blockOutput = (int) min(blockSizeMax, remaining);
        } else {
          verify(blockSize <= remaining, input, "Frame data exceeds its declared content size");
          blockOutput = blockSize;
        }

        int decodedSize;
        switch (blockType) {
          case RAW_BLOCK: {
            if (inputLimit - input < blockSize) {
              inputRequired(inputAddress, outputOffset, input, output, blockSize);
              return;
            }
            prepareWindowBuffer(blockOutput, input);
            decodedSize =
              decodeRawBlock(inputBase, input, blockSize, windowBase, windowPosition, windowLimit);
            input += blockSize;
            break;
          }
          case RLE_BLOCK: {
            if (inputLimit - input < 1) {
              inputRequired(inputAddress, outputOffset, input, output, 1);
              return;
            }
            prepareWindowBuffer(blockOutput, input);
            decodedSize =
              decodeRleBlock(blockSize, inputBase, input, windowBase, windowPosition, windowLimit);
            input += 1;
            break;
          }
          case COMPRESSED_BLOCK: {
            if (inputLimit - input < blockSize) {
              inputRequired(inputAddress, outputOffset, input, output, blockSize);
              return;
            }
            prepareWindowBuffer(blockOutput, input);
            decodedSize = frameDecompressor.decodeCompressedBlock(inputBase, input, blockSize,
              windowBase, windowPosition, windowLimit, windowAddress);
            verify(decodedSize <= blockOutput, input,
              decodedSize > blockSizeMax
                ? "Decoded block size too large"
                : "Frame data exceeds its declared content size");
            input += blockSize;
            break;
          }
          default:
            throw fail(input, "Invalid block type");
        }
        windowPosition += decodedSize;
        frameOutput += decodedSize;
        if (lastBlock) {
          ZstdFrameDecompressor.verifyContentSize(frameHeader, frameOutput, input);
          state = State.READ_BLOCK_CHECKSUM;
        } else {
          state = State.READ_BLOCK_HEADER;
        }
      }

      if (state == State.READ_BLOCK_CHECKSUM) {
        if (frameHeader.hasChecksum) {
          if (inputLimit - input < SIZE_OF_INT) {
            inputRequired(inputAddress, outputOffset, input, output, SIZE_OF_INT);
            return;
          }

          // read checksum
          int checksum = MEM.getInt(inputBase, input);
          input += SIZE_OF_INT;

          checkState(partialHash != null, "Partial hash not set");

          // hash remaining frame data
          int pendingOutputSize = toIntExact(windowPosition - windowAddress);
          partialHash.update(windowBase, toIntExact(windowAddress), pendingOutputSize);

          // verify hash
          long hash = partialHash.hash();
          if (checksum != (int) hash) {
            throw new MalformedInputException(input,
              format("Bad checksum. Expected: %s, actual: %s", Integer.toHexString(checksum),
                Integer.toHexString((int) hash)));
          }
        }
        state = State.READ_FRAME_MAGIC;
        frameHeader = null;
        blockHeader = -1;
      }
    }
  }

  private void reset() {
    frameDecompressor.reset();

    windowAddress = 0;
    windowPosition = 0;
    frameOutput = 0;
  }

  private int computeFlushableOutputSize(FrameHeader frameHeader) {
    return max(0, toIntExact(windowPosition - windowAddress
      - (frameHeader == null ? 0 : frameHeader.computeRequiredOutputBufferLookBackSize())));
  }

  /**
   * Makes room in the window buffer for a block that decodes to at most {@code blockOutput} bytes,
   * which is at most the frame's largest block size and, if the frame declares its content size, at
   * most what remains of it.
   * <p>
   * The buffer holds the window contents, the frame's last {@code lookBack} bytes of output at
   * most, which later blocks may copy from, followed by the block being decoded. All output beyond
   * the window has been flushed to the caller before a block is decoded, so the window contents are
   * all the buffer must keep. When the free space after them is too small for the block, the window
   * contents are copied to the front of the buffer, within it if the space after the contents and
   * the block is then at least the contents, and otherwise into a new buffer of twice the contents
   * and the block, which gives that space.
   * <p>
   * So after every copy of {@code n} bytes of contents for a block of {@code b} bytes, the next
   * copy comes after at least {@code n + b - b'} bytes of output, where {@code b'} is the size of
   * the block that needs it. Over a frame the sizes of the blocks cancel out, and the copies add up
   * to at most the frame's output, one of its largest blocks and one window: at most about a byte
   * copied per byte of output, whatever the window.
   * <p>
   * The buffer never grows beyond its limit, which no valid frame needs to exceed: twice the window
   * and one of the frame's largest blocks, and at most the declared content size, if the frame
   * declares one. The space after the contents and a block of a buffer at its limit is more than
   * the contents, so they are always copied within the buffer, and a buffer of the declared content
   * size has room for all the frame's output, so needs no copy. The window was checked against
   * {@link ZstdFrameDecompressor#MAX_WINDOW_SIZE} when the frame header was read. The buffer grows
   * only with what the frame decodes, to twice the window contents and the block, so a frame that
   * declares a large window and decodes to little gets a small buffer. The arithmetic is in long,
   * with every bound applied before narrowing.
   */
  private void prepareWindowBuffer(int blockOutput, long input) {
    if (windowLimit - windowPosition >= blockOutput) {
      return;
    }
    final long lookBack = frameHeader.computeRequiredOutputBufferLookBackSize();
    final long contents = windowPosition - windowAddress;
    // Output was flushed before the block, down to the window
    checkState(contents <= lookBack, "Expected output to be flushed");
    final long needed = contents + blockOutput;
    long limit = 2 * (lookBack + frameHeader.blockSizeMax());
    if (frameHeader.contentSize >= 0) {
      limit = min(limit, frameHeader.contentSize);
    }
    // Holds for every frame whose header and blocks passed their checks: the window contents are
    // at most the window, the block at most the largest block size, and both together at most the
    // declared content size
    verify(needed <= limit, input, "Frame needs a window buffer beyond its limit");

    if (windowLimit - needed >= contents || windowLimit >= limit) {
      System.arraycopy(windowBase, (int) windowAddress, windowBase, 0, (int) contents);
    } else {
      final int newSize = (int) min(2 * needed, limit);
      final byte[] newBase = new byte[newSize];
      System.arraycopy(windowBase, (int) windowAddress, newBase, 0, (int) contents);
      windowBase = newBase;
      windowLimit = newSize;
    }
    windowBytesMoved += contents;
    windowAddress = 0;
    windowPosition = contents;
  }

  private static int determineFrameHeaderSize(final Object inputBase, final long inputAddress,
    final long inputLimit) {
    verify(inputAddress < inputLimit, inputAddress, "Not enough input bytes");

    int frameHeaderDescriptor = MEM.getByte(inputBase, inputAddress) & 0xFF;
    boolean singleSegment = (frameHeaderDescriptor & 0b100000) != 0;
    int dictionaryDescriptor = frameHeaderDescriptor & 0b11;
    int contentSizeDescriptor = frameHeaderDescriptor >>> 6;

    return 1 + (singleSegment ? 0 : 1)
      + (dictionaryDescriptor == 0 ? 0 : (1 << (dictionaryDescriptor - 1)))
      + (contentSizeDescriptor == 0 ? (singleSegment ? 1 : 0) : (1 << contentSizeDescriptor));
  }

  private void requestOutput(long inputAddress, int outputOffset, long input, int output,
    int requestedOutputSize) {
    updateInputOutputState(inputAddress, outputOffset, input, output);

    checkArgument(requestedOutputSize >= 0, "requestedOutputSize is negative");
    this.requestedOutputSize = requestedOutputSize;

    this.inputRequired = 0;
  }

  private void inputRequired(long inputAddress, int outputOffset, long input, int output,
    int inputRequired) {
    updateInputOutputState(inputAddress, outputOffset, input, output);

    checkState(inputRequired >= 0, "inputRequired is negative");
    this.inputRequired = inputRequired;

    this.requestedOutputSize = 0;
  }

  private void updateInputOutputState(long inputAddress, int outputOffset, long input, int output) {
    inputConsumed = (int) (input - inputAddress);
    checkState(inputConsumed >= 0, "inputConsumed is negative");
    outputBufferUsed = output - outputOffset;
    checkState(outputBufferUsed >= 0, "outputBufferUsed is negative");
  }
}
