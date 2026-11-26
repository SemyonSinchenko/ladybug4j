package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.processor.StorageView;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;

/**
 * Storage for processor and query tests without native database files: the {@link StorageView} of
 * in-memory tables, which the physical mapper and every scan, extend, and lookup operator read
 * exactly as they read native tables, plus read-only transactions over the {@link QuiescentFile}
 * that execution requires. In-memory scans accept that transaction's snapshot and read no file.
 */
public final class InMemoryStorage {

  private final InMemoryTables tables;
  private final StorageView view;

  private InMemoryStorage(InMemoryTables tables, StorageView view) {
    this.tables = tables;
    this.view = view;
  }

  private InMemoryStorage(InMemoryTables tables) {
    this(
        tables,
        new StorageView(tables.catalog().catalog(), tables.nodeTables(), tables.relTables()));
  }

  /**
   * This storage with the temporal adjacencies {@code store} (change 149), which the caller opens
   * and closes; the mapper plans them when the store is enabled, and extends build and read them as
   * over a database.
   */
  public InMemoryStorage withTemporalAdjacency(TemporalAdjacencyStore store) {
    return new InMemoryStorage(tables, view.withTemporalAdjacency(store));
  }

  /** Storage over {@code tables}. */
  public static InMemoryStorage of(InMemoryTables tables) {
    return new InMemoryStorage(tables);
  }

  /** The tables, for test-side statistics. */
  public InMemoryTables tables() {
    return tables;
  }

  /** The catalog snapshot statements bind against. */
  public CatalogSnapshot catalog() {
    return tables.catalog();
  }

  /** The view a physical plan is mapped over. */
  public StorageView view() {
    return view;
  }

  /** A new read-only transaction for one execution; the caller closes it. */
  public Transaction transaction() {
    return QuiescentFile.transaction();
  }
}
