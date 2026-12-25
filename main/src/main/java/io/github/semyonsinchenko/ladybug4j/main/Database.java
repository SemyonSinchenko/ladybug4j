package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryBudgetLeakException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.spill.MemoryPlanner;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillManager;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.StorageView;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.storage.BufferManager;
import io.github.semyonsinchenko.ladybug4j.storage.CatalogReader;
import io.github.semyonsinchenko.ladybug4j.storage.DatabaseHeader;
import io.github.semyonsinchenko.ladybug4j.storage.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.IndexStore;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.PageCacheStatus;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.RelTable;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadataReader;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyKey;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * An opened read-only database: the decoded catalog and storage metadata, every node table and
 * relationship group, the index store, the planner statistics collector, and the worker threads.
 *
 * <p>Native counterpart: {@code src/include/main/database.h}. Opening runs the storage pending
 * artifact gate first ({@link PageFile#open} calls {@code PendingWalArtifacts.requireClean}), so a
 * database with a pending WAL or shadow file is refused before format, catalog, or query
 * initialization, and nothing is modified. The page file then records the checkpoint fingerprint
 * baseline. The header and platform are validated, then the catalog, storage metadata, tables, and
 * index store are opened, the fingerprint is validated once more, so a file rewritten while open
 * read it is refused with {@code LBJ-storage-database-changed}, and the scheduler starts. Nothing
 * is ever opened for writing, and the data file is locked only under {@code exclusiveReads}.
 *
 * <p>Checkpoint detection: every query's snapshot acquisition, and every lazily built index or
 * statistics collection, validates the fingerprint; nothing validates while a query reads. Under
 * {@link DatabaseOptions#exclusiveReads()} running queries hold a shared record lock on the data
 * file, so a native writer cannot open it while they run. The first mismatch marks the database
 * stale; every later query fails with {@code LBJ-storage-database-changed}, and only a reopen reads
 * the changed file. Closing a stale database releases everything as usual.
 *
 * <p>Lifetime: shared by its connections ({@code EXECUTION_GLOBAL}) over the durable native files
 * ({@code DURABLE}); {@link #close()} joins the workers within the join timeout and releases the
 * index store, the page cache, the file, and the scope, then closes the memory budget and reports
 * holders that still hold bytes.
 *
 * <p>Memory: the database owns one {@link MemoryManager} budget. Its one {@link BufferManager} page
 * cache holds the {@code PAGE_CACHE} pool under the {@code page cache} holder and is that pool's
 * evictor. Rebuilt indexes reserve from its {@code DERIVED} pool under the {@code rebuilt indexes}
 * holder, and the index store is that pool's evictor; planner statistics state reserves under its
 * own {@code planner statistics} {@code DERIVED} holder. Temporal adjacencies reserve under the
 * {@code temporal adjacency} {@code DERIVED} holder, and their store is a second evictor of that
 * pool; the eager ones of {@link DatabaseOptions#temporalAdjacency()} are validated and built
 * during open. Each query's governor is an {@code EXECUTION} child created by its connection; a
 * query's result batches are reserved from the start under its {@code result <executionId>} holder
 * in {@code CLIENT_RESULTS}, which closes once the result and every batch taken from it closed.
 */
public final class Database implements AutoCloseable {

  private final DatabaseOptions options;
  private final MemoryManager memory;
  private final RetainedChunkRegistry retainedChunks;
  private final MemoryGovernor indexGovernor;
  private final MemoryGovernor statisticsGovernor;
  private final MemoryGovernor adjacencyGovernor;
  private final MemoryScope scope;
  private final PageFile file;
  private final BufferManager pageCache;
  private final CatalogSnapshot catalog;
  private final IndexStore indexes;
  private final TemporalAdjacencyStore temporalAdjacency;
  private final PlannerStatisticsCollector statistics;
  private final StorageView storage;
  private final TaskScheduler scheduler;
  private final CodegenBackend codegen;
  private final PassSequence optimizerSequence;
  private final SpillManager spill;
  private final MemoryPlanner planner;
  private final Set<ExecutionContext> running = ConcurrentHashMap.newKeySet();
  private final AtomicInteger openGovernors = new AtomicInteger();
  private final AtomicLong statementIds = new AtomicLong();
  private final AtomicLong executionIds = new AtomicLong();
  private volatile boolean closed;

  private Database(
      DatabaseOptions options,
      MemoryManager memory,
      MemoryGovernor indexGovernor,
      MemoryGovernor statisticsGovernor,
      MemoryGovernor adjacencyGovernor,
      MemoryScope scope,
      PageFile file,
      BufferManager pageCache,
      CatalogSnapshot catalog,
      IndexStore indexes,
      TemporalAdjacencyStore temporalAdjacency,
      PlannerStatisticsCollector statistics,
      StorageView storage,
      TaskScheduler scheduler,
      PassSequence optimizerSequence,
      SpillManager spill) {
    this.options = options;
    this.memory = memory;
    this.indexGovernor = indexGovernor;
    this.statisticsGovernor = statisticsGovernor;
    this.adjacencyGovernor = adjacencyGovernor;
    this.scope = scope;
    this.file = file;
    this.pageCache = pageCache;
    this.catalog = catalog;
    this.indexes = indexes;
    this.temporalAdjacency = temporalAdjacency;
    this.statistics = statistics;
    this.storage = storage;
    this.scheduler = scheduler;
    this.optimizerSequence = optimizerSequence;
    this.spill = spill;
    this.planner = new MemoryPlanner(memory, spill, MemoryPlanner.Settings.defaults());
    this.codegen = new CodegenBackend(options.codegen());
    this.retainedChunks = new RetainedChunkRegistry(memory);
    memory.registerEvictor(MemoryPool.DERIVED, retainedChunks);
  }

  /** The memory planner of this database's spillable state. */
  MemoryPlanner planner() {
    return planner;
  }

  /** The spill root of this database. */
  SpillManager spill() {
    return spill;
  }

  /** The retained-chunk caches of this database's prepared statements. */
  RetainedChunkRegistry retainedChunks() {
    return retainedChunks;
  }

  /** Opens {@code path} read-only with the default options. */
  public static Database open(Path path) {
    return open(path, DatabaseOptions.defaults());
  }

  /**
   * Opens the native database file {@code path} read-only.
   *
   * @throws
   *     io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts.PendingArtifactException if
   *     a pending WAL or shadow artifact exists
   * @throws
   *     io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException
   *     if the file changes while it is opened
   * @throws io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException for an
   *     unsupported or malformed file
   */
  public static Database open(Path path, DatabaseOptions options) {
    return open(
        path,
        options,
        new MemoryManager(
            options.memoryBudgetBytes(),
            options.queryMemoryLimitBytes(),
            options.memoryWaitTimeout()));
  }

  /**
   * Opens {@code path} over the budget {@code memory}, which the database owns from now on. On
   * failure everything opened is released and the budget is closed.
   */
  static Database open(Path path, DatabaseOptions options, MemoryManager memory) {
    return open(path, options, memory, () -> {});
  }

  /**
   * Opens {@code path} over {@code memory}; {@code afterOpenReads} runs after the open-time reads
   * and before the closing fingerprint validation, for tests that change the file at that point.
   */
  static Database open(
      Path path, DatabaseOptions options, MemoryManager memory, Runnable afterOpenReads) {
    MemoryGovernor indexGovernor = derivedGovernor(memory, "rebuilt indexes");
    MemoryGovernor statisticsGovernor = derivedGovernor(memory, "planner statistics");
    MemoryGovernor adjacencyGovernor = derivedGovernor(memory, "temporal adjacency");
    MemoryScope scope = MemoryScope.create("database", ScopeRole.QUERY);
    PageFile file = null;
    BufferManager pageCache = null;
    IndexStore indexes = null;
    TemporalAdjacencyStore temporalAdjacency = null;
    SpillManager spill = null;
    try {
      // The configured rules are validated before any file is read.
      PassSequence optimizerSequence = options.optimizerRules().sequence();
      // The spill directory is checked, and created when missing, before any file is
      // read; with spilling off nothing is touched.
      spill = SpillManager.open(options.spill());
      file = PageFile.open(path);
      if (options.exclusiveReads()) {
        file.useExclusiveReads();
      }
      pageCache = new BufferManager(file, memory);
      memory.registerEvictor(MemoryPool.PAGE_CACHE, pageCache);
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
              file.acquireReadSnapshot(), catalog, metadata, nodeTables, indexGovernor, scope);
      memory.registerEvictor(MemoryPool.DERIVED, indexes);
      PlannerStatisticsCollector statistics =
          new PlannerStatisticsCollector(
              file,
              catalog,
              metadata,
              nodeTables,
              relGroups,
              PlannerStatisticsCollector.snapshotIdOf(header),
              statisticsGovernor,
              scope,
              options.optimizerRules().readsDegreeMoments(),
              options.optimizerRules().readsCycleCounts());
      List<TemporalAdjacencyKey> eager =
          eagerTemporalAdjacencies(options.temporalAdjacency(), relGroups);
      temporalAdjacency =
          new TemporalAdjacencyStore(
              adjacencyGovernor, scope, options.temporalAdjacency().enabled());
      memory.registerEvictor(MemoryPool.DERIVED, temporalAdjacency);
      if (!eager.isEmpty()) {
        buildEager(temporalAdjacency, eager, relGroups, file.acquireReadSnapshot());
      }
      StorageView storage = StorageView.of(catalog, nodeTables, relGroups, temporalAdjacency);
      afterOpenReads.run();
      file.requireUnchanged();
      TaskScheduler scheduler = TaskScheduler.create(options.execution().maxThreads());
      return new Database(
          options,
          memory,
          indexGovernor,
          statisticsGovernor,
          adjacencyGovernor,
          scope,
          file,
          pageCache,
          snapshot,
          indexes,
          temporalAdjacency,
          statistics,
          storage,
          scheduler,
          optimizerSequence,
          spill);
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = null;
      if (spill != null) {
        cleanup = closeRecording(spill, cleanup);
      }
      if (temporalAdjacency != null) {
        cleanup = closeRecording(temporalAdjacency, cleanup);
      }
      if (indexes != null) {
        cleanup = closeRecording(indexes, cleanup);
      }
      if (pageCache != null) {
        cleanup = closeRecording(pageCache, cleanup);
      }
      if (file != null) {
        cleanup = closeRecording(file, cleanup);
      }
      cleanup = closeRecording(scope, cleanup);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      indexGovernor.close();
      statisticsGovernor.close();
      adjacencyGovernor.close();
      List<MemoryStatus.HolderStatus> leaked = memory.close();
      if (!leaked.isEmpty()) {
        failure.addSuppressed(new MemoryBudgetLeakException(leaked));
      }
      throw failure;
    }
  }

  /**
   * The keys of the eager list of {@code options}: for each {@code table.property}, every inner
   * table of the relationship group {@code table} that stores {@code property}, in each stored
   * direction. Names compare case-insensitively, as the catalog does.
   *
   * @throws IllegalArgumentException naming the table and property when {@code table} is no
   *     relationship table, no inner table stores {@code property}, or its type is not one a
   *     temporal adjacency supports, naming the type too
   */
  private static List<TemporalAdjacencyKey> eagerTemporalAdjacencies(
      TemporalAdjacencyOptions options, Map<Long, RelGroup> relGroups) {
    List<TemporalAdjacencyKey> keys = new ArrayList<>();
    for (String name : options.eager()) {
      String tableName = TemporalAdjacencyOptions.tableOf(name);
      String propertyName = TemporalAdjacencyOptions.propertyOf(name);
      RelGroup group = null;
      for (RelGroup candidate : relGroups.values()) {
        if (candidate.name().equalsIgnoreCase(tableName)) {
          group = candidate;
        }
      }
      if (group == null) {
        throw new IllegalArgumentException(
            "temporal adjacency " + name + ": no relationship table " + tableName);
      }
      boolean found = false;
      for (RelTable table : group.tables()) {
        for (int column = 2; column < table.columnCount(); column++) {
          if (!table.columnName(column).equalsIgnoreCase(propertyName)) {
            continue;
          }
          found = true;
          LogicalTypeFrame type = table.columnType(column);
          if (!TemporalAdjacencyStore.supports(type)) {
            throw new IllegalArgumentException(
                "temporal adjacency "
                    + name
                    + ": property "
                    + propertyName
                    + " of relationship table "
                    + tableName
                    + " has type "
                    + type.type()
                    + "; supported types are INT64, INT32, DATE and the timestamp types");
          }
          for (RelDirection direction : table.storedDirections()) {
            keys.add(new TemporalAdjacencyKey(table.relTableId(), direction, column));
          }
        }
      }
      if (!found) {
        throw new IllegalArgumentException(
            "temporal adjacency "
                + name
                + ": relationship table "
                + tableName
                + " has no property "
                + propertyName);
      }
    }
    return keys;
  }

  /**
   * Builds the eager temporal adjacencies {@code keys} inside {@code snapshot}. A build the derived
   * pool denies is not an open failure: its extends read every edge and report why.
   */
  private static void buildEager(
      TemporalAdjacencyStore store,
      List<TemporalAdjacencyKey> keys,
      Map<Long, RelGroup> relGroups,
      ReadSnapshot snapshot) {
    for (TemporalAdjacencyKey key : keys) {
      for (RelGroup group : relGroups.values()) {
        for (RelTable table : group.tables()) {
          if (table.relTableId() == key.relTableId()) {
            store.build(key, table, snapshot, () -> {});
          }
        }
      }
    }
  }

  /** A {@code DERIVED} governor with no floor, limited to the effective per-query limit. */
  private static MemoryGovernor derivedGovernor(MemoryManager memory, String holderName) {
    return MemoryGovernor.child(
        memory, MemoryPool.DERIVED, holderName, memory.queryLimitBytes(), 0, new MemoryMetrics());
  }

  /** Opens a connection; connections share this database's workers. */
  public Connection connect() {
    requireOpen();
    return new Connection(this);
  }

  /**
   * The options this database was opened with: an immutable record. Public for in-process facades
   * such as the client session.
   */
  public DatabaseOptions options() {
    return options;
  }

  /**
   * The optimizer pass sequence of this database: the default sequence with the rules of {@link
   * DatabaseOptions#optimizerRules()} at their anchors. Immutable.
   */
  public PassSequence optimizerSequence() {
    return optimizerSequence;
  }

  /**
   * A snapshot of this database's memory budget: the budget, the effective per-query limit, each
   * pool's counters, the current holders, the spill figures, and each running query's bytes by
   * memory class. Never blocks reservations or releases.
   */
  public MemoryStatus memoryStatus() {
    return memory.status().withSpill(planner.spillStatus(), planner.queryMemory());
  }

  /**
   * The database memory budget; query governors are its children, and the client facade's Arrow
   * exports reserve their own bytes from it. It outlives the database: after {@link #close()} it
   * rejects reservations and still accepts releases.
   */
  public MemoryManager memory() {
    return memory;
  }

  /** The code generation backend and its stage cache, shared by every connection. */
  CodegenBackend codegen() {
    return codegen;
  }

  PageFile file() {
    return file;
  }

  /** The shared page cache every scan of this database reads through. */
  BufferManager pageCache() {
    return pageCache;
  }

  /**
   * A snapshot of this database's page cache: frames, resident and pinned frames, outstanding pins,
   * loads, and evictions. Never blocks pins.
   */
  public PageCacheStatus pageCacheStatus() {
    return pageCache.status();
  }

  /**
   * The decoded catalog snapshot: immutable metadata that stays valid after close. Public for
   * in-process facades such as the client session.
   */
  public CatalogSnapshot catalog() {
    return catalog;
  }

  /**
   * The descriptors of the indexes of table {@code tableId} at call time, in declaration order,
   * with their current effective access modes; empty when the table has none. Immutable records;
   * public for in-process facades such as the client session.
   */
  public List<IndexDescriptor> indexDescriptors(long tableId) {
    return indexes.descriptors(tableId);
  }

  PlannerStatisticsCollector statistics() {
    return statistics;
  }

  /** The temporal adjacencies of this database; disabled under {@code OFF}. */
  TemporalAdjacencyStore temporalAdjacency() {
    return temporalAdjacency;
  }

  StorageView storage() {
    return storage;
  }

  TaskScheduler scheduler() {
    return scheduler;
  }

  /** The next statement ID, from 1; JFR prepare and query events correlate on it. */
  long nextStatementId() {
    return statementIds.incrementAndGet();
  }

  /** The next execution ID, from 1; every JFR event of one execution carries it. */
  long nextExecutionId() {
    return executionIds.incrementAndGet();
  }

  void requireOpen() {
    if (closed) {
      throw new IllegalStateException("database is closed");
    }
  }

  /**
   * Registers a starting execution so {@link #close()} can cancel it; rejects it once closing
   * began.
   */
  void executionStarted(ExecutionContext context) {
    running.add(context);
    if (closed) {
      running.remove(context);
      throw new IllegalStateException("database is closed");
    }
  }

  void executionFinished(ExecutionContext context) {
    running.remove(context);
  }

  /**
   * Counts a query governor about to be created, so {@link #close()} closes the budget only after
   * it; rejects it once closing began.
   */
  void governorOpened() {
    openGovernors.incrementAndGet();
    if (closed) {
      openGovernors.decrementAndGet();
      throw new IllegalStateException("database is closed");
    }
  }

  void governorClosed() {
    openGovernors.decrementAndGet();
  }

  /**
   * Waits up to {@code timeout} for the query governors of cancelled executions to close; each
   * closes when its production ended.
   */
  private void awaitGovernorsClosed(Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (openGovernors.get() > 0 && deadline - System.nanoTime() > 0) {
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(Limits.TASK_POLL_MILLIS));
    }
  }

  /**
   * Cancels running executions, including streams whose workers are parked, waits up to the join
   * timeout for their production to end without waiting for their consumers, stops the workers with
   * a bounded join, then releases the index store, the page cache, the file, and the scope, each
   * even if an earlier one failed, and finally closes the memory budget; idempotent. A cancelled
   * stream's next batch request fails with the cancellation diagnostic, and batches already taken
   * stay readable. After close the budget rejects new reservations and still accepts releases of
   * results that outlived the database.
   *
   * @throws IllegalStateException if a worker did not stop within the join timeout
   * @throws MemoryBudgetLeakException if holders, such as unclosed query results, still hold budget
   *     bytes; attached as suppressed when an earlier step failed
   */
  /** Whether {@link #close()} has started; for tests in this package. */
  boolean closeStarted() {
    return closed;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (ExecutionContext context : running) {
      context.cancel();
    }
    // Production of every cancelled execution ends before the scheduler stops, so a streamed
    // query's queued worker jobs still run, observe the cancellation, and release their state.
    // Consumers of streamed results are never waited for.
    awaitGovernorsClosed(options.execution().joinTimeout());
    boolean stopped = scheduler.close(options.execution().joinTimeout());
    boolean compileStopped = codegen.close(options.execution().joinTimeout());
    RuntimeException failure = null;
    try {
      retainedChunks.close();
    } catch (RuntimeException retainFailure) {
      failure = retainFailure;
    }
    failure = closeRecording(temporalAdjacency, failure);
    failure = closeRecording(indexes, failure);
    failure = closeRecording(pageCache, failure);
    failure = closeRecording(file, failure);
    failure = closeRecording(scope, failure);
    failure = closeRecording(spill, failure);
    indexGovernor.close();
    statisticsGovernor.close();
    adjacencyGovernor.close();
    awaitGovernorsClosed(options.execution().joinTimeout());
    List<MemoryStatus.HolderStatus> leaked = memory.close();
    if (!leaked.isEmpty()) {
      MemoryBudgetLeakException leak = new MemoryBudgetLeakException(leaked);
      if (failure == null) {
        failure = leak;
      } else {
        failure.addSuppressed(leak);
      }
    }
    if (!stopped) {
      IllegalStateException timeout =
          new IllegalStateException(
              "worker threads did not stop within " + options.execution().joinTimeout());
      if (failure != null) {
        timeout.addSuppressed(failure);
      }
      throw timeout;
    }
    if (!compileStopped) {
      IllegalStateException timeout =
          new IllegalStateException(
              "compile threads did not stop within " + options.execution().joinTimeout());
      if (failure != null) {
        timeout.addSuppressed(failure);
      }
      throw timeout;
    }
    if (failure != null) {
      throw failure;
    }
  }

  private static RuntimeException closeRecording(
      AutoCloseable closeable, RuntimeException primary) {
    try {
      closeable.close();
    } catch (Exception closeFailure) {
      RuntimeException runtime =
          closeFailure instanceof RuntimeException failure
              ? failure
              : new IllegalStateException(closeFailure);
      if (primary == null) {
        return runtime;
      }
      primary.addSuppressed(runtime);
    }
    return primary;
  }
}
