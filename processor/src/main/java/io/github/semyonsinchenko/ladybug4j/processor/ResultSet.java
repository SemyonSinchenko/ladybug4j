package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import java.util.ArrayList;
import java.util.List;

/**
 * Groups ordered {@link DataChunk}s, multiplicities, and factorization domains for one operator
 * pipeline.
 *
 * <p>Native counterpart: {@code src/include/processor/result/result_set.h}. The result set borrows
 * the {@code common.vector} runtime-hierarchy views and never introduces a second owning batch or
 * column hierarchy: it exposes the exact {@link DataChunk} instances it was given.
 *
 * <p>The in-scope tuple count follows the pinned native responsibility: the selected size of each
 * chunk's factorization domain (the shared selection's selected count in every form) is multiplied
 * across chunks, then by the multiplicity, with checked arithmetic that rejects overflow instead of
 * wrapping. Domains stay separate: counting neither flattens nor duplicates vectors. An empty
 * result set counts zero tuples regardless of multiplicity.
 *
 * <p>Lifetime: the result-set shell lives for one task/worker ({@code WORKER_LOCAL}) and closes
 * every present chunk once; its chunk views live for one batch ({@code BATCH_LOCAL}). {@link
 * #resetForReuse()} restores multiplicity one and resets every chunk to its full-capacity domain
 * without flattening or copying; a smaller row domain is re-declared by the producer.
 */
public final class ResultSet implements AutoCloseable {

  private static final long DEFAULT_MULTIPLICITY = 1;

  private final List<DataChunk> chunks = new ArrayList<>();
  private long multiplicity = DEFAULT_MULTIPLICITY;
  private boolean closed;

  private ResultSet() {}

  /** Creates an empty result set with multiplicity one. */
  public static ResultSet create() {
    return new ResultSet();
  }

  /**
   * Appends {@code chunk} to the ordered grouping. The same instance cannot be added twice.
   *
   * @throws IllegalStateException if the result set has closed
   * @throws IllegalArgumentException for a null or duplicate chunk
   */
  public void addChunk(DataChunk chunk) {
    ensureOpen();
    if (chunk == null) {
      throw new IllegalArgumentException("chunk");
    }
    if (chunk.isClosed()) {
      throw new IllegalArgumentException("cannot add a closed chunk");
    }
    if (chunks.contains(chunk)) {
      throw new IllegalArgumentException("chunk is already added to this result set");
    }
    chunks.add(chunk);
  }

  /** The ordered chunks in their added order; the exact instances, no adapters. */
  public List<DataChunk> chunks() {
    return List.copyOf(chunks);
  }

  /**
   * Replaces the chunk at {@code index} with the current borrow shell of the same pool slot; the
   * result-pool refresh path keeps stored chunk references pointing at the live borrow. The
   * replacement must match the replaced chunk's capacity.
   *
   * @throws IllegalStateException if the result set has closed or the replacement has closed
   * @throws IllegalArgumentException for a null chunk, an unknown index, or a capacity mismatch
   */
  void replaceChunk(int index, DataChunk chunk) {
    ensureOpen();
    if (chunk == null) {
      throw new IllegalArgumentException("chunk");
    }
    if (chunk.isClosed()) {
      throw new IllegalStateException("cannot install a closed chunk");
    }
    if (index < 0 || index >= chunks.size()) {
      throw new IllegalArgumentException("chunk index " + index + " outside the grouping");
    }
    DataChunk previous = chunks.get(index);
    if (previous.capacity() != chunk.capacity()) {
      throw new IllegalArgumentException(
          "replacement chunk capacity "
              + chunk.capacity()
              + " does not match the grouped chunk capacity "
              + previous.capacity());
    }
    chunks.set(index, chunk);
  }

  /** The positive tuple multiplicity; defaults to one. */
  public long multiplicity() {
    return multiplicity;
  }

  /**
   * Sets the positive tuple multiplicity.
   *
   * @throws IllegalArgumentException if {@code multiplicity} is below one
   */
  public void setMultiplicity(long multiplicity) {
    if (multiplicity < 1) {
      throw new IllegalArgumentException("multiplicity must be positive, got " + multiplicity);
    }
    this.multiplicity = multiplicity;
  }

  /**
   * The in-scope tuple count: the product of the selected domain sizes of the chunks at {@code
   * dataChunkPositionsInScope}, times the multiplicity, in checked arithmetic. This is the pinned
   * native responsibility ({@code ResultSet.getNumTuples(dataChunksPosInScope)}): callers that read
   * several chunks must always pass the set of chunk positions in scope, because a projection does
   * not remove chunks from the result set.
   *
   * @throws IllegalStateException if the result set or a chunk has closed
   * @throws IllegalArgumentException if the scope is empty, contains a duplicate, or names a
   *     position outside the result set
   * @throws ArithmeticException if the product or multiplication overflows; it never wraps
   */
  public long tupleCount(int[] dataChunkPositionsInScope) {
    ensureOpen();
    if (dataChunkPositionsInScope == null) {
      throw new IllegalArgumentException("dataChunkPositionsInScope");
    }
    if (dataChunkPositionsInScope.length == 0) {
      // The pinned native path asserts a non-empty scope; an empty one is a caller defect.
      throw new IllegalArgumentException("the in-scope chunk position set must not be empty");
    }
    long product = 1;
    boolean[] seen = new boolean[chunks.size()];
    for (int position : dataChunkPositionsInScope) {
      if (position < 0 || position >= chunks.size()) {
        throw new IllegalArgumentException(
            "chunk position " + position + " outside [0, " + chunks.size() + ")");
      }
      if (seen[position]) {
        throw new IllegalArgumentException("duplicate chunk position " + position);
      }
      seen[position] = true;
      long factor = chunks.get(position).state().selection().selectedCount();
      product = MemorySizes.checkedMultiply(product, factor);
    }
    return MemorySizes.checkedMultiply(product, multiplicity);
  }

  /**
   * The tuple count over every chunk in the result set: the degenerate full scope of {@link
   * #tupleCount(int[])}. An empty result set contributes zero regardless of multiplicity.
   *
   * @throws IllegalStateException if the result set or a chunk has closed
   * @throws ArithmeticException if the product or multiplication overflows; it never wraps
   */
  public long tupleCount() {
    ensureOpen();
    if (chunks.isEmpty()) {
      return 0;
    }
    int[] allPositions = new int[chunks.size()];
    for (int i = 0; i < allPositions.length; i++) {
      allPositions[i] = i;
    }
    return tupleCount(allPositions);
  }

  /**
   * Restores the reuse state: every present chunk is reset to its full-capacity row domain
   * (clearing selections, flatness, packed slices, validity tails, and auxiliary cursors), and the
   * multiplicity returns to one. No domain is flattened or copied.
   *
   * @throws IllegalStateException if the result set or a chunk has closed
   */
  public void resetForReuse() {
    ensureOpen();
    for (DataChunk chunk : chunks) {
      chunk.reset(chunk.capacity());
    }
    multiplicity = DEFAULT_MULTIPLICITY;
  }

  /** Closes every present chunk once, in added order; idempotent. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (DataChunk chunk : chunks) {
      chunk.close();
    }
  }

  /**
   * Closes the result set and every chunk but those of {@code kept}, which stay open for their
   * owner, a statement's retained chunk set (change 135.9). Idempotent.
   */
  void closeExcept(java.util.Collection<DataChunk> kept) {
    if (closed) {
      return;
    }
    closed = true;
    for (DataChunk chunk : chunks) {
      if (!kept.contains(chunk)) {
        chunk.close();
      }
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("result set is closed");
    }
  }
}
