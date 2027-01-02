package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.StatisticsProvider;
import io.github.semyonsinchenko.ladybug4j.storage.BufferManager;
import io.github.semyonsinchenko.ladybug4j.storage.CatalogReader;
import io.github.semyonsinchenko.ladybug4j.storage.DatabaseHeader;
import io.github.semyonsinchenko.ladybug4j.storage.IndexStore;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadataReader;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageHandle;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The native provider's handle of one opened Ladybug v49 database file: the page file, its page
 * cache, the decoded catalog and storage metadata, every node table and relationship group, the
 * index store and the planner statistics collector.
 *
 * <p>Open order: the file (pending-artifact refusal and fingerprint baseline first), the page cache
 * (the {@code PAGE_CACHE} pool's evictor), the header, catalog and storage metadata, the tables,
 * the index store (a {@code DERIVED} evictor under the {@code rebuilt indexes} holder) and the
 * statistics collector (under the {@code planner statistics} holder). A failure closes what was
 * opened.
 *
 * <p>Lifetime: the database's; {@link #close()} closes the index store, the page cache and the
 * file, in that order.
 */
final class NativeStorage implements StorageHandle, StatisticsProvider {

  private final PageFile file;
  private final BufferManager pageCache;
  private final CatalogSnapshot catalog;
  private final Map<Long, NodeTable> nodeTables;
  private final Map<Long, RelGroup> relGroups;
  private final Map<Long, NodeTableSource> nodeSources;
  private final Map<Long, List<RelTableSource>> relSources;
  private final IndexStore indexes;
  private final PlannerStatisticsCollector statistics;
  private boolean closed;

  private NativeStorage(
      PageFile file,
      BufferManager pageCache,
      CatalogSnapshot catalog,
      Map<Long, NodeTable> nodeTables,
      Map<Long, RelGroup> relGroups,
      IndexStore indexes,
      PlannerStatisticsCollector statistics) {
    this.file = file;
    this.pageCache = pageCache;
    this.catalog = catalog;
    this.nodeTables = nodeTables;
    this.relGroups = relGroups;
    this.nodeSources = Map.copyOf(nodeTables);
    Map<Long, List<RelTableSource>> relations = new LinkedHashMap<>();
    for (Map.Entry<Long, RelGroup> group : relGroups.entrySet()) {
      relations.put(group.getKey(), List.copyOf(group.getValue().tables()));
    }
    this.relSources = Map.copyOf(relations);
    this.indexes = indexes;
    this.statistics = statistics;
  }

  /**
   * Opens {@code location} through the context's byte source under {@code settings}; see the class
   * comment for the order.
   */
  static NativeStorage open(
      String location, EngineStorageContext context, NativeSettings settings) {
    PageFile file = null;
    BufferManager pageCache = null;
    IndexStore indexes = null;
    try {
      file = PageFile.open(context.byteSource(location), location);
      if (settings.exclusiveReads()) {
        file.useExclusiveReads();
      }
      pageCache = new BufferManager(file, context.memory());
      context.memory().registerEvictor(MemoryPool.PAGE_CACHE, pageCache);
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      CatalogSnapshot snapshot = CatalogReader.readSnapshot(file, header);
      Catalog catalog = snapshot.catalog();
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      Map<Long, Long> nodeRows = new LinkedHashMap<>();
      Map<Long, NodeTable> nodeTables = new LinkedHashMap<>();
      for (StorageMetadata.NodeTableStorage table : metadata.nodeTables()) {
        CatalogEntry entry = catalog.tableEntriesById().get(table.tableId());
        nodeTables.put(table.tableId(), NodeTable.open(entry, table, pageCache));
        nodeRows.put(table.tableId(), table.declaredCardinality());
      }
      Map<Long, RelGroup> relGroups = new LinkedHashMap<>();
      for (StorageMetadata.RelGroupStorage group : metadata.relGroups()) {
        CatalogEntry entry = catalog.tableEntriesById().get(group.groupId());
        relGroups.put(
            group.groupId(),
            RelGroup.open(entry, group, pageCache, nodeRows, catalog.tableEntriesById()));
      }
      indexes =
          IndexStore.open(
              file.acquireReadSnapshot(),
              catalog,
              metadata,
              nodeTables,
              context.derivedGovernor("rebuilt indexes"),
              context.scope());
      context.memory().registerEvictor(MemoryPool.DERIVED, indexes);
      PlannerStatisticsCollector statistics =
          new PlannerStatisticsCollector(
              file,
              catalog,
              metadata,
              nodeTables,
              relGroups,
              PlannerStatisticsCollector.snapshotIdOf(header),
              context.derivedGovernor("planner statistics"),
              context.scope(),
              settings.degreeMoments(),
              settings.cycleCounts());
      return new NativeStorage(
          file, pageCache, snapshot, nodeTables, relGroups, indexes, statistics);
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = null;
      cleanup = Closing.record(indexes, cleanup);
      cleanup = Closing.record(pageCache, cleanup);
      cleanup = Closing.record(file, cleanup);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  @Override
  public CatalogSnapshot catalog() {
    return catalog;
  }

  @Override
  public Map<Long, NodeTableSource> nodeTables() {
    return nodeSources;
  }

  @Override
  public Map<Long, List<RelTableSource>> relTables() {
    return relSources;
  }

  /** A query snapshot: under exclusive reads it joins the file's shared record lock. */
  @Override
  public ReadSnapshot beginRead() {
    return file.acquireQuerySnapshot();
  }

  @Override
  public List<IndexDescriptor> indexDescriptors(long tableId) {
    return indexes.descriptors(tableId);
  }

  @Override
  public void requireUnchanged() {
    file.requireUnchanged();
  }

  @Override
  public PlannerStatistics collect(BoundStatement statement) {
    return statistics.collect(statement);
  }

  PageFile file() {
    return file;
  }

  BufferManager pageCache() {
    return pageCache;
  }

  PlannerStatisticsCollector statistics() {
    return statistics;
  }

  Map<Long, NodeTable> nativeNodeTables() {
    return nodeTables;
  }

  Map<Long, RelGroup> relGroups() {
    return relGroups;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    // A collection reads the file and leases from the database scope: it ends before either closes.
    statistics.close();
    RuntimeException failure = Closing.record(indexes, null);
    failure = Closing.record(pageCache, failure);
    failure = Closing.record(file, failure);
    if (failure != null) {
      throw failure;
    }
  }

  /** The native provider's settings, taken from the database options. */
  record NativeSettings(boolean exclusiveReads, boolean degreeMoments, boolean cycleCounts) {

    static NativeSettings of(DatabaseOptions options) {
      return new NativeSettings(
          options.exclusiveReads(),
          options.optimizerRules().readsDegreeMoments(),
          options.optimizerRules().readsCycleCounts());
    }
  }
}
