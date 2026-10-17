package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import java.lang.foreign.MemorySegment;

/**
 * The packed parent/child slice state of one output batch: the parent selection this batch was
 * produced for plus one owned off-heap int64 prefix-offset buffer with one entry per selected
 * parent and one terminal entry. The children of parent {@code i} occupy the child slice {@code
 * [prefixOffsets[i], prefixOffsets[i + 1])}; {@code prefixOffsets[i] == prefixOffsets[i + 1]} means
 * parent {@code i} produced no children in this batch and consumers skip the zero-length range.
 *
 * <p>Native counterpart: {@code PackedChildSlices} of {@code
 * src/include/common/data_chunk/data_chunk_state.h} (packed multi-parent scan support). The offset
 * buffer has one entry per selected parent plus one terminal entry, and the terminal entry binds to
 * the selected child count - the total number of children the packed output carries, which is
 * generally different from the number of selected parents. The packed output recovers one ordered
 * child slice per selected parent, including empty slices, without duplicating parent values.
 *
 * <p>Ownership: the descriptor owns its off-heap prefix-offset buffer ({@link #close()} releases
 * it, and a batch reset or chunk close closes it through the {@link DataChunkState}) and retains
 * the parent selection authority for the current batch: a snapshot of the validated selection keeps
 * the selection readable even after the caller's own reference closes, and the snapshot closes with
 * the descriptor. Callers hand in a plain {@code long[]} of entries; rejected requests allocate
 * nothing.
 *
 * <p>Lifetime: synchronous batch state ({@code BATCH_LOCAL}); retaining it across a materialization
 * boundary requires an explicit copy attributed by the later operator.
 */
public final class PackedChildSlices implements AutoCloseable {

  /** The selection the descriptor was validated for; identity-checked at publication. */
  private final SelectionVector validatedFor;

  /** The retained parent-selection authority; readable after the caller's reference closes. */
  private final SelectionVector retainedSelection;

  /**
   * The parent selection's form, selected count, and first position at validation time. The
   * retained snapshot shares the parent's representation buffer, so a mid-batch re-morph of that
   * selection (flat single-value install, in-place scratch op) would silently change the content
   * the validated offsets describe; publication rejects a changed form, count, or first position.
   */
  private final SelectionForm validatedForm;

  private final long validatedSelectedCount;
  private final int validatedFirstPosition;

  private final MemoryOwner offsetsOwner;
  private final BufferLease offsetsLease;
  private final MemorySegment prefixOffsets;
  private final int parentCount;
  private final long childCount;
  private boolean closed;

  private PackedChildSlices(
      SelectionVector validatedFor,
      SelectionVector retainedSelection,
      SelectionForm validatedForm,
      long validatedSelectedCount,
      int validatedFirstPosition,
      MemoryOwner offsetsOwner,
      BufferLease offsetsLease,
      MemorySegment prefixOffsets,
      int parentCount,
      long childCount) {
    this.validatedFor = validatedFor;
    this.retainedSelection = retainedSelection;
    this.validatedForm = validatedForm;
    this.validatedSelectedCount = validatedSelectedCount;
    this.validatedFirstPosition = validatedFirstPosition;
    this.offsetsOwner = offsetsOwner;
    this.offsetsLease = offsetsLease;
    this.prefixOffsets = prefixOffsets;
    this.parentCount = parentCount;
    this.childCount = childCount;
  }

