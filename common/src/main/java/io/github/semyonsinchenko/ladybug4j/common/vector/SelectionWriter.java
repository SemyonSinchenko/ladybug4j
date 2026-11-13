package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import java.lang.foreign.MemorySegment;

/**
 * The in-place selection writer of one chunk's {@link DataChunkState}: a filter reads the chunk's
 * current selection, of any form, writes the surviving positions into the state's spare scratch
 * buffer, and publishes them as the chunk's new selection. The state keeps two scratch selections,
 * so the current selection stays readable until publication; steady-state refinement reuses both
 * buffers and allocates nothing.
 *
 * <p>Protocol: {@link #beginIndexed(int, int)} or {@link #beginBitmask(int)} returns the writable
 * spare buffer for a row domain; the caller writes little-endian int32 positions or LSB-first int64
 * words into it; {@link #publishIndexed(int)} or {@link #publishBitmask()} validates the written
 * representation in one pass and installs it; {@link #publishTrusted(int)} installs indexed
 * positions that a generated kernel loop wrote strictly ascending and inside the row domain by
 * construction, without the per-position pass, except in the {@link
 * SegmentLifetimeMode#CHECKED_LEASE} mode, where it validates exactly as {@link
 * #publishIndexed(int)} does. Indexed positions must be strictly ascending and inside the row
 * domain; bitmask bits at or above the domain are cleared at publication, so a writer may store
 * whole words without tail masking. A rejected publication leaves the previously published
 * selection installed and observable, and ends the write.
 *
 * <p>Publication also sets an unflat chunk's row count to the selected count, matching the
 * publication invariant. Caller-installed selections are only read, never written or closed.
 *
 * <p>Lifetime: one writer per batch state, reused for every batch ({@code BATCH_LOCAL}); one thread
 * writes at a time.
 */
public final class SelectionWriter {

  private final DataChunkState state;
  private final boolean checked;
  private SelectionForm pendingForm;
  private int pendingDomain;
  private int pendingCapacity;
  private MemorySegment pendingBuffer;

  SelectionWriter(DataChunkState state, boolean checked) {
    this.state = state;
    this.checked = checked;
  }

  /**
   * Begins an {@code INDEXED} selection of at most {@code maxCount} positions over rows {@code [0,
   * rowDomain)} and returns the writable buffer; position {@code i} goes at byte {@code 4 * i},
   * little-endian.
   *
   * @throws IllegalArgumentException if {@code rowDomain} exceeds the batch capacity or {@code
   *     maxCount} exceeds {@code rowDomain}
   */
  public MemorySegment beginIndexed(int rowDomain, int maxCount) {
    checkDomain(rowDomain);
    if (maxCount < 0 || maxCount > rowDomain) {
      throw new IllegalArgumentException(
          "indexed capacity " + maxCount + " outside the row domain [0, " + rowDomain + "]");
    }
    return begin(SelectionForm.INDEXED, rowDomain, maxCount);
  }

  /**
   * Begins a {@code BITMASK} selection over rows {@code [0, rowDomain)} and returns the writable
   * buffer, zeroed: domain bit {@code i} is bit {@code i & 63} of the little-endian word at byte
   * {@code 8 * (i >>> 6)}. The buffer holds whole words; bits beyond the domain may be written and
   * are cleared at publication.
   *
   * @throws IllegalArgumentException if {@code rowDomain} exceeds the batch capacity
   */
  public MemorySegment beginBitmask(int rowDomain) {
    checkDomain(rowDomain);
    MemorySegment buffer = begin(SelectionForm.BITMASK, rowDomain, rowDomain);
    long words = (rowDomain + 63L) >>> 6;
    for (long word = 0; word < words; word++) {
      buffer.set(NativeLayouts.LE_LONG, word << 3, 0L);
    }
    return buffer;
  }

  /**
   * Validates the first {@code count} written positions - strictly ascending, inside the row
   * domain, and within the begun capacity - and installs them as the chunk's selection.
   *
   * @throws IllegalStateException if no indexed write was begun
   * @throws IllegalArgumentException if the written positions are invalid; the previous selection
   *     stays installed
   */
  public void publishIndexed(int count) {
    MemorySegment buffer = takePending(SelectionForm.INDEXED);
    checkCount(count);
    validatePositions(buffer, count);
    state.installWrittenSelection(SelectionForm.INDEXED, count, pendingDomain);
  }

