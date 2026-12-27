package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeOffsetMask;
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
 * <p>A mask over a large domain starts sparse: its marked offsets are kept as a list of at most
 * {@link #SPARSE_MAX_ENTRIES} entries, at most an eighth of the bitmap's bytes, sorted and
 * deduplicated when the mask is enabled or first read. A build of a few dozen rows then never
 * zeroes a bitmap over the whole node table (LDBC SF1 q04: the bitmap zeroing was 1.8 % of the
 * samples). The mark that would overflow the list turns the mask into the bitmap. A domain of fewer
 * than {@link #SPARSE_MIN_WORDS} words (a 4 KiB bitmap) is a bitmap from the start. Both forms
 * answer every read alike.
 *
 * <p>The list and the words are governed off-heap scratch, zeroed at allocation and registered in
 * the creator's scope, so no heap array is sized by the table.
 *
 * <p>Lifetime: one execution ({@code EXECUTION_GLOBAL}); the scan borrows it read-only, and the
 * creator closes it once, after every reader is done.
 */
public final class SemiMask implements NodeOffsetMask, AutoCloseable {

  /** The most offsets a sparse mask lists before it becomes a bitmap: 8 KiB of entries. */
  static final int SPARSE_MAX_ENTRIES = 1024;

  /**
   * The bitmap words below which a mask is a bitmap from the start: a sparse list of at least 64
   * entries, an eighth of the bitmap's bytes, is not worth a second form for a smaller domain.
   */
  static final int SPARSE_MIN_WORDS = 512;

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final int wordCount;
  private final long maxOffset;
  private ScratchBuffers.Allocation allocation;
  // The bitmap words, or null while the mask is sparse.
  private MemorySegment words;
  // The sparse list and its entry count; null once the mask is a bitmap.
  private ScratchBuffers.Allocation sparseAllocation;
  private MemorySegment entries;
  private int entryCount;
  private int entryCapacity;
  private boolean entriesSorted = true;
  private boolean closed;
  private long maskedCount;
  private boolean countCurrent = true;
  private boolean enabled;

  /**
   * A mask over offsets {@code [0, maxOffset]}, its list or words allocated from {@code governor}
   * in {@code scope}. On failure nothing stays allocated or reserved.
   */
  public static SemiMask create(long maxOffset, MemoryGovernor governor, MemoryScope scope) {
    if (maxOffset < 0) {
      throw new IllegalArgumentException("negative maximum offset: " + maxOffset);
    }
    int words = Math.toIntExact((maxOffset >>> 6) + 1);
    SemiMask mask = new SemiMask(governor, scope, words, maxOffset);
    if (words < SPARSE_MIN_WORDS) {
      mask.allocateWords();
    } else {
      mask.entryCapacity = Math.min(SPARSE_MAX_ENTRIES, words / 8);
      mask.sparseAllocation =
          ScratchBuffers.allocate((long) mask.entryCapacity * Long.BYTES, governor, scope);
      mask.entries = mask.sparseAllocation.segment();
    }
    return mask;
  }

  private SemiMask(MemoryGovernor governor, MemoryScope scope, int wordCount, long maxOffset) {
    this.governor = governor;
    this.scope = scope;
    this.wordCount = wordCount;
    this.maxOffset = maxOffset;
  }

  private void allocateWords() {
    allocation = ScratchBuffers.allocate((long) wordCount * Long.BYTES, governor, scope);
    words = allocation.segment();
  }

  // Byte-offset access: getAtIndex adds an element-alignment check C2 did not hoist (23 % of LDBC
  // q08's samples at SF1).
  private long word(int index) {
    return words.get(NativeLayouts.LE_LONG, (long) index << 3);
  }

  private void setWord(int index, long value) {
    words.set(NativeLayouts.LE_LONG, (long) index << 3, value);
  }

  private long entry(int index) {
    return entries.get(NativeLayouts.LE_LONG, (long) index << 3);
  }

  /** Whether the mask is still a sorted or unsorted list of offsets, for tests. */
  boolean isSparse() {
    return words == null;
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
   * published; idempotent. A sparse mask's list is sorted and deduplicated here, so the readers of
   * a published mask write no field.
   */
  public void enable() {
    sortEntries();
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
    countCurrent = false;
    if (words == null) {
      if (entryCount < entryCapacity) {
        entries.set(NativeLayouts.LE_LONG, (long) entryCount << 3, offset);
        entryCount++;
        entriesSorted = false;
        return;
      }
      toBitmap();
    }
    int index = (int) (offset >>> 6);
    setWord(index, word(index) | 1L << (offset & 63));
  }

  /** Turns a sparse mask into the bitmap of the same offsets and releases its list. */
  private void toBitmap() {
    allocateWords();
    for (int i = 0; i < entryCount; i++) {
      long offset = entry(i);
      int index = (int) (offset >>> 6);
      setWord(index, word(index) | 1L << (offset & 63));
    }
    closeSparse();
  }

  private void closeSparse() {
    ScratchBuffers.Allocation sparse = sparseAllocation;
    sparseAllocation = null;
    entries = null;
    entryCount = 0;
    try {
      sparse.lease().close();
    } finally {
      sparse.owner().close();
    }
  }

  /**
   * Sorts the sparse list ascending and drops duplicates, in place; a no-op for a bitmap or a list
   * already sorted. A shell sort over at most {@link #SPARSE_MAX_ENTRIES} entries, once per mask.
   */
  private void sortEntries() {
    if (words != null || entriesSorted) {
      return;
    }
    int n = entryCount;
    for (int gap = n / 2; gap > 0; gap = gap == 2 ? 1 : (int) (gap / 2.2)) {
      for (int i = gap; i < n; i++) {
        long value = entry(i);
        int j = i;
        while (j >= gap && entry(j - gap) > value) {
          entries.set(NativeLayouts.LE_LONG, (long) j << 3, entry(j - gap));
          j -= gap;
        }
        entries.set(NativeLayouts.LE_LONG, (long) j << 3, value);
      }
    }
    int unique = 0;
    for (int i = 0; i < n; i++) {
      long value = entry(i);
      if (unique == 0 || entry(unique - 1) != value) {
        entries.set(NativeLayouts.LE_LONG, (long) unique << 3, value);
        unique++;
      }
    }
    entryCount = unique;
    entriesSorted = true;
  }

  /** The first index of the sorted list whose offset is at least {@code offset}. */
  private int lowerBound(long offset) {
    int low = 0;
    int high = entryCount;
    while (low < high) {
      int middle = (low + high) >>> 1;
      if (entry(middle) < offset) {
        low = middle + 1;
      } else {
        high = middle;
      }
    }
    return low;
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
    if (other.words == null) {
      for (int i = 0; i < other.entryCount; i++) {
        mask(other.entry(i));
      }
      sortEntries();
      maskedCount = countMasked();
      countCurrent = true;
      return;
    }
    if (words == null) {
      toBitmap();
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

  /** The off-heap bytes the mask holds: its list while sparse, else its bitmap words. */
  public long byteSize() {
    return words == null ? (long) entryCapacity * Long.BYTES : (long) wordCount * Long.BYTES;
  }

  /** Whether one offset is masked; an offset above the maximum is not. */
  public boolean isMasked(long offset) {
    if (offset < 0) {
      throw new IndexOutOfBoundsException("negative offset " + offset);
    }
    if (offset > maxOffset) {
      return false;
    }
    if (words == null) {
      sortEntries();
      int at = lowerBound(offset);
      return at < entryCount && entry(at) == offset;
    }
    return (word((int) (offset >>> 6)) & (1L << (offset & 63))) != 0;
  }

  /**
   * Keeps, in place and in order, the first {@code count} positions whose offset {@code base +
   * position} is masked, and returns how many it kept; offsets above the maximum are not masked.
   * Loads each mask word once per run of positions inside it, so ascending positions cost one load
   * per 64 offsets; a sparse mask walks its list beside the ascending positions.
   */
  public int retainMasked(int[] positions, int count, long base) {
    if (base < 0) {
      throw new IndexOutOfBoundsException("negative base offset " + base);
    }
    if (words == null) {
      return retainListed(positions, count, base);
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

  /** {@link #retainMasked} of a sparse mask: positions are ascending, as every caller's are. */
  private int retainListed(int[] positions, int count, long base) {
    sortEntries();
    int kept = 0;
    int at = count == 0 ? 0 : lowerBound(base + Math.max(0, positions[0]));
    int n = entryCount;
    for (int i = 0; i < count && at < n; i++) {
      int position = positions[i];
      if (position < 0) {
        continue;
      }
      long offset = base + position;
      long listed = entry(at);
      while (listed < offset && ++at < n) {
        listed = entry(at);
      }
      if (listed == offset) {
        positions[kept++] = position;
      }
    }
    return kept;
  }

  /**
   * Writes into {@code positions}, ascending, every position of the run {@code [first, first +
   * count)} whose offset {@code base + position} is masked, and returns how many; offsets above the
   * maximum are not masked. Walks the set bits of the run's words, or the run's listed offsets, so
   * the cost follows the words and the kept positions, not the run's length.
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
    if (words == null) {
      sortEntries();
      int kept = 0;
      for (int at = lowerBound(from); at < entryCount; at++) {
        long offset = entry(at);
        if (offset >= to) {
          break;
        }
        positions[kept++] = (int) (offset - base);
      }
      return kept;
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
   * The number of masked offsets. Writes no field on an enabled mask: a mask marked since it was
   * last enabled or unioned is recounted on every call.
   */
  public long getNumMaskedNodes() {
    return countCurrent ? maskedCount : countMasked();
  }

  private long countMasked() {
    if (words == null) {
      sortEntries();
      return entryCount;
    }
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
    if (words == null) {
      sortEntries();
      return lowerBound(to) - lowerBound(from);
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
    if (words == null) {
      sortEntries();
      int at = lowerBound(from);
      return at < entryCount && entry(at) < to ? entry(at) : -1;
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
    if (getNumMaskedNodes() == 0) {
      return false;
    }
    return nextMasked(start, end) >= 0;
  }

  /** Releases the list or words exactly once; later reads fail on the closed segment. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      // The list segment stays referenced, so a read after close fails on the closed lease.
      if (sparseAllocation != null) {
        try {
          sparseAllocation.lease().close();
        } finally {
          sparseAllocation.owner().close();
        }
      }
    } finally {
      if (allocation != null) {
        try {
          allocation.lease().close();
        } finally {
          allocation.owner().close();
        }
      }
    }
  }

  /**
   * The engine semi mask behind {@code value}, or {@code null} for {@code null}.
   *
   * @throws IllegalArgumentException for an implementation this engine did not build
   */
  public static SemiMask of(NodeOffsetMask value) {
    if (value == null || value instanceof SemiMask) {
      return (SemiMask) value;
    }
    throw new IllegalArgumentException(
        "semi mask not built by this engine: " + value.getClass().getName());
  }
}
