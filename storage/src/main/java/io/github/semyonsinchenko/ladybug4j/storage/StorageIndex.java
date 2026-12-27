package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexConstraintType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexDefinitionType;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import java.util.List;

/**
 * A read-only native-shaped index over one table key.
 *
 * <p>Native counterpart: {@code Index} in {@code src/include/storage/index/index.h}. The Java
 * contract keeps the same responsibilities while making the read-only boundary explicit: equality
 * and ordered range lookups are functional, while insert/delete/update/finalize/checkpoint are
 * deterministic placeholders that fail before allocating durable state.
 *
 * <p>Lookup methods take a key vector plus position, a caller-owned output array, a result cap, a
 * visibility predicate, and a worker-local {@link IndexReadContext}. They never construct a Java
 * {@code String}, boxed value, per-key array, or per-key result record: probe keys, pages, and
 * traversal state live in the context. A null key is a miss. Equal-key offsets are returned in
 * ascending node-offset order; range results are returned in encoded-key-then-offset order. When a
 * cap cuts off further visible rows the call returns the cap and {@link
 * IndexReadContext#truncated()} reports it.
 *
 * <p>A published index is immutable and may be read by several workers concurrently, each with its
 * own context.
 *
 * <p>Lifetime: an index obtained from {@link IndexStore} is borrowed; the store's slot owns it and
 * releases it exactly once when the store closes, after which reads fail with {@link
 * IllegalStateException}. Native indexes borrow the open {@link PageFile} and hold no page leases
 * between calls; rebuilt indexes own process-local memory.
 */
public interface StorageIndex {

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
  long lookupPrimary(
      ValueVector keys, int position, Visibility visibility, IndexReadContext context);

  /**
   * Fills {@code out} with up to {@code maxResults} visible offsets for one key and returns the
   * count; zero is a miss.
   */
  int lookupAll(
      ValueVector keys,
      int position,
      long[] out,
      int maxResults,
      Visibility visibility,
      IndexReadContext context);

  /**
   * Fills {@code out} with up to {@code maxResults} visible offsets in key-then-offset order.
   *
   * <p>A {@code null} bound vector is unbounded. A present bound whose value is null admits no row,
   * as in native {@code ArtPrimaryKeyIndex::rangeScan}, and a negative bound position is rejected.
   * A lower bound above the upper bound yields zero rows.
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
      Visibility visibility,
      IndexReadContext context);

  /**
   * An immutable snapshot of this index instance's load or rebuild accounting and access mode. The
   * slot is the single writer; per-read counters are recorded in the caller's {@link
   * IndexReadContext#metrics()}.
   */
  IndexMetrics.Snapshot metrics();

  /** Native insert hook; the read-only engine rejects it before any allocation. */
  default InsertState initInsertState(Visibility visibility) {
    throw unsupported("insert state");
  }

  /** Native insert hook; the read-only engine rejects it before any allocation. */
  default void insert(ValueVector nodeIds, List<ValueVector> keyVectors, InsertState state) {
    throw unsupported("insert");
  }

  /** Native delete hook; the read-only engine rejects it before any allocation. */
  default DeleteState initDeleteState(Visibility visibility) {
    throw unsupported("delete state");
  }

  /** Native delete hook; the read-only engine rejects it before any allocation. */
  default void delete(ValueVector nodeIds, DeleteState state) {
    throw unsupported("delete");
  }

  /** Native update hook; the read-only engine rejects it before any allocation. */
  default UpdateState initUpdateState(int columnId, Visibility visibility) {
    throw unsupported("update state");
  }

  /** Native update hook; the read-only engine rejects it before any allocation. */
  default void update(ValueVector nodeIds, ValueVector property, UpdateState state) {
    throw unsupported("update");
  }

  /** Native checkpoint hook; the read-only engine rejects it before touching a file. */
  default void checkpoint() {
    throw unsupported("checkpoint serialization");
  }

  /** Native checkpoint-in-memory hook; the read-only engine rejects it. */
  default void checkpointInMemory() {
    throw unsupported("checkpoint-in-memory");
  }

  /** Native checkpoint rollback hook; the read-only engine rejects it. */
  default void rollbackCheckpoint() {
    throw unsupported("checkpoint rollback");
  }

  /** Native finalize hook; the read-only engine rejects it. */
  default void finalizeIndex() {
    throw unsupported("finalize");
  }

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

  /** Native insert-state marker; the read-only engine creates none. */
  interface InsertState {}

  /** Native delete-state marker; the read-only engine creates none. */
  interface DeleteState {}

  /** Native update-state marker; the read-only engine creates none. */
  interface UpdateState {}
}