  /**
   * Installs the first {@code count} written positions as the chunk's selection without
   * revalidating each position. Only a generated kernel loop that writes each position of its
   * ascending iteration at most once, inside the row domain, may call it; every other writer uses
   * {@link #publishIndexed(int)}. The count is still checked against the begun capacity, and in the
   * {@link SegmentLifetimeMode#CHECKED_LEASE} mode the positions are validated as {@link
   * #publishIndexed(int)} validates them.
   *
   * @throws IllegalStateException if no indexed write was begun
   * @throws IllegalArgumentException if the count exceeds the begun capacity, or, in the checked
   *     mode, the written positions are invalid; the previous selection stays installed
   */
  public void publishTrusted(int count) {
    MemorySegment buffer = takePending(SelectionForm.INDEXED);
    checkCount(count);
    if (checked) {
      validatePositions(buffer, count);
    }
    state.installWrittenSelection(SelectionForm.INDEXED, count, pendingDomain);
  }

  private void checkCount(int count) {
    if (count < 0 || count > pendingCapacity) {
      throw new IllegalArgumentException(
          "written count " + count + " exceeds the begun capacity " + pendingCapacity);
    }
  }

  private void validatePositions(MemorySegment buffer, int count) {
    int previous = -1;
    for (int i = 0; i < count; i++) {
      int position = buffer.get(NativeLayouts.LE_INT, (long) i << 2);
      if (position <= previous || position >= pendingDomain) {
        throw invalidPosition(i, previous, position);
      }
      previous = position;
    }
  }

  /**
   * Clears every written bit at or above the row domain, counts the selected positions, and
   * installs the bitmask as the chunk's selection.
   *
   * @throws IllegalStateException if no bitmask write was begun
   */
  public void publishBitmask() {
    MemorySegment buffer = takePending(SelectionForm.BITMASK);
    long words = (pendingDomain + 63L) >>> 6;
    int tailBits = pendingDomain & 63;
    if (tailBits != 0) {
      long last = (words - 1) << 3;
      buffer.set(
          NativeLayouts.LE_LONG,
          last,
          buffer.get(NativeLayouts.LE_LONG, last) & ((1L << tailBits) - 1));
    }
    long selected = 0;
    for (long word = 0; word < words; word++) {
      selected += Long.bitCount(buffer.get(NativeLayouts.LE_LONG, word << 3));
    }
    // Words past the domain belong to the scratch buffer, not the selection: keep them zero so
    // whole-buffer readers see no stale bits.
    long storedWords = buffer.byteSize() >>> 3;
    for (long word = words; word < storedWords; word++) {
      buffer.set(NativeLayouts.LE_LONG, word << 3, 0L);
    }
    state.installWrittenSelection(SelectionForm.BITMASK, selected, pendingDomain);
  }

  private MemorySegment begin(SelectionForm form, int rowDomain, int capacity) {
    MemorySegment buffer = state.spareScratchBuffer();
    pendingForm = form;
    pendingDomain = rowDomain;
    pendingCapacity = capacity;
    pendingBuffer = buffer;
    return buffer;
  }

  private MemorySegment takePending(SelectionForm form) {
    if (pendingForm != form) {
      throw new IllegalStateException(
          "publish" + form + " without a matching begin; pending write: " + pendingForm);
    }
    MemorySegment buffer = pendingBuffer;
    pendingForm = null;
    pendingBuffer = null;
    return buffer;
  }

  private void checkDomain(int rowDomain) {
    if (rowDomain < 0 || rowDomain > state.capacity()) {
      throw new IllegalArgumentException(
          "row domain " + rowDomain + " outside the batch capacity [0, " + state.capacity() + "]");
    }
  }

  private IllegalArgumentException invalidPosition(int index, int previous, int position) {
    if (position >= pendingDomain || position < 0) {
      return new IllegalArgumentException(
          "written position "
              + position
              + " at index "
              + index
              + " outside the row domain [0, "
              + pendingDomain
              + ")");
    }
    return new IllegalArgumentException(
        "written positions must be strictly ascending at index "
            + index
            + ": "
            + previous
            + " >= "
            + position);
  }
}
