package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.List;

/**
 * A read-only native-shaped index over one table key.
 *
 * <p>Native counterpart: {@code Index} in {@code src/include/storage/index/index.h}. The Java
 * contract keeps the same responsibilities while making the read-only boundary explicit: equality
 * and ordered range lookups are functional, while insert/delete/update/finalize/checkpoint are
 * deterministic placeholders that fail before allocating durable state.
 *
 * <p>Lookup methods take a key vector plus position, a caller-owned output array, a result cap, and
 * a visibility predicate. They never construct a Java {@code String}, boxed value, or per-key
 * result record. A null key is a miss. Equal-key offsets are returned in ascending node-offset
 * order; range results are returned in encoded-key-then-offset order.
 *
 * <p>Lifetime: native indexes borrow the open {@link PageFile} and hold no page leases between
 * calls; rebuilt indexes own process-local memory that is released by {@link #close()}. A store
 * closes every index exactly once.
 */
public interface StorageIndex extends AutoCloseable {

  /** The declaration this index was loaded or rebuilt from. */
  IndexInfo info();

  /** Whether this is the table's primary-key index. */
  default boolean isPrimary() {
    return info().primary();
  }

  /** The constraint vocabulary of this index. */
  default IndexConstraintType constraintType() {
    return isPrimary() ? IndexConstraintType.PRIMARY : IndexConstraintType.SECONDARY_NON_UNIQUE;
  }

  /** The definition vocabulary of this index. */
  default IndexDefinitionType definitionType() {
    return info().builtin() ? IndexDefinitionType.BUILTIN : IndexDefinitionType.EXTENSION;
  }

  /** Whether equality lookup is supported. */
  boolean supportsEquality();

  /** Whether ordered range lookup is supported. */
  boolean supportsRange();

  /** The named native storage components, or an empty list for a functional rebuilt index. */
  List<IndexStorageEntry> storageEntries();

  /**
   * Looks up one primary key and returns its visible node offset, or {@code -1} for a miss. A null
   * key never matches. Duplicate visible primary entries are corruption and fail.
   */
  long lookupPrimary(ValueVector keys, int position, Visibility visibility);

  /**
   * Fills {@code out} with up to {@code maxResults} visible offsets for one key and returns the
   * count, or {@code -1} when the index is unavailable. The count can be zero for a miss.
   */
  int lookupAll(ValueVector keys, int position, long[] out, int maxResults, Visibility visibility);

  /**
   * Fills {@code out} with up to {@code maxResults} visible offsets in key-then-offset order.
   *
   * <p>A {@code null} bound vector, or a bound position that is null, is unbounded. A lower bound
   * above the upper bound yields zero rows.
   */
  int scanRange(
      ValueVector lowerBound,
      int lowerPosition,
      boolean lowerInclusive,
      ValueVector upperBound,
      int upperPosition,
      boolean upperInclusive,
      long[] out,
      int maxResults,
      Visibility visibility);

  /** Whether the most recent range scan stopped after filling its cap while more rows remained. */
  default boolean lastRangeTruncated() {
    return false;
  }

  /** The accounting of this index instance. */
  IndexMetrics metrics();

  /** Native insert hook; read-only stage 10 rejects it before any allocation. */
  default InsertState initInsertState(Visibility visibility) {
    throw unsupported("insert state");
  }

  /** Native insert hook; read-only stage 10 rejects it before any allocation. */
  default void insert(ValueVector nodeIds, List<ValueVector> keyVectors, InsertState state) {
    throw unsupported("insert");
  }

  /** Native delete hook; read-only stage 10 rejects it before any allocation. */
  default DeleteState initDeleteState(Visibility visibility) {
    throw unsupported("delete state");
  }

  /** Native delete hook; read-only stage 10 rejects it before any allocation. */
  default void delete(ValueVector nodeIds, DeleteState state) {
    throw unsupported("delete");
  }

  /** Native update hook; read-only stage 10 rejects it before any allocation. */
  default UpdateState initUpdateState(int columnId, Visibility visibility) {
    throw unsupported("update state");
  }

  /** Native update hook; read-only stage 10 rejects it before any allocation. */
  default void update(ValueVector nodeIds, ValueVector property, UpdateState state) {
    throw unsupported("update");
  }

  /** Native checkpoint hook; read-only stage 10 rejects it before touching a file. */
  default void checkpoint() {
    throw unsupported("checkpoint serialization");
  }

  /** Native checkpoint-in-memory hook; read-only stage 10 rejects it. */
  default void checkpointInMemory() {
    throw unsupported("checkpoint-in-memory");
  }

  /** Native checkpoint rollback hook; read-only stage 10 rejects it. */
  default void rollbackCheckpoint() {
    throw unsupported("checkpoint rollback");
  }

  /** Native finalize hook; read-only stage 10 rejects it. */
  default void finalizeIndex() {
    throw unsupported("finalize");
  }

  /** Idempotently releases process-local rebuilt storage. */
  @Override
  default void close() {}

  private static UnsupportedFeatureException unsupported(String operation) {
    return new UnsupportedFeatureException(
        StorageContracts.STORAGE_INDEX,
        operation + " is a read-only placeholder; no durable index state is allocated");
  }

  /** A table visibility predicate applied before an offset is published. */
  @FunctionalInterface
  interface Visibility {
    /** Whether the row at {@code offset} is visible. */
    boolean isVisible(long offset);

    /** A predicate that admits every offset. */
    static Visibility all() {
      return offset -> true;
    }
  }

  /** Native insert-state marker; stage 10 creates none. */
  interface InsertState {}

  /** Native delete-state marker; stage 10 creates none. */
  interface DeleteState {}

  /** Native update-state marker; stage 10 creates none. */
  interface UpdateState {}
}
