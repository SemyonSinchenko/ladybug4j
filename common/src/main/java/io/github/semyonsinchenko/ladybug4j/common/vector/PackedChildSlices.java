package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;

/**
 * The packed parent/child slice state of one output batch: one ordered parent-position per served
 * parent plus one owned off-heap int64 prefix-offset buffer with one entry per parent and one
 * terminal entry. The children of parent {@code i} occupy the child slice {@code [prefixOffsets[i],
 * prefixOffsets[i + 1])}; {@code prefixOffsets[i] == prefixOffsets[i + 1]} means parent {@code i}
 * produced no children in this batch and consumers skip the zero-length range.
 *
 * <p>Parent positions are positions in the caller's bound domain, in serving order. Native packed
 * serving order is ascending node offset, which need not match the bound selection's position
 * order, so the descriptor owns an ordered position buffer instead of borrowing a {@link
 * SelectionVector}. Positions must be in-domain and unique; the descriptor never compares itself to
 * the output child selection.
 *
 * <p>Native counterpart: {@code PackedChildSlices} of {@code
 * src/include/common/data_chunk/data_chunk_state.h} (packed multi-parent scan support). The offset
 * buffer has one entry per served parent plus one terminal entry, and the terminal entry binds to
 * the selected child count - the total number of children the packed output carries, which is
 * generally different from the number of served parents.
 *
 * <p>Ownership: the descriptor owns both off-heap buffers ({@link #close()} releases them, and a
 * batch reset or chunk close closes it through the {@link DataChunkState}). Callers hand in
 * reusable scratch arrays plus their live counts; rejected requests allocate nothing.
 *
 * <p>Lifetime: synchronous batch state ({@code BATCH_LOCAL}); retaining it across a materialization
 * boundary requires an explicit copy attributed by the later operator.
 */
public final class PackedChildSlices implements AutoCloseable {

  private final MemoryOwner positionsOwner;
  private final BufferLease positionsLease;
  private final MemorySegment parentPositions;
  private final MemoryOwner offsetsOwner;
  private final BufferLease offsetsLease;
  private final MemorySegment prefixOffsets;
  private final int parentCount;
  private final long childCount;
  private final int parentDomain;
  private boolean closed;

  private PackedChildSlices(
      MemoryOwner positionsOwner,
      BufferLease positionsLease,
      MemorySegment parentPositions,
      MemoryOwner offsetsOwner,
      BufferLease offsetsLease,
      MemorySegment prefixOffsets,
      int parentCount,
      long childCount,
      int parentDomain) {
    this.positionsOwner = positionsOwner;
    this.positionsLease = positionsLease;
    this.parentPositions = parentPositions;
    this.offsetsOwner = offsetsOwner;
    this.offsetsLease = offsetsLease;
    this.prefixOffsets = prefixOffsets;
    this.parentCount = parentCount;
    this.childCount = childCount;
    this.parentDomain = parentDomain;
  }

  /** Convenience overload for exact parent-position and prefix-offset arrays. */
  public static PackedChildSlices validate(
      int[] parentPositions,
      long[] prefixOffsets,
      long childCount,
      int parentDomain,
      MemoryGovernor governor,
      MemoryScope scope) {
    return validate(
        parentPositions,
        parentPositions == null ? 0 : parentPositions.length,
        prefixOffsets,
        childCount,
        parentDomain,
        governor,
        scope);
  }

