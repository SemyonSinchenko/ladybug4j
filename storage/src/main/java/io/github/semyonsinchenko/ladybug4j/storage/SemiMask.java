package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.lang.foreign.MemorySegment;

/**
 * The node-offset semi mask a scan intersects with, mirroring the native {@code SemiMask} contract
 * of {@code src/include/common/mask.h}: the build side masks node offsets, enables the mask, and
 * the scan side checks and intersects.
 *
 * <p>The mask is a plain bitmap over {@code [0, maxOffset]}; offsets above the maximum are never
 * masked, and marking one is rejected. Marking does not count: {@link #enable()} and {@link #union}
 * store the count of masked offsets, and a read after a later mark recounts without storing.
 *
 * <p>Not thread-safe while filled: the build side fills and enables it on one thread, and the
 * scheduler publishes it before any scan worker reads it, matching the native
 * single-masker/single-scanner pipeline contract. Every read method, {@link #getNumMaskedNodes()}
 * included, writes no field, so scan workers may share an enabled mask.
 *
 * <p>The words are governed off-heap scratch, zeroed at allocation and registered in the creator's
 * scope, so no heap array is sized by the table.
 *
 * <p>Lifetime: one execution ({@code EXECUTION_GLOBAL}); the scan borrows it read-only, and the
 * creator closes it once, after every reader is done.
 */
public final class SemiMask implements AutoCloseable {

  private final ScratchBuffers.Allocation allocation;
  private final MemorySegment words;
  private final int wordCount;
  private final long maxOffset;
  private boolean closed;
  private long maskedCount;
  private boolean countCurrent = true;
  private boolean enabled;

  /**
   * A mask over offsets {@code [0, maxOffset]}, its words allocated from {@code governor} in {@code
   * scope}. On failure nothing stays allocated or reserved.
   */
  public static SemiMask create(long maxOffset, MemoryGovernor governor, MemoryScope scope) {
    if (maxOffset < 0) {
      throw new IllegalArgumentException("negative maximum offset: " + maxOffset);
    }
    int words = Math.toIntExact((maxOffset >>> 6) + 1);
    return new SemiMask(
        ScratchBuffers.allocate((long) words * Long.BYTES, governor, scope), words, maxOffset);
  }

  private SemiMask(ScratchBuffers.Allocation allocation, int wordCount, long maxOffset) {
    this.allocation = allocation;
    this.words = allocation.segment();
    this.wordCount = wordCount;
    this.maxOffset = maxOffset;
  }

  // Byte-offset access: getAtIndex adds an element-alignment check C2 did not hoist (23 % of LDBC
  // q08's samples at SF1).
  private long word(int index) {
    return words.get(NativeLayouts.LE_LONG, (long) index << 3);
  }

  private void setWord(int index, long value) {
    words.set(NativeLayouts.LE_LONG, (long) index << 3, value);
  }

  /** The highest maskable offset. */
  public long getMaxOffset() {
    return maxOffset;
  }

  /** Whether the scan side may use the mask. */
  public boolean isEnabled() {
    return enabled;
  }

  /**
   * Arms the mask for scan-side use and stores its count, on the building thread before the mask is
   * published; idempotent.
   */
  public void enable() {
    if (!countCurrent) {
      maskedCount = countMasked();
      countCurrent = true;
    }
    enabled = true;
  }

  /** Marks one offset of {@code [0, maxOffset]}. */
  public void mask(long offset) {
    if (offset < 0 || offset > maxOffset) {
      throw new IndexOutOfBoundsException(
          "offset " + offset + " outside the mask range [0, " + maxOffset + "]");
    }
    int index = (int) (offset >>> 6);
    setWord(index, word(index) | 1L << (offset & 63));
    countCurrent = false;
  }

  /** Marks every offset of {@code [startOffset, endOffset)}. */
  public void maskRange(long startOffset, long endOffsetExclusive) {
    if (startOffset < 0 || endOffsetExclusive < startOffset) {
      throw new IllegalArgumentException(
          "invalid mask range [" + startOffset + ", " + endOffsetExclusive + ")");
    }
    for (long offset = startOffset; offset < endOffsetExclusive; offset++) {
      mask(offset);
    }
  }

  /** Marks every offset {@code other} marks; both masks must cover the same offsets. */
  public void union(SemiMask other) {
    if (other.maxOffset != maxOffset) {
      throw new IllegalArgumentException(
          "mask ranges differ: [0, " + maxOffset + "] and [0, " + other.maxOffset + "]");
    }
    long count = 0;
    for (int word = 0; word < wordCount; word++) {
      long merged = word(word) | other.word(word);
      setWord(word, merged);
      count += Long.bitCount(merged);
    }
    maskedCount = count;
    countCurrent = true;
  }

  /** The off-heap bytes of the bitmap words. */
  public long byteSize() {
    return (long) wordCount * Long.BYTES;
  }

  /** Whether one offset is masked; an offset above the maximum is not. */
  public boolean isMasked(long offset) {
    if (offset < 0) {
      throw new IndexOutOfBoundsException("negative offset " + offset);
    }
    return offset <= maxOffset && (word((int) (offset >>> 6)) & (1L << (offset & 63))) != 0;
  }

