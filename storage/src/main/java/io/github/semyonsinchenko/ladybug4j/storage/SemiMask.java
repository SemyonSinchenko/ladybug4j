package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * The node-offset semi mask a scan intersects with, mirroring the native {@code SemiMask} contract
 * of {@code src/include/common/mask.h}: the build side masks node offsets, enables the mask, and
 * the scan side checks and intersects.
 *
 * <p>The mask is a plain bitmap over {@code [0, maxOffset]}; offsets above the maximum are never
 * masked. Not thread-safe: the build side fills it before the scan reads it, matching the native
 * single-masker/single-scanner pipeline contract.
 *
 * <p>Lifetime: one execution ({@code EXECUTION_GLOBAL}); the scan borrows it read-only.
 */
public final class SemiMask {

  private final long[] words;
  private final long maxOffset;
  private long maskedCount;
  private boolean enabled;

  /** A mask over offsets {@code [0, maxOffset]}. */
  public static SemiMask create(long maxOffset) {
    if (maxOffset < 0) {
      throw new IllegalArgumentException("negative maximum offset: " + maxOffset);
    }
    int words = (int) ((maxOffset >>> 6) + 1);
    return new SemiMask(new long[words], maxOffset);
  }

  private SemiMask(long[] words, long maxOffset) {
    this.words = words;
    this.maxOffset = maxOffset;
  }

  /** The highest maskable offset. */
  public long getMaxOffset() {
    return maxOffset;
  }

  /** Whether the scan side may use the mask. */
  public boolean isEnabled() {
    return enabled;
  }

  /** Arms the mask for scan-side use; idempotent. */
  public void enable() {
    enabled = true;
  }

  /** Marks one offset. */
  public void mask(long offset) {
    requireInRange(offset);
    int word = (int) (offset >>> 6);
    long bit = 1L << (offset & 63);
    if ((words[word] & bit) == 0) {
      words[word] |= bit;
      maskedCount++;
    }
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
    for (int word = 0; word < words.length; word++) {
      words[word] |= other.words[word];
      count += Long.bitCount(words[word]);
    }
    maskedCount = count;
  }

  /** The heap bytes of the bitmap words. */
  public long byteSize() {
    return (long) words.length * Long.BYTES;
  }

  /** Whether one offset is masked. */
  public boolean isMasked(long offset) {
    requireInRange(offset);
    return (words[(int) (offset >>> 6)] & (1L << (offset & 63))) != 0;
  }

  /** The number of masked offsets. */
  public long getNumMaskedNodes() {
    return maskedCount;
  }

  /**
   * Whether any offset inside {@code [start, end)} is masked; a word-at-a-time range test with no
   * allocation, for the scan-side morsel pre-check.
   */
  public boolean anyMasked(long start, long end) {
    long from = Math.max(0, start);
    long to = Math.min(end, maxOffset + 1);
    if (from >= to || maskedCount == 0) {
      return false;
    }
    int firstWord = (int) (from >>> 6);
    int lastWord = (int) ((to - 1) >>> 6);
    for (int word = firstWord; word <= lastWord; word++) {
      long bits = words[word];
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

  private void requireInRange(long offset) {
    if (offset < 0 || offset > maxOffset) {
      throw new IndexOutOfBoundsException(
          "offset " + offset + " outside the mask range [0, " + maxOffset + "]");
    }
  }
}