  /**
   * Validates the packed-slice invariants and returns a descriptor owning its off-heap
   * prefix-offset buffer: {@code parentCount} (derived as {@code prefixOffsets.length - 1}) must
   * equal the parent selection's selected count, {@code prefixOffsets} must hold {@code parentCount
   * + 1} entries, the first entry must be zero, entries must be monotonic non-decreasing, and the
   * terminal entry must equal {@code childCount}, the total number of selected children this packed
   * output carries. Every violation is rejected with {@link IllegalArgumentException} before any
   * instance or off-heap buffer exists.
   *
   * <p>The parent selection stays the caller's responsibility; only the prefix buffer is owned here
   * and released by {@link #close()}.
   */
  public static PackedChildSlices validate(
      SelectionVector parentSelection,
      long[] prefixOffsets,
      long childCount,
      MemoryGovernor governor,
      MemoryScope scope) {
    if (parentSelection == null) {
      throw new IllegalArgumentException("parentSelection");
    }
    if (parentSelection.isClosed()) {
      throw new IllegalArgumentException("parentSelection is closed");
    }
    if (prefixOffsets == null) {
      throw new IllegalArgumentException("prefixOffsets");
    }
    if (childCount < 0) {
      throw new IllegalArgumentException("negative child count: " + childCount);
    }
    int parentCount = prefixOffsets.length - 1;
    if (parentCount < 0) {
      throw new IllegalArgumentException("prefix offsets need at least the terminal entry");
    }
    if (parentCount != parentSelection.selectedCount()) {
      throw new IllegalArgumentException(
          "parent count "
              + parentCount
              + " does not match the parent selection's selected count "
              + parentSelection.selectedCount());
    }
    if (prefixOffsets[0] != 0) {
      throw new IllegalArgumentException(
          "first packed offset must be zero, got " + prefixOffsets[0]);
    }
    long previous = prefixOffsets[0];
    for (int i = 1; i < prefixOffsets.length; i++) {
      long current = prefixOffsets[i];
      if (current < previous) {
        throw new IllegalArgumentException(
            "packed offsets must be monotonic at " + i + ": " + previous + " > " + current);
      }
      previous = current;
    }
    if (previous != childCount) {
      throw new IllegalArgumentException(
          "terminal packed offset "
              + previous
              + " does not match the selected child count "
              + childCount);
    }
    // Validation is complete: nothing above this line allocated. Everything below is one
    // transaction - a failure at any step releases the offset owner and the snapshot retain
    // created so far. The retained snapshot shares the selection's buffers, so the descriptor
    // keeps parent-selection authority even if the caller closes their own reference during the
    // batch.
    MemoryOwner offsetsOwner = null;
    SelectionVector retained = null;
    BufferLease offsetsLease;
    MemorySegment segment;
    try {
      offsetsOwner =
          MemoryOwner.allocate(
              VectorAllocators.allocator(),
              MemorySizes.roundedAllocationBytes(MemorySizes.checkedMultiply(parentCount + 1L, 8L)),
              MemoryPurpose.OFFSET,
              governor,
              scope);
      retained = parentSelection.retainSnapshot();
      offsetsLease = offsetsOwner.lease();
      segment = offsetsLease.segment();
    } catch (RuntimeException | Error failure) {
      if (retained != null) {
        retained.close();
      }
      if (offsetsOwner != null) {
        offsetsOwner.close();
      }
      throw failure;
    }
    for (int i = 0; i < prefixOffsets.length; i++) {
      segment.setAtIndex(LeLayouts.LONG, i, prefixOffsets[i]);
    }
    return new PackedChildSlices(
        parentSelection,
        retained,
        parentSelection.form(),
        parentSelection.selectedCount(),
        firstPositionOf(parentSelection),
        offsetsOwner,
        offsetsLease,
        segment,
        parentCount,
        childCount);
  }

  /**
   * The retained parent selection this batch was produced for; readable until {@link #close()},
   * independently of the reference the caller validated against.
   */
  public SelectionVector parentSelection() {
    requireOpenParentSelection();
    return retainedSelection;
  }

  /**
   * The owned off-heap int64 prefix-offset buffer; {@code parentCount + 1} little-endian entries.
   * Reading it after {@link #close()} fails through the closed lease arena.
   */
  public MemorySegment prefixOffsets() {
    return prefixOffsets;
  }

  /** The number of selected parents; the prefix buffer holds this many entries plus one. */
  public int parentCount() {
    return parentCount;
  }

  /**
   * The first child position of the slice produced for {@code parentPosition}.
   *
   * @throws IllegalStateException if the parent selection has closed
   * @throws IndexOutOfBoundsException if {@code parentPosition} is outside {@code [0, parentCount)}
   */
  public long parentChildStart(long parentPosition) {
    requireParentPosition(parentPosition);
    return prefixOffsets.getAtIndex(LeLayouts.LONG, parentPosition);
  }

