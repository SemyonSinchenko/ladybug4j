package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A reusable, closeable ordered selection over one row domain. The selection owns its
 * representation only and never column data; hidden compaction is forbidden and no conversion
 * touches vector buffers.
 *
 * <p>Three forms are preserved exactly as the execution contract requires: contiguous {@code
 * ALL(start, count)} metadata without a native buffer, ordered unique little-endian off-heap {@code
 * INDEXED} positions, and ascending LSB-first off-heap {@code BITMASK} positions. Empty selections
 * are valid in every form; indexed positions are strictly increasing and in-domain; bitmask bits at
 * or above the domain are always zero.
 *
 * <p>Conversions write into caller-supplied scratch ({@code ALL(0, domain)} created by {@link
 * #uninitialized} or produced by {@link #reset}), record source, target, count, and metadata bytes
 * in metrics, and are rejected deterministically before the destination changes. {@link #reset}
 * returns the selection to {@code ALL(0, rowCount)} and releases its owned metadata buffers, so
 * pooled selections can be reused without growing native bytes.
 *
 * <p>Consumers read the representation through {@link #positionsSegment()} and {@link
 * #bitmaskWords()}, or iterate with a {@link SelectionCursor}; {@link #nextPosition(int)} and
 * {@link #positionAt(int)} are random-access helpers for tests and cold paths. The heap-array
 * factories {@link #indexed} and {@link #bitmask} are test conveniences: execution writes
 * selections in place through a chunk's {@link SelectionWriter}.
 *
 * <p>Lifetime: a selection belongs to one batch ({@code BATCH_LOCAL}); buffers it allocates are
 * registered with the scope given at creation, and {@link #close()} releases them (idempotent).
 */
public final class SelectionVector implements AutoCloseable {

  private int domainCount;

  /**
   * The fixed capacity domain of a state-owned reusable scratch, or {@code -1}. Written selections
   * narrow {@link #domainCount} to the writer's row domain; the scratch operations restore it.
   */
  private final int reusableDomain;

  private final MemoryGovernor governor;
  private final MemoryScope scope;

  private SelectionForm form;
  private int start;
  private int count;
  private long selectedCount;
  private MemoryOwner owner;
  private BufferLease lease;
  private MemorySegment segment;

  /** A read-only view of {@link #segment}, created once per owned buffer. */
  private MemorySegment readOnly;

  private boolean closed;

  private SelectionVector(
      SelectionForm form,
      int start,
      int count,
      int domainCount,
      int reusableDomain,
      MemoryGovernor governor,
      MemoryScope scope) {
    this.form = form;
    this.start = start;
    this.count = count;
    this.domainCount = domainCount;
    this.reusableDomain = reusableDomain;
    this.selectedCount = count;
    this.governor = governor;
    this.scope = scope;
  }

  /**
   * A contiguous {@code ALL(start, count)} selection without a native buffer; the row domain is
   * {@code [start, start + count)}.
   */
  public static SelectionVector all(int start, int count) {
    if (start < 0 || count < 0) {
      throw new IllegalArgumentException(
          "negative ALL selection: start " + start + ", count " + count);
    }
    long end = MemorySizes.checkedAdd(start, (long) count);
    if (end > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(
          "ALL selection range overflows int: " + start + "+" + count);
    }
    return new SelectionVector(SelectionForm.ALL, start, count, (int) end, -1, null, null);
  }

  /**
   * An {@code ALL(0, domainCount)} selection marked reusable, so {@link #convertTo} can install an
   * owned off-heap representation into it.
   */
  public static SelectionVector uninitialized(
      int domainCount, MemoryGovernor governor, MemoryScope scope) {
    if (domainCount < 0) {
      throw new IllegalArgumentException("negative domain count: " + domainCount);
    }
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    if (scope == null) {
      throw new IllegalArgumentException("scope");
    }
    return new SelectionVector(SelectionForm.ALL, 0, domainCount, domainCount, -1, governor, scope);
  }

  /**
   * A state-owned, reusable selection starting as the empty {@code ALL(0, initialCount)} domain
   * over {@code domainCount} rows. Its metadata buffer, once allocated, is parked instead of
   * released by {@code declareRowCount} and {@code installSinglePosition}, so a pool slot's
   * alternating batches reuse the same selection storage without native allocation.
   */
  public static SelectionVector reusable(
      int initialCount, int domainCount, MemoryGovernor governor, MemoryScope scope) {
    if (initialCount < 0 || initialCount > domainCount) {
      throw new IllegalArgumentException(
          "initial count " + initialCount + " outside the domain [0, " + domainCount + "]");
    }
    if (domainCount < 0) {
      throw new IllegalArgumentException("negative domain count: " + domainCount);
    }
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    if (scope == null) {
      throw new IllegalArgumentException("scope");
    }
    return new SelectionVector(
        SelectionForm.ALL, 0, initialCount, domainCount, domainCount, governor, scope);
  }

  /**
   * Package-private scratch operation: returns the selection to {@code ALL(0, rowCount)} over its
   * existing domain, parking any owned metadata buffer instead of releasing it.
   */
  void declareRowCount(int rowCount) {
    ensureOpen();
    restoreReusableDomain();
    if (rowCount < 0 || rowCount > domainCount) {
      throw new IllegalArgumentException(
          "row count " + rowCount + " outside the domain [0, " + domainCount + "]");
    }
    form = SelectionForm.ALL;
    start = 0;
    count = rowCount;
    selectedCount = rowCount;
  }

  /**
   * Package-private scratch operation: returns the selection to {@code ALL(start, count)} over its
   * existing domain, parking any owned metadata buffer instead of releasing it. Serves one range of
   * a decoded batch without writing positions.
   */
  void declareRange(int rangeStart, int rangeCount) {
    ensureOpen();
    restoreReusableDomain();
    if (rangeStart < 0 || rangeCount < 0 || (long) rangeStart + rangeCount > domainCount) {
      throw new IllegalArgumentException(
          "range ["
              + rangeStart
              + ", "
              + ((long) rangeStart + rangeCount)
              + ") outside the domain [0, "
              + domainCount
              + "]");
    }
    form = SelectionForm.ALL;
    start = rangeStart;
    count = rangeCount;
    selectedCount = rangeCount;
  }

  /**
   * Package-private scratch operation: morphs the selection into a single-position {@code INDEXED}
   * selection, allocating its metadata buffer once and reusing it on every later call.
   */
  void installSinglePosition(int position) {
    ensureOpen();
    restoreReusableDomain();
    if (position < 0 || position >= domainCount) {
      throw new IllegalArgumentException(
          "indexed position " + position + " outside the row domain [0, " + domainCount + ")");
    }
    // The parked buffer may be too small for one int32 position after a conversion installed a
    // narrower representation (a bitmask, for example): reallocate instead of overflowing it.
    if (owner == null) {
      allocateOwned(4L, false);
    } else if (segment.byteSize() < 4L) {
      releaseOwned();
      allocateOwned(4L, false);
    }
    form = SelectionForm.INDEXED;
    segment.setAtIndex(NativeLayouts.LE_INT, 0, position);
    selectedCount = 1;
    start = 0;
    count = 0;
  }

  /**
   * An off-heap little-endian {@code INDEXED} selection over {@code positions}, which must be
   * strictly increasing (no duplicates, no descending pairs) and inside {@code [0, domainCount)}.
   * An empty array is valid. Rejected requests allocate nothing. A test convenience: execution
   * writes selections in place through {@link SelectionWriter}.
   */
  public static SelectionVector indexed(
      int[] positions, int domainCount, MemoryGovernor governor, MemoryScope scope) {
    if (positions == null) {
      throw new IllegalArgumentException("positions");
    }
    if (domainCount < 0) {
      throw new IllegalArgumentException("negative domain count: " + domainCount);
    }
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    if (scope == null) {
      throw new IllegalArgumentException("scope");
    }
    for (int i = 0; i < positions.length; i++) {
      if (positions[i] < 0 || positions[i] >= domainCount) {
        throw new IllegalArgumentException(
            "indexed position "
                + positions[i]
                + " outside the row domain [0, "
                + domainCount
                + ")");
      }
      if (i > 0 && positions[i] <= positions[i - 1]) {
        throw new IllegalArgumentException(
            "indexed positions must be strictly increasing at "
                + i
                + ": "
                + positions[i - 1]
                + " >= "
                + positions[i]);
      }
    }
    SelectionVector selection =
        new SelectionVector(SelectionForm.INDEXED, 0, 0, domainCount, -1, governor, scope);
    selection.allocateOwned(MemorySizes.checkedMultiply((long) positions.length, 4L), false);
    for (int i = 0; i < positions.length; i++) {
      selection.segment.setAtIndex(NativeLayouts.LE_INT, i, positions[i]);
    }
    selection.selectedCount = positions.length;
    return selection;
  }

  /**
   * An off-heap LSB-first {@code BITMASK} selection from {@code words}. Every bit at or above
   * {@code domainCount} must be zero, and the popcount of the in-domain bits must equal {@code
   * selectedCount}. An empty mask is valid. Rejected requests allocate nothing. A test convenience:
   * execution writes selections in place through {@link SelectionWriter}.
   */
  public static SelectionVector bitmask(
      long[] words,
      long selectedCount,
      int domainCount,
      MemoryGovernor governor,
      MemoryScope scope) {
    if (words == null) {
      throw new IllegalArgumentException("words");
    }
    if (selectedCount < 0) {
      throw new IllegalArgumentException("negative selected count: " + selectedCount);
    }
    if (domainCount < 0) {
      throw new IllegalArgumentException("negative domain count: " + domainCount);
    }
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    if (scope == null) {
      throw new IllegalArgumentException("scope");
    }
    long requiredWords = (domainCount + 63L) >>> 6;
    if (words.length > requiredWords) {
      throw new IllegalArgumentException(
          "bitmask words " + words.length + " exceed the domain requirement " + requiredWords);
    }
    long popcount = 0;
    for (int i = 0; i < words.length; i++) {
      popcount += Long.bitCount(words[i]);
      int validBitsInWord = (int) Math.min(64, domainCount - (long) i * 64);
      if (validBitsInWord < 64 && (words[i] & ~((1L << validBitsInWord) - 1)) != 0) {
        throw new IllegalArgumentException(
            "bitmask word " + i + " has bits at or above the domain count " + domainCount);
      }
    }
    if (popcount != selectedCount) {
      throw new IllegalArgumentException(
          "bitmask popcount " + popcount + " does not match selected count " + selectedCount);
    }
    SelectionVector selection =
        new SelectionVector(SelectionForm.BITMASK, 0, 0, domainCount, -1, governor, scope);
    selection.allocateOwned(bitmaskStorageBytes(domainCount), false);
    for (int i = 0; i < words.length; i++) {
      long word = words[i];
      while (word != 0) {
        int bit = Long.numberOfTrailingZeros(word);
        setBit(selection.segment, (long) i * 64 + bit);
        word &= word - 1;
      }
    }
    selection.selectedCount = selectedCount;
    return selection;
  }

  /** The selection form. */
  public SelectionForm form() {
    ensureOpen();
    return form;
  }

  /** The contiguous start; only defined for the {@code ALL} form. */
  public int start() {
    ensureOpen();
    if (form != SelectionForm.ALL) {
      throw new IllegalStateException("start is only defined for ALL, got " + form);
    }
    return start;
  }

  /** The contiguous count; only defined for the {@code ALL} form. */
  public int count() {
    ensureOpen();
    if (form != SelectionForm.ALL) {
      throw new IllegalStateException("count is only defined for ALL, got " + form);
    }
    return count;
  }

  /** The number of selected positions. */
  public long selectedCount() {
    ensureOpen();
    return selectedCount;
  }

  /** The row domain size every selected position is inside of. */
  public int domainCount() {
    ensureOpen();
    return domainCount;
  }

  /** Whether {@link #close()} has won. */
  public boolean isClosed() {
    return closed;
  }

  /**
   * The largest selected position, or {@code -1} when nothing is selected. Constant time for {@code
   * ALL} and {@code INDEXED}; a bitmask scans back over its trailing empty words. Kernels check it
   * once per batch against their input row count.
   */
  public int lastPosition() {
    ensureOpen();
    return switch (form) {
      case ALL -> count == 0 ? -1 : start + count - 1;
      case INDEXED ->
          selectedCount == 0
              ? -1
              : segment.getAtIndex(NativeLayouts.LE_INT, (int) selectedCount - 1);
      case BITMASK -> {
        for (int word = (int) ((domainCount + 63L) >>> 6) - 1; word >= 0; word--) {
          long bits = segment.getAtIndex(NativeLayouts.LE_LONG, word);
          if (bits != 0) {
            yield (word << 6) + 63 - Long.numberOfLeadingZeros(bits);
          }
        }
        yield -1;
      }
    };
  }

  /**
   * The position at {@code index} in iteration order. The bitmask form has no positional access:
   * iterate with {@link #nextPosition(int)} instead.
   */
  public int positionAt(int index) {
    ensureOpen();
    switch (form) {
      case ALL -> {
        if (index < 0 || index >= count) {
          throw new IndexOutOfBoundsException(
              "selection index " + index + " outside [0, " + count + ")");
        }
        return start + index;
      }
      case INDEXED -> {
        if (index < 0 || index >= selectedCount) {
          throw new IndexOutOfBoundsException(
              "selection index " + index + " outside [0, " + selectedCount + ")");
        }
        return segment.getAtIndex(NativeLayouts.LE_INT, index);
      }
      case BITMASK ->
          throw new IllegalStateException(
              "bitmask selections have no positional access; iterate with nextPosition");
    }
    throw new AssertionError("unreachable form " + form);
  }

  /**
   * The read-only little-endian int32 positions of an {@code INDEXED} selection: entries {@code [0,
   * selectedCount())} are the selected positions in strictly ascending order; the segment may be
   * longer, and entries past the count are unspecified. Writes through it fail. The segment is
   * created once per buffer, so reading it allocates nothing.
   *
   * @throws IllegalStateException for other forms or a closed selection
   */
  public MemorySegment positionsSegment() {
    ensureOpen();
    if (form != SelectionForm.INDEXED) {
      throw new IllegalStateException("positions are only defined for INDEXED, got " + form);
    }
    return readOnly;
  }

  /**
   * The read-only LSB-first words of a {@code BITMASK} selection, readable as little-endian int64:
   * domain bit {@code i} is bit {@code i & 63} of word {@code i >>> 6}, at bit offset zero. The
   * segment holds at least {@code ceil(domainCount() / 64)} whole words and {@link
   * Validity#PADDING_BYTES} bytes past them, so word-sized and vector-sized loads inside it need no
   * tail handling, and every bit at or above the domain is zero. Writes through it fail.
   *
   * @throws IllegalStateException for other forms or a closed selection
   */
  public MemorySegment bitmaskWords() {
    ensureOpen();
    if (form != SelectionForm.BITMASK) {
      throw new IllegalStateException("bitmask words are only defined for BITMASK, got " + form);
    }
    return readOnly;
  }

  /** The writable representation buffer for {@link SelectionCursor} and the writer. */
  MemorySegment representation() {
    return segment;
  }

  /**
   * Package-private writer support: makes sure the owned buffer holds at least {@code bytes} and
   * returns it writable. The buffer is reused while it fits; growth is a one-time transactional
   * allocation, so steady-state refinement allocates nothing.
   */
  MemorySegment scratchBuffer(long bytes) {
    ensureOpen();
    if (owner == null || segment.byteSize() < bytes) {
      boolean grown = owner != null;
      releaseOwned();
      allocateOwned(bytes, grown);
    }
    return segment;
  }

  /**
   * Package-private writer support: installs the representation the writer validated in this
   * selection's own buffer, over the writer's row domain {@code [0, rowDomain)}.
   */
  void installWritten(SelectionForm writtenForm, long writtenCount, int rowDomain) {
    form = writtenForm;
    selectedCount = writtenCount;
    domainCount = rowDomain;
    start = 0;
    count = 0;
  }

  /**
   * Begins an {@code INDEXED} write of at most {@code maxCount} positions into this reusable
   * selection's own buffer and returns it writable; position {@code i} goes at byte {@code 4 * i},
   * little-endian. The buffer is allocated once and reused while it fits, so an evaluator that
   * narrows a row domain to its own selections allocates nothing in steady state.
   *
   * @throws IllegalStateException if this is not a {@link #reusable} selection, or it has closed
   * @throws IllegalArgumentException if {@code maxCount} exceeds the reusable domain
   */
  public MemorySegment beginOwnedIndexed(int maxCount) {
    ensureOpen();
    if (reusableDomain < 0) {
      throw new IllegalStateException("only a reusable selection is written in place");
    }
    if (maxCount < 0 || maxCount > reusableDomain) {
      throw new IllegalArgumentException(
          "indexed capacity " + maxCount + " outside the domain [0, " + reusableDomain + "]");
    }
    return scratchBuffer(Math.max(4L, (long) maxCount << 2));
  }

  /**
   * Validates the first {@code count} positions written after {@link #beginOwnedIndexed} - strictly
   * ascending and inside {@code [0, rowDomain)} - and makes them this selection's {@code INDEXED}
   * representation over that row domain.
   *
   * @throws IllegalArgumentException if a position is out of order or outside the row domain, or
   *     the row domain exceeds the reusable domain; the selection is then unchanged
   */
  public void publishOwnedIndexed(int count, int rowDomain) {
    ensureOpen();
    if (rowDomain < 0 || rowDomain > reusableDomain || count < 0 || count > rowDomain) {
      throw new IllegalArgumentException(
          count + " positions over row domain " + rowDomain + " outside " + reusableDomain);
    }
    int previous = -1;
    for (int i = 0; i < count; i++) {
      int position = segment.get(NativeLayouts.LE_INT, (long) i << 2);
      if (position <= previous || position >= rowDomain) {
        throw new IllegalArgumentException(
            "indexed position " + position + " at " + i + " after " + previous);
      }
      previous = position;
    }
    installWritten(SelectionForm.INDEXED, count, rowDomain);
  }

  /**
   * The bytes a bitmask over {@code domainCount} rows occupies: whole little-endian words and
   * {@link Validity#PADDING_BYTES} zero bytes past them, like every engine-allocated bitmap.
   */
  static long bitmaskStorageBytes(int domainCount) {
    return (((domainCount + 63L) >>> 6) << 3) + Validity.PADDING_BYTES;
  }

  /**
   * The smallest selected position {@code >= fromInclusive}, or {@code -1} when none remains. A
   * random-access helper for tests and cold paths: {@code INDEXED} searches from the start, so
   * iterating with it costs {@code O(n log n)}; hot loops use {@link SelectionCursor} or the raw
   * segments.
   */
  public int nextPosition(int fromInclusive) {
    ensureOpen();
    return switch (form) {
      case ALL -> {
        if (count == 0 || fromInclusive >= start + count) {
          yield -1;
        }
        yield fromInclusive <= start ? start : fromInclusive;
      }
      case INDEXED -> nextIndexedPosition(fromInclusive);
      case BITMASK -> nextBitmaskPosition(fromInclusive);
    };
  }

  private int nextIndexedPosition(int fromInclusive) {
    int low = 0;
    int high = (int) selectedCount;
    while (low < high) {
      int mid = (low + high) >>> 1;
      if (segment.getAtIndex(NativeLayouts.LE_INT, mid) < fromInclusive) {
        low = mid + 1;
      } else {
        high = mid;
      }
    }
    return low == (int) selectedCount ? -1 : segment.getAtIndex(NativeLayouts.LE_INT, low);
  }

  private int nextBitmaskPosition(int fromInclusive) {
    int from = Math.max(fromInclusive, 0);
    int bytes = (domainCount + 7) >>> 3;
    int byteIndex = from >>> 3;
    for (; byteIndex < bytes; byteIndex++) {
      int bits = segment.get(ValueLayout.JAVA_BYTE, byteIndex) & 0xFF;
      if (byteIndex == from >>> 3 && from > 0) {
        bits &= ~((1 << (from & 7)) - 1);
      }
      if (bits != 0) {
        int position = byteIndex * 8 + Integer.numberOfTrailingZeros(bits);
        return position < domainCount ? position : -1;
      }
    }
    return -1;
  }

  /**
   * Returns the selection to {@code ALL(0, rowCount)} and releases its owned metadata buffers, so
   * native bytes return to their baseline while the object stays reusable.
   *
   * @throws IllegalStateException for a chunk state's own scratch selection, whose domain is the
   *     batch capacity; reset the chunk instead
   */
  public void reset(int rowCount) {
    ensureOpen();
    if (reusableDomain >= 0) {
      throw new IllegalStateException(
          "a chunk state's scratch selection is reset through DataChunk.reset, not directly");
    }
    if (rowCount < 0) {
      throw new IllegalArgumentException("negative row count: " + rowCount);
    }
    releaseOwned();
    form = SelectionForm.ALL;
    start = 0;
    count = rowCount;
    domainCount = rowCount;
    selectedCount = rowCount;
  }

  /**
   * Converts this selection into {@code destination}'s representation, replacing it in place. The
   * destination must be a reusable scratch selection over this domain that can own an off-heap
   * representation (created by {@link #uninitialized} or {@link #reusable}); its current
   * representation is replaced. When the destination's parked buffer already fits the target form,
   * it is rewritten in place with no native allocation; otherwise the allocation is transactional.
   * Same-form conversions are rejected. The conversion writes only into the destination's metadata
   * buffer, never into vector data, and records source, target, selected count, and metadata bytes
   * in {@code metrics}.
   *
   * <p>The {@code ALL} form has two valid targets, so conversions from {@code ALL} name the target
   * form explicitly through {@link #convertTo(SelectionForm, SelectionVector, MemoryMetrics)}; this
   * overload rejects them.
   */
  public void convertTo(SelectionVector destination, MemoryMetrics metrics) {
    ensureOpen();
    SelectionForm target =
        switch (form) {
          case INDEXED -> SelectionForm.BITMASK;
          case BITMASK -> SelectionForm.INDEXED;
          case ALL ->
              throw new IllegalStateException(
                  "ALL conversions need an explicit target form: "
                      + "use convertTo(SelectionForm, destination, metrics)");
        };
    convertTo(target, destination, metrics);
  }

  /**
   * Converts this selection into the {@code targetForm} representation of {@code destination},
   * replacing the destination's representation in place. See {@link #convertTo(SelectionVector,
   * MemoryMetrics)} for the scratch contract; same-form conversions and invalid scratch selections
   * are rejected before anything is written.
   */
  public void convertTo(
      SelectionForm targetForm, SelectionVector destination, MemoryMetrics metrics) {
    ensureOpen();
    destination.ensureOpen();
    if (metrics == null) {
      throw new IllegalArgumentException("metrics");
    }
    if (targetForm == null) {
      throw new IllegalArgumentException("targetForm");
    }
    if (destination == this) {
      throw new IllegalArgumentException("destination must differ from the source");
    }
    if (destination.domainCount != domainCount) {
      throw new IllegalArgumentException(
          "destination domain "
              + destination.domainCount
              + " does not match the source domain "
              + domainCount);
    }
    if (destination.governor == null || destination.scope == null) {
      throw new IllegalStateException(
          "destination cannot own an off-heap representation; "
              + "create it with uninitialized(domainCount, governor, scope)");
    }
    if (targetForm == form) {
      throw new IllegalArgumentException(
          "same-form conversion rejected: " + form + " to " + targetForm);
    }
    long metadataBytes =
        switch (targetForm) {
          case INDEXED -> MemorySizes.checkedMultiply(selectedCount, 4L);
          case BITMASK -> (domainCount + 7L) >>> 3;
          case ALL -> throw new IllegalArgumentException("cannot convert to ALL");
        };
    // Bitmasks are stored as whole words, so word and vector loads never need tail handling.
    long storageBytes =
        targetForm == SelectionForm.BITMASK ? bitmaskStorageBytes(domainCount) : metadataBytes;
    // A destination whose parked representation already fits the target form is rewritten in
    // place, so stable-shape conversion loops perform no native allocation after their first
    // batch. Anything else takes the transactional allocation path.
    if (destination.owner != null && destination.segment.byteSize() >= storageBytes) {
      MemorySegment reused = destination.segment;
      VectorAllocators.zero(reused);
      writeRepresentation(targetForm, reused);
      destination.form = targetForm;
      destination.selectedCount = selectedCount;
      destination.start = 0;
      destination.count = 0;
      metrics.recordSelectionConversion(form, targetForm, selectedCount, metadataBytes);
      return;
    }
    // Transactional conversion: the replacement owner, lease, and segment roll back on any
    // failure before the destination's representation is touched.
    MemoryOwner newOwner = null;
    BufferLease newLease = null;
    MemorySegment newSegment;
    try {
      newOwner =
          MemoryOwner.allocate(
              VectorAllocators.allocator(),
              VectorAllocators.allocationBytes(storageBytes),
              MemoryPurpose.SELECTION,
              destination.governor,
              destination.scope);
      newLease = newOwner.lease();
      newSegment = newLease.segment();
      VectorAllocators.zero(newSegment);
      writeRepresentation(targetForm, newSegment);
    } catch (RuntimeException | Error failure) {
      if (newLease != null) {
        newLease.close();
      }
      if (newOwner != null) {
        newOwner.close();
      }
      throw failure;
    }
    destination.install(targetForm, newOwner, newLease, newSegment, selectedCount);
    metrics.recordSelectionConversion(form, targetForm, selectedCount, metadataBytes);
  }

  /** Writes this selection's positions into an already zeroed target representation. */
  private void writeRepresentation(SelectionForm targetForm, MemorySegment target) {
    switch (targetForm) {
      case INDEXED -> {
        int index = 0;
        for (int position = nextPosition(0); position >= 0; position = nextPosition(position + 1)) {
          target.setAtIndex(NativeLayouts.LE_INT, index++, position);
        }
      }
      case BITMASK -> {
        for (int position = nextPosition(0); position >= 0; position = nextPosition(position + 1)) {
          setBit(target, position);
        }
      }
      case ALL -> throw new AssertionError("unreachable");
    }
  }

  private void install(
      SelectionForm newForm,
      MemoryOwner newOwner,
      BufferLease newLease,
      MemorySegment newSegment,
      long newSelectedCount) {
    releaseOwned();
    form = newForm;
    owner = newOwner;
    lease = newLease;
    segment = newSegment;
    readOnly = newSegment.asReadOnly();
    selectedCount = newSelectedCount;
    start = 0;
    count = 0;
  }

  /** Releases the owned metadata buffers; the object stays usable in the ALL form. */
  private void releaseOwned() {
    if (lease != null) {
      lease.close();
      lease = null;
      segment = null;
      readOnly = null;
    }
    if (owner != null) {
      owner.close();
      owner = null;
    }
  }

  /** {@code grown} marks the replacement of an owned buffer that was too small. */
  private void allocateOwned(long logicalBytes, boolean grown) {
    long bytes = VectorAllocators.allocationBytes(logicalBytes);
    MemoryOwner newOwner =
        grown
            ? MemoryOwner.allocateGrown(
                VectorAllocators.allocator(), bytes, MemoryPurpose.SELECTION, governor, scope)
            : MemoryOwner.allocate(
                VectorAllocators.allocator(), bytes, MemoryPurpose.SELECTION, governor, scope);
    try {
      lease = newOwner.lease();
      segment = lease.segment();
      readOnly = segment.asReadOnly();
    } catch (RuntimeException | Error failure) {
      if (lease != null) {
        lease.close();
        lease = null;
        segment = null;
      }
      newOwner.close();
      throw failure;
    }
    owner = newOwner;
    VectorAllocators.zero(segment);
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    releaseOwned();
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("selection vector is closed");
    }
  }

  private void restoreReusableDomain() {
    if (reusableDomain >= 0) {
      domainCount = reusableDomain;
    }
  }

  private static void setBit(MemorySegment bitmap, long bitIndex) {
    int byteIndex = (int) (bitIndex >>> 3);
    byte bits = bitmap.get(ValueLayout.JAVA_BYTE, byteIndex);
    bitmap.set(ValueLayout.JAVA_BYTE, byteIndex, (byte) (bits | (1 << (bitIndex & 7))));
  }
}