  /**
   * Keeps, in place and in order, the first {@code count} positions whose offset {@code base +
   * position} is masked, and returns how many it kept; offsets above the maximum are not masked.
   * Loads each mask word once per run of positions inside it, so ascending positions cost one load
   * per 64 offsets.
   */
  public int retainMasked(int[] positions, int count, long base) {
    if (base < 0) {
      throw new IndexOutOfBoundsException("negative base offset " + base);
    }
    MemorySegment bitmap = words;
    long max = maxOffset;
    long loadedWord = -1;
    long bits = 0;
    int kept = 0;
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      long offset = base + position;
      if (position < 0 || offset > max) {
        continue;
      }
      long wordIndex = offset >>> 6;
      if (wordIndex != loadedWord) {
        bits = bitmap.get(NativeLayouts.LE_LONG, wordIndex << 3);
        loadedWord = wordIndex;
      }
      positions[kept] = position;
      kept += (int) ((bits >>> offset) & 1L);
    }
    return kept;
  }

  /**
   * Writes into {@code positions}, ascending, every position of the run {@code [first, first +
   * count)} whose offset {@code base + position} is masked, and returns how many; offsets above the
   * maximum are not masked. Walks the set bits of the run's words, so the cost follows the words
   * and the kept positions, not the run's length.
   */
  public int retainMaskedRun(int[] positions, int first, int count, long base) {
    if (base < 0 || first < 0 || count < 0) {
      throw new IndexOutOfBoundsException(
          "invalid run [" + first + ", +" + count + ") at base " + base);
    }
    long from = base + first;
    long to = Math.min(from + count, maxOffset + 1);
    if (from >= to) {
      return 0;
    }
    MemorySegment bitmap = words;
    long firstWord = from >>> 6;
    long lastWord = (to - 1) >>> 6;
    int kept = 0;
    for (long word = firstWord; word <= lastWord; word++) {
      long bits = bitmap.get(NativeLayouts.LE_LONG, word << 3);
      if (word == firstWord) {
        bits &= -1L << from;
      }
      if (word == lastWord) {
        bits &= -1L >>> (63 - ((to - 1) & 63));
      }
      long wordBase = (word << 6) - base;
      while (bits != 0) {
        positions[kept++] = (int) (wordBase + Long.numberOfTrailingZeros(bits));
        bits &= bits - 1;
      }
    }
    return kept;
  }

  /**
   * The number of masked offsets. Writes no field: a mask marked since it was last enabled or
   * unioned is recounted on every call.
   */
  public long getNumMaskedNodes() {
    return countCurrent ? maskedCount : countMasked();
  }

  private long countMasked() {
    long count = 0;
    for (int word = 0; word < wordCount; word++) {
      count += Long.bitCount(word(word));
    }
    return count;
  }

  /** The masked offsets inside {@code [start, end)}; word at a time, with no allocation. */
  public long countMasked(long start, long end) {
    long from = Math.max(0, start);
    long to = Math.min(end, maxOffset + 1);
    if (from >= to) {
      return 0;
    }
    int firstWord = (int) (from >>> 6);
    int lastWord = (int) ((to - 1) >>> 6);
    long count = 0;
    for (int word = firstWord; word <= lastWord; word++) {
      long bits = word(word);
      if (word == firstWord) {
        bits &= -1L << (from & 63);
      }
      if (word == lastWord) {
        bits &= -1L >>> (63 - ((to - 1) & 63));
      }
      count += Long.bitCount(bits);
    }
    return count;
  }

  /**
   * The first masked offset inside {@code [start, end)}, or {@code -1}; word at a time, with no
   * allocation, so a scan can jump over a sparse mask's empty windows.
   */
  public long nextMasked(long start, long end) {
    long from = Math.max(0, start);
    long to = Math.min(end, maxOffset + 1);
    if (from >= to) {
      return -1;
    }
    int firstWord = (int) (from >>> 6);
    int lastWord = (int) ((to - 1) >>> 6);
    for (int word = firstWord; word <= lastWord; word++) {
      long bits = word(word);
      if (word == firstWord) {
        bits &= -1L << (from & 63);
      }
      if (word == lastWord) {
        bits &= -1L >>> (63 - ((to - 1) & 63));
      }
      if (bits != 0) {
        return ((long) word << 6) + Long.numberOfTrailingZeros(bits);
      }
    }
    return -1;
  }

  /**
   * Whether any offset inside {@code [start, end)} is masked; a word-at-a-time range test with no
   * allocation, for the scan-side morsel pre-check.
   */
  public boolean anyMasked(long start, long end) {
    long from = Math.max(0, start);
    long to = Math.min(end, maxOffset + 1);
    if (from >= to || getNumMaskedNodes() == 0) {
      return false;
    }
    int firstWord = (int) (from >>> 6);
    int lastWord = (int) ((to - 1) >>> 6);
    for (int word = firstWord; word <= lastWord; word++) {
      long bits = word(word);
      if (word == firstWord) {
        bits &= -1L << (from & 63);
      }
      if (word == lastWord) {
        bits &= -1L >>> (63 - ((to - 1) & 63));
      }
      if (bits != 0) {
        return true;
      }
    }
    return false;
  }

  /** Releases the words exactly once; later reads fail on the closed segment. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      allocation.lease().close();
    } finally {
      allocation.owner().close();
    }
  }
}