  /**
   * The number of children produced for {@code parentPosition}; zero for parents without children.
   *
   * @throws IllegalStateException if the parent selection has closed
   * @throws IndexOutOfBoundsException if {@code parentPosition} is outside {@code [0, parentCount)}
   */
  public long parentChildCount(long parentPosition) {
    requireParentPosition(parentPosition);
    long start = prefixOffsets.getAtIndex(LeLayouts.LONG, parentPosition);
    long end = prefixOffsets.getAtIndex(LeLayouts.LONG, parentPosition + 1);
    return end - start;
  }

  /**
   * The terminal prefix entry: the total number of children in this packed output.
   *
   * @throws IllegalStateException if the parent selection has closed
   */
  public long childCount() {
    requireOpenParentSelection();
    return prefixOffsets.getAtIndex(LeLayouts.LONG, parentCount);
  }

  /**
   * Releases the owned prefix-offset buffer and the retained parent-selection snapshot, exactly
   * once. The caller's own selection reference stays the caller's responsibility. Accessors
   * afterwards fail deterministically.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    offsetsLease.close();
    offsetsOwner.close();
    retainedSelection.close();
  }

  /**
   * Re-checks the batch invariants at publication time: the descriptor must belong to {@code
   * currentSelection} (the chunk state's live selection) and the offset content must still satisfy
   * the validated invariants against the live selection. Stale slices - a different selection
   * instance, mutated offsets, or a changed selected count - fail before publication.
   */
  void validateConsistency(SelectionVector currentSelection) {
    if (validatedFor != currentSelection) {
      throw new IllegalStateException(
          "packed child slices were validated for a different parent selection");
    }
    // The retained snapshot shares the parent's representation buffer, so a mid-batch re-morph
    // (flat single-value install, in-place conversion) would change the content the validated
    // offsets describe; a changed form or selected count rejects before publication.
    boolean positional =
        validatedForm == SelectionForm.INDEXED
            && currentSelection.form() == SelectionForm.INDEXED
            && validatedSelectedCount > 0;
    if (currentSelection.form() != validatedForm
        || currentSelection.selectedCount() != validatedSelectedCount
        || (positional && currentSelection.positionAt(0) != validatedFirstPosition)) {
      String liveFirst =
          currentSelection.form() == SelectionForm.INDEXED && currentSelection.selectedCount() > 0
              ? Integer.toString(currentSelection.positionAt(0))
              : currentSelection.form().toString();
      throw new IllegalStateException(
          "parent selection changed after the packed child slices were validated: validated "
              + validatedForm
              + "[count "
              + validatedSelectedCount
              + ", first "
              + validatedFirstPosition
              + "], live "
              + currentSelection.form()
              + "[count "
              + currentSelection.selectedCount()
              + ", first "
              + liveFirst
              + "]");
    }
    if (retainedSelection.isClosed()) {
      throw new IllegalStateException(
          "retained parent selection is closed; packed child slices are synchronous batch state");
    }
    long first = prefixOffsets.getAtIndex(LeLayouts.LONG, 0);
    if (first != 0) {
      throw new IllegalStateException("first packed offset must be zero, got " + first);
    }
    long previous = first;
    for (int i = 1; i <= parentCount; i++) {
      long current = prefixOffsets.getAtIndex(LeLayouts.LONG, i);
      if (current < previous) {
        throw new IllegalStateException(
            "packed offsets must be monotonic at " + i + ": " + previous + " > " + current);
      }
      previous = current;
    }
    if (previous != childCount) {
      throw new IllegalStateException(
          "terminal packed offset "
              + previous
              + " does not match the selected child count "
              + childCount);
    }
  }

  /** The first position of an {@code INDEXED} parent, or {@code -1} when not positional. */
  private static int firstPositionOf(SelectionVector selection) {
    return selection.form() == SelectionForm.INDEXED && selection.selectedCount() > 0
        ? selection.positionAt(0)
        : -1;
  }

  private void requireOpenParentSelection() {
    if (closed) {
      throw new IllegalStateException("packed child slices are closed");
    }
    if (retainedSelection.isClosed()) {
      throw new IllegalStateException(
          "retained parent selection is closed; packed child slices are synchronous batch state");
    }
  }

  private void requireParentPosition(long parentPosition) {
    requireOpenParentSelection();
    if (parentPosition < 0 || parentPosition >= parentCount) {
      throw new IndexOutOfBoundsException(
          "parent position " + parentPosition + " outside [0, " + parentCount + ")");
    }
  }
}
