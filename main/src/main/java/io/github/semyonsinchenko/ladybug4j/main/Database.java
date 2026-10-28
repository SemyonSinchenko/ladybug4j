package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.StorageView;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.storage.CatalogReader;
import io.github.semyonsinchenko.ladybug4j.storage.DatabaseHeader;
import io.github.semyonsinchenko.ladybug4j.storage.IndexStore;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadataReader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An opened read-only database: the decoded catalog and storage metadata, every node table and
 * relationship group, the index store, the planner statistics collector, and the worker threads.
 *
 * <p>Native counterpart: {@code src/include/main/database.h}. Opening runs the storage pending
 * artifact gate first ({@link PageFile#open} calls {@code PendingWalArtifacts.requireClean}), so a
 * database with a pending WAL or shadow file is refused before format, catalog, or query
 * initialization, and nothing is modified. The header and platform are validated, then the catalog,
 * storage metadata, tables, and index store are opened, and the scheduler starts. Nothing is ever
 * opened for writing.
 *
 * <p>Lifetime: shared by its connections ({@code EXECUTION_GLOBAL}) over the durable native files
 * ({@code DURABLE}); {@link #close()} joins the workers within the join timeout and releases the
 * file, index store, and scope.
 */
public final class Database implements AutoCloseable {

  private final DatabaseOptions options;
  private final MemoryScope scope;
  private final PageFile file;
  private final CatalogSnapshot catalog;
  private final IndexStore indexes;
  private final PlannerStatisticsCollector statistics;
  private final StorageView storage;
  private final TaskScheduler scheduler;
  private final CodegenBackend codegen;
  private final Set<ExecutionContext> running = ConcurrentHashMap.newKeySet();
  private final AtomicLong statementIds = new AtomicLong();
  private final AtomicLong executionIds = new AtomicLong();
  private volatile boolean closed;

  private Database(
      DatabaseOptions options,
      MemoryScope scope,
      PageFile file,
      CatalogSnapshot catalog,
      IndexStore indexes,
      PlannerStatisticsCollector statistics,
      StorageView storage,
      TaskScheduler scheduler) {
    this.options = options;
    this.scope = scope;
    this.file = file;
    this.catalog = catalog;
    this.indexes = indexes;
    this.statistics = statistics;
    this.storage = storage;
    this.scheduler = scheduler;
    this.codegen = new CodegenBackend(options.codegen());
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
   * @throws io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException for an
   *     unsupported or malformed file
   */
  public static Database open(Path path, DatabaseOptions options) {
    MemoryGovernor governor =
        new MemoryGovernor(options.queryMemoryLimitBytes(), new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("database", ScopeRole.QUERY);
    PageFile file = null;
    IndexStore indexes = null;
    try {
      file = PageFile.open(path);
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
        nodeTables.put(table.tableId(), NodeTable.open(entry, table, file));
        nodeRows.put(table.tableId(), table.declaredCardinality());
      }
      Map<Long, RelGroup> relGroups = new LinkedHashMap<>();
      for (StorageMetadata.RelGroupStorage group : metadata.relGroups()) {
        CatalogEntry entry = catalog.tableEntriesById().get(group.groupId());
        relGroups.put(
            group.groupId(),
            RelGroup.open(entry, group, file, nodeRows, catalog.tableEntriesById()));
      }
      indexes =
          IndexStore.open(
              file.acquireReadSnapshot(), catalog, metadata, nodeTables, governor, scope);
      PlannerStatisticsCollector statistics =
          new PlannerStatisticsCollector(
              file,
              catalog,
              metadata,
              nodeTables,
              relGroups,
              PlannerStatisticsCollector.snapshotIdOf(header),
              governor,
              scope);
      StorageView storage = new StorageView(catalog, nodeTables, relGroups, indexes);
      TaskScheduler scheduler = TaskScheduler.create(options.execution().maxThreads());
      return new Database(options, scope, file, snapshot, indexes, statistics, storage, scheduler);
    } catch (RuntimeException | Error failure) {
      if (indexes != null) {
        indexes.close();
      }
      if (file != null) {
        file.close();
      }
      scope.close();
      throw failure;
    }
  }

  /** Opens a connection; connections share this database's workers. */
  public Connection connect() {
    requireOpen();
    return new Connection(this);
  }

  DatabaseOptions options() {
    return options;
  }

  /** The code generation backend and its stage cache, shared by every connection. */
  CodegenBackend codegen() {
    return codegen;
  }

  PageFile file() {
    return file;
  }

  CatalogSnapshot catalog() {
    return catalog;
  }

  PlannerStatisticsCollector statistics() {
    return statistics;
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
   * Cancels running executions, stops the workers with a bounded join, then releases the index
   * store, the file, and the scope, each even if an earlier one failed; idempotent. Queued worker
   * jobs never start, and their executions fail with the cancellation diagnostic.
   *
   * @throws IllegalStateException if a worker did not stop within the join timeout
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (ExecutionContext context : running) {
      context.cancel();
    }
    boolean stopped = scheduler.close(options.execution().joinTimeout());
    RuntimeException failure = null;
    failure = closeRecording(indexes, failure);
    failure = closeRecording(file, failure);
    failure = closeRecording(scope, failure);
    if (!stopped) {
      IllegalStateException timeout =
          new IllegalStateException(
              "worker threads did not stop within " + options.execution().joinTimeout());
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
