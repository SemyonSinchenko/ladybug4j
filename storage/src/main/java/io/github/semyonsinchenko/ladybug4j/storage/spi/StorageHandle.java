package io.github.semyonsinchenko.ladybug4j.storage.spi;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import java.util.List;
import java.util.Map;

/**
 * One opened database's storage: its catalog, the tables the engine scans, and reads.
 *
 * <p>Node groups have the engine's fixed geometry: group {@code g} of a node table covers offsets
 * {@code [g * NODE_GROUP_SIZE, ...)} of {@code NativeFormat}, and a table reports how many groups
 * it has and how many rows each holds.
 *
 * <p>Threading: every method may be called from any thread while the handle is open; tables and the
 * catalog are immutable. Lifetime: from {@link StorageProvider#open} until {@link #close()}, which
 * the engine calls once, after every read ended.
 */
public interface StorageHandle extends AutoCloseable {

  /** The catalog statements bind against; immutable and valid after close. */
  CatalogSnapshot catalog();

  /** The node tables by table ID. */
  Map<Long, NodeTableSource> nodeTables();

  /** The relationship tables by relationship group ID, each group's tables in catalog order. */
  Map<Long, List<RelTableSource>> relTables();

  /**
   * Starts one read: the token every scan and lookup of one execution receives. The engine releases
   * it when the read ends.
   *
   * @throws RuntimeException the provider's failure when the storage changed or cannot be read
   */
  ReadSnapshot beginRead();

  /**
   * The descriptors of the indexes of table {@code tableId} with their current access modes, in
   * declaration order; empty by default, when a provider has none.
   */
  default List<IndexDescriptor> indexDescriptors(long tableId) {
    return List.of();
  }

  /**
   * Checks that the storage did not change since open, after the engine's open-time reads; a no-op
   * by default.
   *
   * @throws RuntimeException the provider's changed-storage failure
   */
  default void requireUnchanged() {}

  /** Releases the storage: files, caches and derived structures; idempotent. */
  @Override
  void close();
}
