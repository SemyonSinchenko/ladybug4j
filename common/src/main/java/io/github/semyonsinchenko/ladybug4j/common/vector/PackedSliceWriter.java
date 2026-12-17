package io.github.semyonsinchenko.ladybug4j.common.vector;

/**
 * The reusable packed parent/child slice writer of one chunk's {@link DataChunkState}: a packed
 * producer begins a batch's descriptor, writes each served parent's bound-domain position and the
 * prefix offsets into the state's retained buffers, and publishes the descriptor after one
 * validation pass. Buffers grow geometrically under the governor on demand and are kept across
 * batches, so stable-shape packed scans allocate no native memory per batch.
 *
 * <p>{@link #begin(int, int)} uninstalls the chunk's current packed slices, because their buffers
 * are about to be rewritten; a rejected {@link #publish(long)} therefore leaves none installed.
 *
 * <p>Lifetime: one writer per batch state, reused for every batch ({@code BATCH_LOCAL}).
 */
public final class PackedSliceWriter {

  private final DataChunkState state;
  private PackedChildSlices target;
  private int pendingParents = -1;
  private int pendingDomain;

  PackedSliceWriter(DataChunkState state) {
    this.state = state;
  }

  /**
   * Begins a descriptor for {@code parentCount} served parents over the bound domain {@code [0,
   * parentDomain)}; the prefix has {@code parentCount + 1} entries.
   *
   * @throws IllegalArgumentException for negative counts or a domain above the largest supported
   *     vector capacity
   */
  public void begin(int parentCount, int parentDomain) {
    if (parentCount < 0 || parentDomain < 0) {
      throw new IllegalArgumentException(
          "negative packed shape: " + parentCount + " parents over domain " + parentDomain);
    }
    PackedChildSlices.checkParentDomain(parentDomain);
    target = state.packedSlicesForWriting(parentCount);
    pendingParents = parentCount;
    pendingDomain = parentDomain;
  }

  /** Stores the bound-domain position of served parent {@code index}. */
  public void setParentPosition(int index, int position) {
    requireIndex(index, pendingParents);
    target.writePosition(index, position);
  }

  /** Stores prefix entry {@code index}, for {@code index} in {@code [0, parentCount]}. */
  public void setPrefixOffset(int index, long offset) {
    requireIndex(index, pendingParents + 1);
    target.writeOffset(index, offset);
  }

  /**
   * Validates the written descriptor - positions in domain and unique, offsets starting at zero,
   * monotonic, and ending at {@code childCount} - and installs it on the chunk.
   *
   * @throws IllegalStateException if no write was begun
   * @throws IllegalArgumentException naming the violated invariant; nothing is installed
   */
  public void publish(long childCount) {
    if (pendingParents < 0) {
      throw new IllegalStateException("publish without begin");
    }
    int parents = pendingParents;
    pendingParents = -1;
    if (childCount < 0) {
      throw new IllegalArgumentException("negative child count: " + childCount);
    }
    target.publishWritten(parents, childCount, pendingDomain);
    state.installPackedSlices(target);
  }

  /**
   * Writes and installs the one-parent descriptor in which bound position {@code position} owns all
   * {@code childCount} selected children: the same descriptor and checks as {@code begin(1,
   * parentDomain)}, one position, offsets {@code [0, childCount]} and {@code publish(childCount)},
   * without the per-entry passes. A write begun and not published is abandoned.
   *
   * @throws IllegalArgumentException for a negative count or domain, or a position outside the
   *     domain; nothing is installed
   */
  public void publishSingle(int position, int parentDomain, long childCount) {
    if (parentDomain < 0) {
      throw new IllegalArgumentException(
          "negative packed shape: 1 parent over domain " + parentDomain);
    }
    if (childCount < 0) {
      throw new IllegalArgumentException("negative child count: " + childCount);
    }
    PackedChildSlices.checkParentDomain(parentDomain);
    pendingParents = -1;
    target = state.packedSlicesForWriting(1);
    target.publishSingle(position, childCount, parentDomain);
    state.installPackedSlices(target);
  }

  private void requireIndex(int index, int bound) {
    if (pendingParents < 0) {
      throw new IllegalStateException("packed slice write without begin");
    }
    if (index < 0 || index >= bound) {
      throw new IndexOutOfBoundsException("packed entry " + index + " outside [0, " + bound + ")");
    }
  }
}