  /**
   * Validates the packed-slice invariants and returns a descriptor owning both off-heap buffers:
   * {@code parentCount} positions must lie in {@code [0, parentDomain)} and be unique, {@code
   * prefixOffsets} must hold at least {@code parentCount + 1} entries, the first entry must be
   * zero, entries must be monotonic non-decreasing, and the terminal entry must equal {@code
   * childCount}. Every violation is rejected before any instance or off-heap buffer exists.
   *
   * <p>The caller's scratch arrays stay the caller's responsibility; the descriptor copies the live
   * entries into its own buffers.
   */
  public static PackedChildSlices validate(
      int[] parentPositions,
      int parentCount,
      long[] prefixOffsets,
      long childCount,
      int parentDomain,
      MemoryGovernor governor,
      MemoryScope scope) {
    if (parentPositions == null) {
      throw new IllegalArgumentException("parentPositions");
    }
    if (prefixOffsets == null) {
      throw new IllegalArgumentException("prefixOffsets");
    }
    if (parentCount < 0 || parentCount > parentPositions.length) {
      throw new IllegalArgumentException(
          "parent count "
              + parentCount
              + " outside the position array length "
              + parentPositions.length);
    }
    if (childCount < 0) {
      throw new IllegalArgumentException("negative child count: " + childCount);
    }
    if (parentDomain < 0) {
      throw new IllegalArgumentException("negative parent domain: " + parentDomain);
    }
    if (prefixOffsets.length < parentCount + 1) {
      throw new IllegalArgumentException(
          "prefix offsets need " + (parentCount + 1) + " entries, got " + prefixOffsets.length);
    }
    int[] sorted = Arrays.copyOf(parentPositions, parentCount);
    Arrays.sort(sorted);
    for (int i = 0; i < parentCount; i++) {
      int position = sorted[i];
      if (position < 0 || position >= parentDomain) {
        throw new IllegalArgumentException(
            "parent position " + position + " outside the bound domain [0, " + parentDomain + ")");
      }
      if (i > 0 && position == sorted[i - 1]) {
        throw new IllegalArgumentException("duplicate parent position " + position);
      }
    }
    if (prefixOffsets[0] != 0) {
      throw new IllegalArgumentException(
          "first packed offset must be zero, got " + prefixOffsets[0]);
    }
    long previous = prefixOffsets[0];
    for (int i = 1; i <= parentCount; i++) {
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
    // Validation is complete: nothing above this line allocated native memory. Everything below
    // is one transaction - a failure at any step releases the buffers created so far.
    MemoryOwner positionsOwner = null;
    BufferLease positionsLease = null;
    MemorySegment positionsSegment = null;
    MemoryOwner offsetsOwner = null;
    BufferLease offsetsLease = null;
    MemorySegment offsetsSegment = null;
    try {
      if (parentCount > 0) {
        positionsOwner =
            MemoryOwner.allocate(
                VectorAllocators.allocator(),
                MemorySizes.roundedAllocationBytes(MemorySizes.checkedMultiply(parentCount, 4L)),
                MemoryPurpose.OFFSET,
                governor,
                scope);
        positionsLease = positionsOwner.lease();
        positionsSegment = positionsLease.segment();
      }
      offsetsOwner =
          MemoryOwner.allocate(
              VectorAllocators.allocator(),
              MemorySizes.roundedAllocationBytes(MemorySizes.checkedMultiply(parentCount + 1L, 8L)),
              MemoryPurpose.OFFSET,
              governor,
              scope);
      offsetsLease = offsetsOwner.lease();
      offsetsSegment = offsetsLease.segment();
    } catch (RuntimeException | Error failure) {
      if (positionsLease != null) {
        positionsLease.close();
      }
      if (positionsOwner != null) {
        positionsOwner.close();
      }
      if (offsetsLease != null) {
        offsetsLease.close();
      }
      if (offsetsOwner != null) {
        offsetsOwner.close();
      }
      throw failure;
    }
    for (int i = 0; i < parentCount; i++) {
      positionsSegment.setAtIndex(LeLayouts.INT, i, parentPositions[i]);
    }
    for (int i = 0; i <= parentCount; i++) {
      offsetsSegment.setAtIndex(LeLayouts.LONG, i, prefixOffsets[i]);
    }
    return new PackedChildSlices(
        positionsOwner,
        positionsLease,
        positionsSegment,
        offsetsOwner,
        offsetsLease,
        offsetsSegment,
        parentCount,
        childCount,
        parentDomain);
  }

  /** The number of served parents; the prefix buffer holds this many entries plus one. */
  public int parentCount() {
    ensureOpen();
    return parentCount;
  }

  /** The bound-domain position of the served parent at {@code index}. */
  public int parentPosition(int index) {
    ensureOpen();
    if (index < 0 || index >= parentCount) {
      throw new IndexOutOfBoundsException(
          "parent index " + index + " outside [0, " + parentCount + ")");
    }
    return parentPositions.getAtIndex(LeLayouts.INT, index);
  }

  /**
   * The owned off-heap int64 prefix-offset buffer; {@code parentCount + 1} little-endian entries.
   * Reading it after {@link #close()} fails through the closed lease arena.
   */
  public MemorySegment prefixOffsets() {
    ensureOpen();
    return prefixOffsets;
  }

  /**
   * The first child position of the slice produced for {@code index}.
   *
   * @throws IndexOutOfBoundsException if {@code index} is outside {@code [0, parentCount)}
   */
  public long parentChildStart(long index) {
    requireParentIndex(index);
    return prefixOffsets.getAtIndex(LeLayouts.LONG, index);
  }

  /**
   * The number of children produced for {@code index}; zero for parents without children.
   *
   * @throws IndexOutOfBoundsException if {@code index} is outside {@code [0, parentCount)}
   */
  public long parentChildCount(long index) {
    requireParentIndex(index);
    long start = prefixOffsets.getAtIndex(LeLayouts.LONG, index);
    long end = prefixOffsets.getAtIndex(LeLayouts.LONG, index + 1);
    return end - start;
  }

  /** The terminal prefix entry: the total number of children in this packed output. */
  public long childCount() {
    ensureOpen();
    return childCount;
  }

  /** Releases both owned buffers exactly once. Accessors afterwards fail deterministically. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    if (positionsLease != null) {
      positionsLease.close();
    }
    if (positionsOwner != null) {
      positionsOwner.close();
    }
    offsetsLease.close();
    offsetsOwner.close();
  }

  /**
   * Re-checks the descriptor invariants at publication time and binds the terminal entry to the
   * output chunk's current child count. Mutated buffers, a duplicated/out-of-domain position, or a
   * stale child count fail before publication; the live selection is deliberately not consulted.
   */
  void validateConsistency(long publishedChildCount) {
    ensureOpen();
    int[] seen = new int[parentCount];
    for (int i = 0; i < parentCount; i++) {
      seen[i] = parentPositions.getAtIndex(LeLayouts.INT, i);
    }
    Arrays.sort(seen);
    for (int i = 0; i < parentCount; i++) {
      int position = seen[i];
      if (position < 0 || position >= parentDomain) {
        throw new IllegalStateException(
            "parent position " + position + " outside the bound domain [0, " + parentDomain + ")");
      }
      if (i > 0 && position == seen[i - 1]) {
        throw new IllegalStateException("duplicate parent position " + position);
      }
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
              + " does not match the descriptor child count "
              + childCount);
    }
    if (publishedChildCount != childCount) {
      throw new IllegalStateException(
          "packed slices carry "
              + childCount
              + " children but the output publishes "
              + publishedChildCount);
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("packed child slices are closed");
    }
  }

  private void requireParentIndex(long index) {
    ensureOpen();
    if (index < 0 || index >= parentCount) {
      throw new IndexOutOfBoundsException(
          "parent index " + index + " outside [0, " + parentCount + ")");
    }
  }
}
