package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.TableFunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryBudgetLeakException;
import io.github.semyonsinchenko.ladybug4j.common.spill.MemoryPlanner;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillManager;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.StatisticsProvider;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.StageBackend;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.scan.StorageView;
import io.github.semyonsinchenko.ladybug4j.storage.BufferManager;
import io.github.semyonsinchenko.ladybug4j.storage.PageCacheStatus;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyKey;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageHandle;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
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
  private final EngineStorageContext storageContext;
  private final MemoryScope scope;
  private final StorageHandle storageHandle;
  private final StatisticsProvider statistics;
  private final TemporalAdjacencyStore temporalAdjacency;
  private final StorageView storage;
  private final TaskScheduler scheduler;
  private final StageBackend stageBackend;
  private final PlanCache planCache;
  private final PassSequence optimizerSequence;
  private final FunctionRegistry functions;
  private final TableFunctionRegistry tableFunctions;
  private final SpillManager spill;
  private final MemoryPlanner planner;
  private final Set<ExecutionContext> running = ConcurrentHashMap.newKeySet();
  private final AtomicInteger openGovernors = new AtomicInteger();
  private final QueryAdmission admission;
  private final AtomicLong statementIds = new AtomicLong();
  private final AtomicLong executionIds = new AtomicLong();
  private volatile boolean closed;

  private Database(
      DatabaseOptions options,
      MemoryManager memory,
      EngineStorageContext storageContext,
      MemoryScope scope,
      StorageHandle storageHandle,
      TemporalAdjacencyStore temporalAdjacency,
      StorageView storage,
      TaskScheduler scheduler,
      PassSequence optimizerSequence,
      FunctionRegistry functions,
      TableFunctionRegistry tableFunctions,
      SpillManager spill) {
    this.options = options;
    this.memory = memory;
    this.admission =
        new QueryAdmission(
            options.maxRunningQueries(), options.maxQueuedQueries(), options.memoryWaitTimeout());
    this.storageContext = storageContext;
    this.scope = scope;
    this.storageHandle = storageHandle;
    this.statistics =
        storageHandle instanceof StatisticsProvider provider
            ? provider
            : HeuristicStatistics.INSTANCE;
    this.temporalAdjacency = temporalAdjacency;
    this.storage = storage;
    this.scheduler = scheduler;
    this.optimizerSequence = optimizerSequence;
    this.functions = functions;
    this.tableFunctions = tableFunctions;
    this.spill = spill;
    this.planner = new MemoryPlanner(memory, spill, MemoryPlanner.Settings.defaults());
    this.stageBackend =
        CodegenSupport.backend(options.codegen(), options.work().stageProfileDirectory());
    this.planCache = new PlanCache(options.planCacheEntries());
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
    return open(path.toString(), options);
  }

  /**
   * Opens the storage at {@code location} read-only: a plain local path, or {@code scheme://rest}
   * served by the byte source registered for {@code scheme}.
   *
   * @throws IllegalArgumentException when no registered byte source serves the location's scheme,
   *     before anything is read
   */
  public static Database open(String location, DatabaseOptions options) {
    options.byteSources().forLocation(location);
    return open(
        location,
        options,
        new MemoryManager(
            options.memoryBudgetBytes(),
            options.queryMemoryLimitBytes(),
            options.memoryWaitTimeout(),
            options.sharedBudget()),
        () -> {});
  }

  /**
   * Opens {@code path} over the budget {@code memory}, which the database owns from now on. On
   * failure everything opened is released and the budget is closed.
   */
  static Database open(Path path, DatabaseOptions options, MemoryManager memory) {
    return open(path.toString(), options, memory, () -> {});
  }

  /**
   * {@link #open(String, DatabaseOptions, MemoryManager, Runnable)} of the local file {@code path}.
   */
  static Database open(
      Path path, DatabaseOptions options, MemoryManager memory, Runnable afterOpenReads) {
    return open(path.toString(), options, memory, afterOpenReads);
  }

  /**
   * Opens {@code location} over {@code memory}; {@code afterOpenReads} runs after the open-time
   * reads and before the closing fingerprint validation, for tests that change the file at that
   * point.
   */
  static Database open(
      String location, DatabaseOptions options, MemoryManager memory, Runnable afterOpenReads) {
    MemoryScope scope = MemoryScope.create("database", ScopeRole.QUERY);
    EngineStorageContext context =
        new EngineStorageContext(
            memory, scope, options.byteSources(), NativeStorage.NativeSettings.of(options));
    StorageHandle handle = null;
    TemporalAdjacencyStore temporalAdjacency = null;
    SpillManager spill = null;
    try {
      // The configured rules are validated before any file is read.
      PassSequence optimizerSequence = options.optimizerRules().sequence();
      // The function libraries are checked as a whole before any file is read.
      FunctionRegistry functions = options.functionLibraries().registry();
      TableFunctionRegistry tableFunctions = options.functionLibraries().tableFunctions(functions);
      // The work directory and its spill directory are checked, and created when missing,
      // before any file is read; without a work directory nothing is touched.
      options.work().prepare();
      spill = SpillManager.open(options.spill());
      handle = options.storageProviders().selected().open(location, context);
      MemoryGovernor adjacencyGovernor = context.derivedGovernor("temporal adjacency");
      List<TemporalAdjacencyKey> eager =
          eagerTemporalAdjacencies(options.temporalAdjacency(), handle);
      temporalAdjacency =
          new TemporalAdjacencyStore(
              adjacencyGovernor, scope, options.temporalAdjacency().enabled());
      memory.registerEvictor(MemoryPool.DERIVED, temporalAdjacency);
      if (!eager.isEmpty()) {
        buildEager(temporalAdjacency, eager, handle);
      }
      StorageView storage =
          new StorageView(
              handle.catalog().catalog(),
              handle.nodeTables(),
              handle.relTables(),
              temporalAdjacency);
      afterOpenReads.run();
      handle.requireUnchanged();
      TaskScheduler scheduler = TaskScheduler.create(options.execution().maxThreads());
      return new Database(
          options,
          memory,
          context,
          scope,
          handle,
          temporalAdjacency,
          storage,
          scheduler,
          optimizerSequence,
          functions,
          tableFunctions,
          spill);
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = null;
      cleanup = Closing.record(spill, cleanup);
      cleanup = Closing.record(temporalAdjacency, cleanup);
      cleanup = Closing.record(handle, cleanup);
      cleanup = Closing.record(scope, cleanup);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      context.closeGovernors();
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
      TemporalAdjacencyOptions options, StorageHandle handle) {
    List<TemporalAdjacencyKey> keys = new ArrayList<>();
    Map<Long, CatalogEntry> entries = handle.catalog().catalog().tableEntriesById();
    for (String name : options.eager()) {
      String tableName = TemporalAdjacencyOptions.tableOf(name);
      String propertyName = TemporalAdjacencyOptions.propertyOf(name);
      List<RelTableSource> group = null;
      for (Map.Entry<Long, List<RelTableSource>> candidate : handle.relTables().entrySet()) {
        CatalogEntry entry = entries.get(candidate.getKey());
        if (entry != null && entry.name().equalsIgnoreCase(tableName)) {
          group = candidate.getValue();
        }
      }
      if (group == null) {
        throw new IllegalArgumentException(
            "temporal adjacency " + name + ": no relationship table " + tableName);
      }
      boolean found = false;
      for (RelTableSource table : group) {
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
   * Builds the eager temporal adjacencies {@code keys} inside one read of {@code handle}. A build
   * the derived pool denies is not an open failure: its extends read every edge and report why.
   */
  private static void buildEager(
      TemporalAdjacencyStore store, List<TemporalAdjacencyKey> keys, StorageHandle handle) {
    ReadSnapshot snapshot = handle.beginRead();
    try {
      for (TemporalAdjacencyKey key : keys) {
        for (List<RelTableSource> group : handle.relTables().values()) {
          for (RelTableSource table : group) {
            if (table.relTableId() == key.relTableId()) {
              store.build(key, table, snapshot, () -> {});
            }
          }
        }
      }
    } finally {
      snapshot.release();
    }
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

  /** The functions statements bind against: the built-in ones, then the plugin libraries. */
  public FunctionRegistry functions() {
    return functions;
  }

  /** The table functions {@code CALL} binds: the built-in ones, then the plugins. */
  public TableFunctionRegistry tableFunctions() {
    return tableFunctions;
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

  /** The stage backend shared by every connection: code generation, or the interpreter. */
  StageBackend stageBackend() {
    return stageBackend;
  }

  /** The code generation backend and its stage cache, for tests; fails without code generation. */
  CodegenBackend codegen() {
    return (CodegenBackend) stageBackend;
  }

  /**
   * The native provider's storage of this database.
   *
   * @throws IllegalStateException when another provider opened it
   */
  NativeStorage nativeStorage() {
    if (storageHandle instanceof NativeStorage nativeStorage) {
      return nativeStorage;
    }
    throw new IllegalStateException(
        "the database was opened by the "
            + options.storageProviders().selected().name()
            + " storage provider, not the native one");
  }

  PageFile file() {
    return nativeStorage().file();
  }

  /** The shared page cache every scan of this database reads through. */
  BufferManager pageCache() {
    return nativeStorage().pageCache();
  }

  /**
   * A snapshot of this database's page cache: frames, resident and pinned frames, outstanding pins,
   * loads, and evictions. Never blocks pins.
   *
   * @throws IllegalStateException when the database was not opened by the native provider
   */
  public PageCacheStatus pageCacheStatus() {
    return pageCache().status();
  }

  /** Starts one read of this database's storage; the caller releases it. */
  ReadSnapshot beginRead() {
    return storageHandle.beginRead();
  }

  /**
   * The decoded catalog snapshot: immutable metadata that stays valid after close. Public for
   * in-process facades such as the client session.
   */
  public CatalogSnapshot catalog() {
    return storageHandle.catalog();
  }

  /**
   * The descriptors of the indexes of table {@code tableId} at call time, in declaration order,
   * with their current effective access modes; empty when the table has none. Immutable records;
   * public for in-process facades such as the client session.
   */
  public List<IndexDescriptor> indexDescriptors(long tableId) {
    return storageHandle.indexDescriptors(tableId);
  }

  /** The plans of this database by query text, shared by its connections. */
  /**
   * A snapshot of this database's plan cache: the cached texts, hits, and plannings by the reason
   * they missed, counted since the database opened.
   */
  public PlanCacheStatus planCacheStatus() {
    return planCache.status();
  }

  PlanCache planCache() {
    return planCache;
  }

  /** The planner statistics of this database's storage. */
  StatisticsProvider statistics() {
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
   * Admits an execution through {@code waiter}, waiting in the admission queue while {@link
   * DatabaseOptions#maxRunningQueries()} executions run, and counts the query governor about to be
   * created, so {@link #close()} closes the budget only after it; rejects it once closing began.
   * {@link #governorClosed()} gives the admission slot back.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException {@code
   *     LBJ-processor-admission-timeout} when no slot freed within the memory wait timeout, or the
   *     cancellation diagnostic when the waiter was cancelled
   */
  void governorOpened(QueryAdmission.Waiter waiter) {
    admission.acquire(waiter);
    openGovernors.incrementAndGet();
    if (closed) {
      openGovernors.decrementAndGet();
      admission.release();
      throw new IllegalStateException("database is closed");
    }
  }

  void governorClosed() {
    openGovernors.decrementAndGet();
    admission.release();
  }

  /** Ends {@code waiter}'s admission wait with the cancellation diagnostic. */
  void cancelAdmission(QueryAdmission.Waiter waiter) {
    admission.cancel(waiter);
  }

  /**
   * The admission counters: the limit on running executions ({@code 0} for none), the executions
   * running and queued now, and the executions admitted and timed out since open.
   */
  public QueryAdmission.Status admissionStatus() {
    return admission.status();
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
    admission.close();
    planCache.clear();
    for (ExecutionContext context : running) {
      context.cancel();
    }
    // Production of every cancelled execution ends before the scheduler stops, so a streamed
    // query's queued worker jobs still run, observe the cancellation, and release their state.
    // Consumers of streamed results are never waited for.
    awaitGovernorsClosed(options.execution().joinTimeout());
    boolean stopped = scheduler.close(options.execution().joinTimeout());
    boolean compileStopped = stageBackend.close(options.execution().joinTimeout());
    RuntimeException failure = null;
    try {
      retainedChunks.close();
    } catch (RuntimeException retainFailure) {
      failure = retainFailure;
    }
    failure = Closing.record(temporalAdjacency, failure);
    failure = Closing.record(storageHandle, failure);
    failure = Closing.record(scope, failure);
    failure = Closing.record(spill, failure);
    storageContext.closeGovernors();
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
}
