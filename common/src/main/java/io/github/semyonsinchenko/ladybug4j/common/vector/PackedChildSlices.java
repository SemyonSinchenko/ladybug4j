package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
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
 * <p>Ownership: the descriptor owns both off-heap buffers and {@link #close()} releases them. A
 * chunk's {@link DataChunkState} owns one reusable descriptor whose buffers grow geometrically
 * under the governor and are retained across batches; producers fill it through the chunk's {@link
 * PackedSliceWriter}, so a stable-shape packed scan allocates no native memory per batch. The
 * {@link #validate} factories build a standalone descriptor from caller arrays - a test convenience
 * whose content {@link DataChunk#setPackedSlices} copies into the state's buffers. Rejected
 * requests allocate nothing.
 *
 * <p>Lifetime: synchronous batch state ({@code BATCH_LOCAL}); retaining it across a materialization
 * boundary requires an explicit copy attributed by the later operator.
 */
public final class PackedChildSlices implements AutoCloseable {

  private static final int MIN_REUSABLE_PARENTS = 16;

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private MemoryOwner positionsOwner;
  private BufferLease positionsLease;
  private MemorySegment parentPositions;
  private MemoryOwner offsetsOwner;
  private BufferLease offsetsLease;
  private MemorySegment prefixOffsets;

  /** The read-only view of {@link #prefixOffsets} that readers get; made once per allocation. */
  private MemorySegment readOnlyOffsets;

  /**
   * Whether the published content passed {@link #invariantViolation} and no writer call changed it
   * since, so {@link #validateConsistency} need not check it again.
   */
  private boolean validated;

  private int parentCount;
  private long childCount;
  private int parentDomain;
  private boolean closed;

  /** Reusable bitset for the duplicate-position check; grows with the largest domain seen. */
  private long[] seenPositions = new long[0];

  private PackedChildSlices(MemoryGovernor governor, MemoryScope scope) {
    this.governor = governor;
    this.scope = scope;
  }

  /** A reusable, empty descriptor for one batch state; buffers are allocated on first use. */
  static PackedChildSlices reusable(MemoryGovernor governor, MemoryScope scope) {
    return new PackedChildSlices(governor, scope);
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
   * Validates the packed-slice invariants and returns a standalone descriptor owning both off-heap
   * buffers: {@code parentCount} positions must lie in {@code [0, parentDomain)} and be unique,
   * {@code prefixOffsets} must hold at least {@code parentCount + 1} entries, the first entry must
   * be zero, entries must be monotonic non-decreasing, and the terminal entry must equal {@code
   * childCount}. Every violation is rejected before any instance or off-heap buffer exists. A test
   * convenience: producers write through {@link PackedSliceWriter}.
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
    checkParentDomain(parentDomain);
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
    // Validation is complete: nothing above this line allocated native memory.
    PackedChildSlices slices = new PackedChildSlices(governor, scope);
    slices.allocateExact(parentCount, false);
    for (int i = 0; i < parentCount; i++) {
      slices.parentPositions.setAtIndex(NativeLayouts.LE_INT, i, parentPositions[i]);
    }
    for (int i = 0; i <= parentCount; i++) {
      slices.prefixOffsets.setAtIndex(NativeLayouts.LE_LONG, i, prefixOffsets[i]);
    }
    slices.parentCount = parentCount;
    slices.childCount = childCount;
    slices.parentDomain = parentDomain;
    slices.validated = true;
    return slices;
  }

  /**
   * Rejects a bound domain larger than any vector can be: the duplicate check sizes a heap bitset
   * from the domain, so an unbounded declared domain would be an unbounded allocation.
   */
  static void checkParentDomain(int parentDomain) {
    if (parentDomain > Limits.MAX_VECTOR_CAPACITY) {
      throw new IllegalArgumentException(
          "parent domain "
              + parentDomain
              + " exceeds the largest vector capacity "
              + Limits.MAX_VECTOR_CAPACITY);
    }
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
    return parentPositions.getAtIndex(NativeLayouts.LE_INT, index);
  }

  /**
   * The off-heap int64 prefix-offset buffer: entries {@code [0, parentCount + 1)} are the published
   * little-endian offsets; a reusable buffer may be longer. The view is read-only: only the writer
   * changes published slices. Reading it after {@link #close()} fails.
   */
  public MemorySegment prefixOffsets() {
    ensureOpen();
    return readOnlyOffsets;
  }

  /**
   * The first child position of the slice produced for {@code index}.
   *
   * @throws IndexOutOfBoundsException if {@code index} is outside {@code [0, parentCount)}
   */
  public long parentChildStart(long index) {
    requireParentIndex(index);
    return prefixOffsets.getAtIndex(NativeLayouts.LE_LONG, index);
  }

  /**
   * The number of children produced for {@code index}; zero for parents without children.
   *
   * @throws IndexOutOfBoundsException if {@code index} is outside {@code [0, parentCount)}
   */
  public long parentChildCount(long index) {
    requireParentIndex(index);
    long start = prefixOffsets.getAtIndex(NativeLayouts.LE_LONG, index);
    long end = prefixOffsets.getAtIndex(NativeLayouts.LE_LONG, index + 1);
    return end - start;
  }

  /** The bound domain the parent positions index into. */
  int parentDomain() {
    ensureOpen();
    return parentDomain;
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
    releaseBuffers();
  }

  /**
   * Re-checks the descriptor invariants at publication time and binds the terminal entry to the
   * output chunk's current child count. Mutated buffers, a duplicated/out-of-domain position, or a
   * stale child count fail before publication; the live selection is deliberately not consulted.
   */
  void validateConsistency(long publishedChildCount) {
    ensureOpen();
    if (!validated) {
      String violation = invariantViolation(parentCount, childCount, parentDomain);
      if (violation != null) {
        throw new IllegalStateException(violation);
      }
      validated = true;
    }
    if (publishedChildCount != childCount) {
      throw new IllegalStateException(
          "packed slices carry "
              + childCount
              + " children but the output publishes "
              + publishedChildCount);
    }
  }

  /** Writer support: grows the reusable buffers to hold {@code parents} served parents. */
  void ensureCapacity(int parents) {
    ensureOpen();
    validated = false;
    long neededOffsets = MemorySizes.checkedMultiply(parents + 1L, 8L);
    long neededPositions = MemorySizes.checkedMultiply(parents, 4L);
    if (prefixOffsets != null
        && prefixOffsets.byteSize() >= neededOffsets
        && (parents == 0
            || (parentPositions != null && parentPositions.byteSize() >= neededPositions))) {
      return;
    }
    boolean replacing = prefixOffsets != null;
    int current = prefixOffsets == null ? 0 : (int) (prefixOffsets.byteSize() >>> 3) - 1;
    int grown =
        (int)
            Math.min(
                Integer.MAX_VALUE - 1L,
                Math.max(parents, Math.max(MIN_REUSABLE_PARENTS, 2L * current)));
    releaseBuffers();
    parentCount = 0;
    childCount = 0;
    allocateExact(grown, replacing);
  }

  /** Writer support: stores served parent {@code index}'s bound-domain position. */
  void writePosition(int index, int position) {
    validated = false;
    parentPositions.setAtIndex(NativeLayouts.LE_INT, index, position);
  }

  /** Writer support: stores prefix entry {@code index}. */
  void writeOffset(int index, long offset) {
    validated = false;
    prefixOffsets.setAtIndex(NativeLayouts.LE_LONG, index, offset);
  }

  /**
   * Writer support: validates the written entries and makes them this descriptor's published
   * content.
   *
   * @throws IllegalArgumentException naming the violated invariant
   */
  void publishWritten(int writtenParents, long writtenChildren, int domain) {
    String violation = invariantViolation(writtenParents, writtenChildren, domain);
    if (violation != null) {
      throw new IllegalArgumentException(violation);
    }
    parentCount = writtenParents;
    childCount = writtenChildren;
    parentDomain = domain;
    validated = true;
  }

  /**
   * Writer support: writes and publishes the one-parent descriptor in which parent {@code position}
   * owns all {@code children} children. One position is unique and its offsets {@code [0,
   * children]} are monotonic by construction, so only the domain check of {@link
   * #invariantViolation} remains; the caller has checked {@code children >= 0}.
   */
  void publishSingle(int position, long children, int domain) {
    if (position < 0 || position >= domain) {
      throw new IllegalArgumentException(
          "parent position " + position + " outside the bound domain [0, " + domain + ")");
    }
    parentPositions.setAtIndex(NativeLayouts.LE_INT, 0, position);
    prefixOffsets.setAtIndex(NativeLayouts.LE_LONG, 0, 0L);
    prefixOffsets.setAtIndex(NativeLayouts.LE_LONG, 1, children);
    parentCount = 1;
    childCount = children;
    parentDomain = domain;
    validated = true;
  }

  /**
   * Checks positions (in domain, unique) and offsets (zero first, monotonic, terminal equals the
   * child count) in one pass each, using the reusable bitset; returns {@code null} when valid and
   * builds a message only on failure.
   */
  private String invariantViolation(int parents, long children, int domain) {
    int words = (int) ((domain + 63L) >>> 6);
    if (seenPositions.length < words) {
      seenPositions = new long[words];
    }
    String violation = null;
    int marked = 0;
    for (; marked < parents; marked++) {
      int position = parentPositions.getAtIndex(NativeLayouts.LE_INT, marked);
      if (position < 0 || position >= domain) {
        violation = "parent position " + position + " outside the bound domain [0, " + domain + ")";
        break;
      }
      long bit = 1L << (position & 63);
      if ((seenPositions[position >>> 6] & bit) != 0) {
        violation = "duplicate parent position " + position;
        break;
      }
      seenPositions[position >>> 6] |= bit;
    }
    // Clear exactly the bits this check set, so the bitset is clean for the next batch.
    for (int i = 0; i < marked; i++) {
      int position = parentPositions.getAtIndex(NativeLayouts.LE_INT, i);
      seenPositions[position >>> 6] &= ~(1L << (position & 63));
    }
    if (violation != null) {
      return violation;
    }
    long first = prefixOffsets.getAtIndex(NativeLayouts.LE_LONG, 0);
    if (first != 0) {
      return "first packed offset must be zero, got " + first;
    }
    long previous = first;
    for (int i = 1; i <= parents; i++) {
      long current = prefixOffsets.getAtIndex(NativeLayouts.LE_LONG, i);
      if (current < previous) {
        return "packed offsets must be monotonic at " + i + ": " + previous + " > " + current;
      }
      previous = current;
    }
    if (previous != children) {
      return "terminal packed offset "
          + previous
          + " does not match the selected child count "
          + children;
    }
    return null;
  }

  /** Allocates buffers for exactly {@code parents} served parents, transactionally. */
  private MemoryOwner allocate(long bytes, boolean grown) {
    return grown
        ? MemoryOwner.allocateGrown(
            VectorAllocators.allocator(), bytes, MemoryPurpose.OFFSET, governor, scope)
        : MemoryOwner.allocate(
            VectorAllocators.allocator(), bytes, MemoryPurpose.OFFSET, governor, scope);
  }

  /** {@code grown} marks the replacement of buffers that were too small. */
  private void allocateExact(int parents, boolean grown) {
    MemoryOwner newPositionsOwner = null;
    BufferLease newPositionsLease = null;
    MemoryOwner newOffsetsOwner = null;
    BufferLease newOffsetsLease = null;
    try {
      if (parents > 0) {
        newPositionsOwner =
            allocate(
                MemorySizes.roundedAllocationBytes(MemorySizes.checkedMultiply(parents, 4L)),
                grown);
        newPositionsLease = newPositionsOwner.lease();
      }
      newOffsetsOwner =
          allocate(
              MemorySizes.roundedAllocationBytes(MemorySizes.checkedMultiply(parents + 1L, 8L)),
              grown);
      newOffsetsLease = newOffsetsOwner.lease();
    } catch (RuntimeException | Error failure) {
      closeQuietly(newPositionsLease, newPositionsOwner);
      closeQuietly(newOffsetsLease, newOffsetsOwner);
      throw failure;
    }
    positionsOwner = newPositionsOwner;
    positionsLease = newPositionsLease;
    parentPositions = newPositionsLease == null ? null : newPositionsLease.segment();
    offsetsOwner = newOffsetsOwner;
    offsetsLease = newOffsetsLease;
    prefixOffsets = newOffsetsLease.segment();
    readOnlyOffsets = prefixOffsets.asReadOnly();
  }

  private void releaseBuffers() {
    closeQuietly(positionsLease, positionsOwner);
    closeQuietly(offsetsLease, offsetsOwner);
    positionsLease = null;
    positionsOwner = null;
    parentPositions = null;
    offsetsLease = null;
    offsetsOwner = null;
    prefixOffsets = null;
    readOnlyOffsets = null;
    validated = false;
  }

  private static void closeQuietly(BufferLease lease, MemoryOwner owner) {
    if (lease != null) {
      lease.close();
    }
    if (owner != null) {
      owner.close();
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
