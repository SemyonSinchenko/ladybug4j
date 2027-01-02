package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryBudgetExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryBudgetLeakException;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The database memory budget seen through the main API: query admission and its minimum, waits and
 * cancellation, status, the leak report on close, open failure, concurrent queries under one
 * budget, and independent budgets per database.
 */
class DatabaseMemoryTest {

  private static final long MIB = 1L << 20;
  private static final String BULK_QUERY = "MATCH (b:bulk) RETURN b.id";

  private static DatabaseOptions options(int threads, long budget, Duration waitTimeout) {
    return DatabaseOptions.defaults()
        .withExecution(new ExecutionOptions(threads, Duration.ofMinutes(2), Duration.ofSeconds(30)))
        .withMemoryBudgetBytes(budget)
        .withMemoryWaitTimeout(waitTimeout);
  }

  /**
   * {@code options} without the rules whose statistics passes read CSR headers at the first
   * prepare: a budget calibrated on one query's execution and results leaves no room for the pages
   * they bring into the page cache.
   */
  private static DatabaseOptions withoutStatisticsPasses(DatabaseOptions options) {
    return options.withOptimizerRules(
        options
            .optimizerRules()
            .withOptOut("DegreeMomentEstimates")
            .withOptOut("ClosureSampleEstimates"));
  }

  /** Fills the free budget with an {@code EXECUTION} holder, leaving {@code leaveFree} bytes. */
  private static MemoryManager.Holder fillBudget(Database database, long leaveFree) {
    MemoryManager memory = database.memory();
    MemoryManager.Holder hog = memory.createHolder("hog", MemoryPool.EXECUTION);
    memory.reserve(hog, memory.budgetBytes() - memory.totalBytes() - leaveFree);
    return hog;
  }

  /** The STRING primary key of the index fixture is planned REBUILT under the shipped gates. */
  private static final String STRING_PK_QUERY =
      "MATCH (n:StringPk) WHERE n.ID = 'beta' RETURN n.ID, n.value";

  private static Path indexDatabase() {
    return NativeFixtures.path("indexes/index-db");
  }

  private static long holderBytes(MemoryStatus status, String name) {
    for (MemoryStatus.HolderStatus holder : status.holders()) {
      if (holder.name().equals(name)) {
        return holder.bytes();
      }
    }
    throw new AssertionError("no holder " + name + " in " + status.holders());
  }

  private static List<String> holderNames(MemoryStatus status) {
    List<String> names = new ArrayList<>();
    for (MemoryStatus.HolderStatus holder : status.holders()) {
      names.add(holder.name());
    }
    return names;
  }

  @Test
  void poolSharesOfAThousandMebibyteBudget() {
    try (Database database =
        Database.open(
            NativeFixtures.benchmarkDatabase(),
            options(1, 1000 * MIB, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT))) {
      MemoryStatus status = database.memoryStatus();
      assertEquals(400 * MIB, status.pool(MemoryPool.PAGE_CACHE).shareBytes());
      assertEquals(400 * MIB, status.pool(MemoryPool.EXECUTION).shareBytes());
      assertEquals(100 * MIB, status.pool(MemoryPool.CLIENT_RESULTS).shareBytes());
      assertEquals(100 * MIB, status.pool(MemoryPool.DERIVED).shareBytes());
    }
  }

  @Test
  @Timeout(60)
  void takenBatchesSurviveQueryCleanupInTheirOwnPoolAndCloseReturnsTheirBytes() {
    Database database =
        Database.open(
            NativeFixtures.bulkDatabase(),
            options(2, 1L << 30, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT));
    long before;
    try (Connection connection = database.connect()) {
      before = database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes();
      List<ResultBatch> taken = new ArrayList<>();
      try (QueryResult result = connection.query(BULK_QUERY)) {
        long rows = 0;
        long batchBytes = 0;
        for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
          taken.add(batch);
          rows += batch.rowCount();
          batchBytes += batch.retainedBytes();
        }
        assertEquals(131_080, rows);
        MemoryStatus during = database.memoryStatus();
        assertFalse(holderNames(during).stream().anyMatch(name -> name.startsWith("query ")));
        assertEquals(
            before,
            during.pool(MemoryPool.EXECUTION).currentBytes(),
            "production ended and returned its EXECUTION bytes");
        // The batches are slices of the result's stream region, reserved at chunk
        // granularity under the result's holder only.
        String holder = "result " + result.executionId();
        long reserved = result.holder().governor().outstandingBytes();
        assertEquals(reserved, holderBytes(during, holder), "the result region's chunks");
        assertTrue(reserved >= batchBytes, reserved + " covers the taken batches " + batchBytes);
        assertEquals(reserved, during.pool(MemoryPool.CLIENT_RESULTS).currentBytes());
      }
      assertTrue(database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes() > 0);
      assertTrue(taken.getFirst().getLong(0, 0) >= 0, "taken batches stay readable");
      for (ResultBatch batch : taken) {
        batch.close();
      }
      MemoryStatus after = database.memoryStatus();
      assertEquals(before, after.pool(MemoryPool.EXECUTION).currentBytes());
      assertEquals(0, after.pool(MemoryPool.CLIENT_RESULTS).currentBytes());
      // The peak covers at least the floor of one chunk per worker.
      assertTrue(after.pool(MemoryPool.EXECUTION).highWaterBytes() >= 2 * MIB);
      assertFalse(holderNames(after).stream().anyMatch(name -> name.startsWith("query ")));
      assertFalse(holderNames(after).stream().anyMatch(name -> name.startsWith("result ")));
    }
    database.close();
    MemoryStatus closed = database.memoryStatus();
    for (MemoryStatus.PoolStatus pool : closed.pools()) {
      assertEquals(0, pool.currentBytes(), pool.pool().name());
    }
    assertEquals(List.of(), closed.holders());
  }

  @Test
  @Timeout(60)
  void closingTheDatabaseCancelsAParkedStreamAndReportsTheUnclosedResult() throws Exception {
    Database database =
        Database.open(
            NativeFixtures.bulkDatabase(),
            options(2, 1L << 30, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT));
    Connection connection = database.connect();
    QueryResult result = connection.query(BULK_QUERY);
    ResultBatch first = result.next();
    long firstBytes = first.retainedBytes();
    // The result is several times the hand-off: the workers park, holding untaken batches.
    awaitOpenMembersAbove(result, firstBytes);
    assertFalse(result.productionEnded());
    MemoryBudgetLeakException leak = assertThrows(MemoryBudgetLeakException.class, database::close);
    assertTrue(result.productionEnded(), "close cancelled production without the consumer");
    assertEquals(1, leak.holders().size(), leak.getMessage());
    MemoryStatus.HolderStatus holder = leak.holders().getFirst();
    assertEquals("result " + result.executionId(), holder.name());
    assertEquals(MemoryPool.CLIENT_RESULTS, holder.pool());
    // The untaken batches' slices were released; the taken batch keeps the result
    // region's chunks reserved until it closes.
    assertEquals(
        firstBytes,
        result.holder().governor().resultRegion().openMemberBytes(),
        "the untaken batches were released");
    assertEquals(result.holder().governor().outstandingBytes(), holder.bytes());
    assertTrue(leak.getMessage().contains(holder.name()), leak.getMessage());
    // The file, indexes, and workers were released before the leak was reported.
    assertThrows(FormatException.class, () -> database.file().acquireReadSnapshot());
    assertEquals(0, database.memoryStatus().pool(MemoryPool.DERIVED).currentBytes());
    assertEquals(0, database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes());
    QueryExecutionException cancelled = assertThrows(QueryExecutionException.class, result::next);
    assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
    // A late close of the result and its batch succeeds and returns their bytes.
    assertTrue(first.getLong(0, 0) >= 0);
    first.close();
    result.close();
    assertEquals(0, database.memoryStatus().totalBytes());
    assertEquals(List.of(), database.memoryStatus().holders());
    assertThrows(
        IllegalStateException.class,
        () -> database.memory().createHolder("late", MemoryPool.EXECUTION));
    assertThrows(IllegalStateException.class, () -> connection.query(BULK_QUERY));
  }

  /**
   * Waits until {@code result}'s open batch slices exceed {@code bytes}, that is until untaken
   * batches exist; bounded. The holder's bytes move at chunk granularity, so they cannot tell.
   */
  private static void awaitOpenMembersAbove(QueryResult result, long bytes)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (result.holder().governor().resultRegion().openMemberBytes() <= bytes) {
      assertTrue(System.nanoTime() < deadline, "open result slices stayed at " + bytes);
      Thread.sleep(5);
    }
  }

  @Test
  @Timeout(60)
  void aDeniedAdmissionRunsNoOperatorAndCountsADenial() {
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(), options(2, 256 * MIB, Duration.ofMillis(200)));
        Connection connection = database.connect()) {
      PreparedStatement statement =
          connection.prepare("MATCH (p:Person) WHERE p.firstName = 'First001' RETURN p.ID");
      MemoryManager.Holder hog = fillBudget(database, MIB);
      MemoryStatus before = database.memoryStatus();
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, () -> connection.execute(statement));
      assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
      assertEquals(QueryExecutionException.NO_OPERATOR, failure.operatorId());
      assertEquals(-1, failure.pipelineId(), "no pipeline started");
      MemoryBudgetExceededException denied =
          assertInstanceOf(MemoryBudgetExceededException.class, failure.getCause());
      assertEquals(MemoryPool.EXECUTION, denied.pool());
      assertEquals(2 * MIB, denied.requestedBytes(), "one credit chunk per worker");
      assertTrue(denied.getMessage().contains("'hog' EXECUTION"), denied.getMessage());
      assertTrue(denied.getMessage().contains("budget " + 256 * MIB), denied.getMessage());
      MemoryStatus after = database.memoryStatus();
      // Execution pressure may evict unpinned page-cache frames before the denial.
      assertEquals(
          before.totalBytes() - before.pool(MemoryPool.PAGE_CACHE).currentBytes(),
          after.totalBytes() - after.pool(MemoryPool.PAGE_CACHE).currentBytes(),
          "nothing of the query stays reserved");
      assertEquals(0, database.pageCacheStatus().outstandingPins());
      assertEquals(
          before.pool(MemoryPool.EXECUTION).denialCount() + 1,
          after.pool(MemoryPool.EXECUTION).denialCount());
      assertEquals(
          before.pool(MemoryPool.EXECUTION).waitCount() + 1,
          after.pool(MemoryPool.EXECUTION).waitCount());
      assertEquals(holderNames(before), holderNames(after));
      database.memory().release(hog, hog.bytes());
      try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
        assertEquals(11, result.rowCount(), "admission succeeds once memory is free");
      }
    }
  }

  @Test
  @Timeout(60)
  void admissionWaitsForTheMinimumAndRunsToCompletion() throws Exception {
    try (Database database =
            Database.open(
                NativeFixtures.bulkDatabase(), options(2, 256 * MIB, Duration.ofSeconds(20)));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(BULK_QUERY);
      MemoryManager.Holder hog = fillBudget(database, MIB);
      CompletableFuture<Long> rows =
          CompletableFuture.supplyAsync(
              () -> {
                try (QueryResults.Rows result =
                    QueryResults.materialize(connection.execute(statement))) {
                  return result.rowCount();
                }
              });
      awaitWaits(database, 1);
      assertFalse(rows.isDone(), "admission waits for its minimum");
      database.memory().release(hog, hog.bytes());
      assertEquals(131_080, rows.get(30, TimeUnit.SECONDS));
    }
  }

  @Test
  @Timeout(60)
  void cancellingAQueryWaitingForMemoryEndsWithTheCancellationOutcome() throws Exception {
    try (Database database =
            Database.open(
                NativeFixtures.bulkDatabase(), options(1, 256 * MIB, Duration.ofSeconds(30)));
        Connection connection = database.connect()) {
      // A query that reads no page: its first result batch is its first reservation beyond the
      // minimum. Exactly the one-worker minimum stays free and the page cache holds nothing to
      // evict, so admission succeeds and the result batch must wait.
      PreparedStatement statement = connection.prepare("RETURN 1");
      database.pageCache().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
      MemoryManager.Holder hog = fillBudget(database, MIB);
      CompletableFuture<RuntimeException> outcome =
          CompletableFuture.supplyAsync(
              () -> {
                List<ResultBatch> kept = new ArrayList<>();
                try (QueryResult result = connection.execute(statement)) {
                  for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
                    kept.add(batch);
                  }
                  return null;
                } catch (RuntimeException failure) {
                  return failure;
                } finally {
                  for (ResultBatch batch : kept) {
                    batch.close();
                  }
                }
              });
      awaitWaits(database, 1, MemoryPool.CLIENT_RESULTS);
      long cancelledAt = System.nanoTime();
      connection.interrupt();
      RuntimeException failure = outcome.get(10, TimeUnit.SECONDS);
      assertTrue(System.nanoTime() - cancelledAt < TimeUnit.SECONDS.toNanos(5));
      QueryExecutionException cancelled = assertInstanceOf(QueryExecutionException.class, failure);
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      assertEquals(0, database.memoryStatus().pool(MemoryPool.EXECUTION).denialCount());
      assertEquals(0, database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
      assertFalse(
          holderNames(database.memoryStatus()).stream().anyMatch(n -> n.startsWith("result ")));
      database.memory().release(hog, hog.bytes());
      assertEquals(
          0, database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes(), "all returned");
    }
  }

  /** Waits until {@code EXECUTION} counted at least {@code waits} waits; bounded. */
  private static void awaitWaits(Database database, long waits) throws InterruptedException {
    awaitWaits(database, waits, MemoryPool.EXECUTION);
  }

  /** Waits until {@code pools} together counted at least {@code waits} waits; bounded. */
  private static void awaitWaits(Database database, long waits, MemoryPool... pools)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long counted = 0;
      for (MemoryPool pool : pools) {
        counted += database.memoryStatus().pool(pool).waitCount();
      }
      if (counted >= waits) {
        return;
      }
      assertTrue(System.nanoTime() < deadline, "no reservation started waiting");
      Thread.sleep(5);
    }
  }

  @Test
  void openFailureLeavesTheBudgetWithoutHolders(@TempDir Path directory) throws IOException {
    Path garbage = directory.resolve("garbage-db");
    Files.write(garbage, new byte[64 * 1024]);
    MemoryManager memory = new MemoryManager(256 * MIB, Long.MAX_VALUE, Duration.ofSeconds(1));
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () -> Database.open(garbage, DatabaseOptions.defaults(), memory));
    assertEquals(0, failure.getSuppressed().length, "no leak was reported");
    assertEquals(List.of(), memory.status().holders());
    assertEquals(0, memory.totalBytes());
    assertTrue(memory.isClosed());
  }

  @Test
  @Timeout(120)
  void concurrentQueriesNeverExceedTheBudget() throws Exception {
    Path path = NativeFixtures.bulkDatabase();
    long derived;
    long peak;
    // Calibrate: one query's peak demand under a generous budget. Its EXECUTION demand stays
    // within its minimum (one credit chunk per worker); its result batches in flight vary with how
    // fast the consumer drains them, up to the hand-off's capacity plus one batch per worker and
    // the one the consumer holds.
    try (Database database =
            Database.open(
                path,
                withoutStatisticsPasses(
                    options(2, 1L << 30, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT)));
        Connection connection = database.connect();
        QueryResults.Rows ignored = QueryResults.materialize(connection.query(BULK_QUERY))) {
      derived = database.memoryStatus().pool(MemoryPool.DERIVED).highWaterBytes();
      peak =
          database.memoryStatus().pool(MemoryPool.EXECUTION).highWaterBytes()
              + database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).highWaterBytes();
    }
    // Four concurrent queries demand four peaks. The budget fits one query's minimum and almost a
    // second one, never two: a running query always has a whole minimum less one byte of headroom
    // for its result batches and page frames, so it completes, while the other connections
    // contend for admission and either wait for it to end or are denied. A budget that admitted
    // two minimums would let a third admission take the headroom running queries need.
    long floor = 2 * Limits.WORKER_CREDIT_CHUNK_BYTES;
    long budget = derived + 2 * floor - 1;
    assertTrue(peak < budget - derived, "one query's peak " + peak + " fits the budget");
    int connections = 4;
    try (Database database =
        Database.open(path, withoutStatisticsPasses(options(2, budget, Duration.ofMillis(500))))) {
      ExecutorService executor = Executors.newFixedThreadPool(connections + 1);
      try {
        AtomicBoolean done = new AtomicBoolean();
        AtomicInteger violations = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger denied = new AtomicInteger();
        List<Future<?>> queries = new ArrayList<>();
        for (int c = 0; c < connections; c++) {
          queries.add(
              executor.submit(
                  () -> {
                    try (Connection connection = database.connect()) {
                      PreparedStatement statement = connection.prepare(BULK_QUERY);
                      for (int run = 0; run < 3; run++) {
                        try (QueryResults.Rows result =
                            QueryResults.materialize(connection.execute(statement))) {
                          assertEquals(131_080, result.rowCount());
                          completed.incrementAndGet();
                        } catch (QueryExecutionException failure) {
                          assertEquals(
                              QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
                          assertTrue(managedDenial(failure), String.valueOf(failure));
                          denied.incrementAndGet();
                        }
                      }
                    }
                    return null;
                  }));
        }
        Future<?> sampler =
            executor.submit(
                () -> {
                  while (!done.get() && !Thread.currentThread().isInterrupted()) {
                    if (database.memory().totalBytes() > budget) {
                      violations.incrementAndGet();
                    }
                  }
                  return null;
                });
        try {
          for (Future<?> query : queries) {
            query.get(100, TimeUnit.SECONDS);
          }
        } finally {
          done.set(true);
        }
        sampler.get(10, TimeUnit.SECONDS);
        assertEquals(0, violations.get(), "the total exceeded the budget");
        assertEquals(connections * 3, completed.get() + denied.get());
        assertTrue(completed.get() > 0, "the admitted query always completes");
        MemoryStatus status = database.memoryStatus();
        assertEquals(0, status.pool(MemoryPool.EXECUTION).currentBytes());
        assertEquals(0, status.pool(MemoryPool.CLIENT_RESULTS).currentBytes());
        assertTrue(
            status.pool(MemoryPool.PAGE_CACHE).currentBytes()
                <= status.pool(MemoryPool.PAGE_CACHE).shareBytes());
        assertEquals(0, database.pageCacheStatus().outstandingPins());
      } finally {
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
      }
    }
  }

  /**
   * Whether {@code failure} is a managed memory error: a budget denial, or the deterministic
   * memory-limit diagnostic of a page cache whose pool admits no further block because result
   * batches and executions hold the rest of the budget (storage page-access spec).
   */
  private static boolean managedDenial(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof MemoryBudgetExceededException) {
        return true;
      }
      if (cause instanceof MemoryLimitExceededException
          && String.valueOf(cause.getMessage()).startsWith("page cache of ")) {
        return true;
      }
    }
    return false;
  }

  @Test
  @Timeout(60)
  void twoDatabasesHaveIndependentBudgets() {
    Path path = NativeFixtures.bulkDatabase();
    try (Database first = Database.open(path, options(1, 256 * MIB, Duration.ofMillis(200)));
        Database second = Database.open(path, options(1, 256 * MIB, Duration.ofMillis(200)));
        Connection connection = second.connect()) {
      MemoryManager.Holder hog = fillBudget(first, 0);
      long firstTotal = first.memoryStatus().totalBytes();
      long start = System.nanoTime();
      try (QueryResult result = connection.query(BULK_QUERY)) {
        ResultBatch taken = result.next();
        assertTrue(second.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes() > 0);
        long rows = taken.rowCount();
        taken.close();
        for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
          rows += batch.rowCount();
          batch.close();
        }
        assertEquals(131_080, rows);
      }
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(30));
      assertEquals(0, second.memoryStatus().pool(MemoryPool.EXECUTION).waitCount());
      assertEquals(firstTotal, first.memoryStatus().totalBytes());
      assertEquals(0, first.memoryStatus().pool(MemoryPool.EXECUTION).waitCount());
      first.memory().release(hog, hog.bytes());
    }
  }

  @Test
  @Timeout(60)
  void rebuiltIndexBytesLiveUnderTheirOwnDerivedHolder() {
    Database database =
        Database.open(
            indexDatabase(), options(1, 1L << 30, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT));
    try (Connection connection = database.connect()) {
      MemoryStatus opened = database.memoryStatus();
      assertTrue(holderNames(opened).contains("rebuilt indexes"));
      assertTrue(holderNames(opened).contains("planner statistics"));
      assertFalse(holderNames(opened).contains("database derived"));
      assertEquals(0, holderBytes(opened, "rebuilt indexes"));
      long executionBefore = opened.pool(MemoryPool.EXECUTION).currentBytes();
      try (QueryResults.Rows result = QueryResults.materialize(connection.query(STRING_PK_QUERY))) {
        assertEquals(1, result.rowCount());
        assertEquals("beta", result.getString(0, 0));
        assertTrue(result.renderProfile().contains("indexMode=REBUILT"), result.renderProfile());
      }
      MemoryStatus after = database.memoryStatus();
      long rebuilt = holderBytes(after, "rebuilt indexes");
      assertTrue(rebuilt > 0, "the rebuild is held under 'rebuilt indexes'");
      // Lookup scratch was the query's EXECUTION memory, released with the query.
      assertEquals(
          rebuilt + holderBytes(after, "planner statistics"),
          after.pool(MemoryPool.DERIVED).currentBytes(),
          "DERIVED holds only rebuilt index and statistics memory");
      assertEquals(executionBefore, after.pool(MemoryPool.EXECUTION).currentBytes());
      try (QueryResults.Rows again = QueryResults.materialize(connection.query(STRING_PK_QUERY))) {
        assertEquals(1, again.rowCount());
      }
      assertEquals(rebuilt, holderBytes(database.memoryStatus(), "rebuilt indexes"));
    }
    database.close();
    MemoryStatus closed = database.memoryStatus();
    assertEquals(0, closed.pool(MemoryPool.DERIVED).currentBytes());
    assertEquals(List.of(), closed.holders());
  }

  @Test
  @Timeout(60)
  void indexReadScratchIsHeldUnderTheQueryHolderAndNeverInDerived() {
    try (Database database =
        Database.open(
            indexDatabase(), options(1, 1L << 30, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT))) {
      NodeTableSource stringPk = null;
      for (NodeTableSource table : database.storage().nodeTables().values()) {
        if (table.tableName().equals("StringPk")) {
          stringPk = table;
        }
      }
      assertTrue(stringPk != null, "the fixture declares StringPk");
      MemoryStatus before = database.memoryStatus();
      // The governor a connection creates for one query, as the scan operator's worker sees it.
      MemoryGovernor query =
          MemoryGovernor.child(
              database.memory(),
              MemoryPool.EXECUTION,
              "query 4242",
              database.memory().queryLimitBytes(),
              0,
              new MemoryMetrics());
      try (MemoryScope scope = MemoryScope.create("query 4242", ScopeRole.QUERY);
          IndexProbeContext context =
              stringPk.newIndexReadContext(new GovernedMemory(query, scope))) {
        assertTrue(context.reservedBytes() > 0);
        MemoryStatus reading = database.memoryStatus();
        assertEquals(context.reservedBytes(), holderBytes(reading, "query 4242"));
        assertEquals(
            before.pool(MemoryPool.DERIVED).currentBytes(),
            reading.pool(MemoryPool.DERIVED).currentBytes(),
            "read scratch is never DERIVED memory");
        assertEquals(
            before.pool(MemoryPool.EXECUTION).currentBytes() + context.reservedBytes(),
            reading.pool(MemoryPool.EXECUTION).currentBytes());
      }
      assertEquals(0, holderBytes(database.memoryStatus(), "query 4242"));
      query.close();
      assertFalse(holderNames(database.memoryStatus()).contains("query 4242"));
    }
  }

  @Test
  @Timeout(60)
  void executionPressureEvictsAnUnpinnedRebuiltIndexWithoutWaiting() {
    try (Database database =
            Database.open(indexDatabase(), options(1, 64 * MIB, Duration.ofSeconds(20)));
        Connection connection = database.connect()) {
      List<String> expected;
      try (QueryResults.Rows result = QueryResults.materialize(connection.query(STRING_PK_QUERY))) {
        expected = List.of(result.getString(0, 0), String.valueOf(result.getLong(0, 1)));
      }
      // Drop every unpinned page first; the page cache keeps only its fixed frame table.
      database.pageCache().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
      MemoryStatus before = database.memoryStatus();
      long rebuilt = holderBytes(before, "rebuilt indexes");
      assertTrue(rebuilt > 0);
      MemoryManager memory = database.memory();
      MemoryManager.Holder hog = fillBudget(database, 0);
      MemoryManager.Holder request = memory.createHolder("pressure", MemoryPool.EXECUTION);
      // The page cache has no evictable block left, so the whole shortfall reaches DERIVED.
      assertEquals(0, database.pageCacheStatus().blocks());
      memory.reserve(request, rebuilt);
      MemoryStatus pressured = database.memoryStatus();
      assertEquals(
          before.pool(MemoryPool.EXECUTION).waitCount(),
          pressured.pool(MemoryPool.EXECUTION).waitCount(),
          "the reservation succeeded without waiting");
      assertEquals(0, holderBytes(pressured, "rebuilt indexes"));
      assertEquals(
          before.pool(MemoryPool.DERIVED).evictionCount() + 1,
          pressured.pool(MemoryPool.DERIVED).evictionCount());
      assertEquals(
          before.pool(MemoryPool.DERIVED).evictedBytes() + rebuilt,
          pressured.pool(MemoryPool.DERIVED).evictedBytes());
      memory.release(request, request.bytes());
      request.close();
      memory.release(hog, hog.bytes());
      hog.close();
      try (QueryResults.Rows result = QueryResults.materialize(connection.query(STRING_PK_QUERY))) {
        assertEquals(
            expected, List.of(result.getString(0, 0), String.valueOf(result.getLong(0, 1))));
        assertTrue(result.renderProfile().contains("indexMode=REBUILT"), result.renderProfile());
      }
      assertEquals(rebuilt, holderBytes(database.memoryStatus(), "rebuilt indexes"));
    }
  }

  /**
   * A rebuild the {@code DERIVED} share denies during a primary-key lookup degrades the running
   * query to a scan of the key column, disclosed as {@code SCAN} with its counters; the next plan
   * scans; once the back-off passed and the bytes are free, the planner's access-path read retries
   * the rebuild and the lookup reads it again.
   */
  @Test
  @Timeout(60)
  void aRebuildDeniedDuringAQueryDegradesToAScanAndIsRetriedAtPrepare() throws Exception {
    try (Database database =
            Database.open(indexDatabase(), options(1, 64 * MIB, Duration.ofSeconds(20)));
        Connection connection = database.connect()) {
      // Collect the table's statistics first, so the full share does not deny them.
      try (QueryResults.Rows warm =
          QueryResults.materialize(connection.query("MATCH (n:StringPk) RETURN count(*)"))) {
        assertEquals(1, warm.rowCount());
      }
      MemoryManager memory = database.memory();
      MemoryManager.Holder hog = memory.createHolder("derived hog", MemoryPool.DERIVED);
      memory.reserve(
          hog, memory.shareBytes(MemoryPool.DERIVED) - memory.currentBytes(MemoryPool.DERIVED));
      try (QueryResults.Rows result = QueryResults.materialize(connection.query(STRING_PK_QUERY))) {
        assertEquals(1, result.rowCount());
        assertEquals("beta", result.getString(0, 0));
        String profile = result.renderProfile();
        assertTrue(profile.contains("PRIMARY_KEY_SCAN_NODE_TABLE"), profile);
        assertTrue(profile.contains("indexMode=SCAN"), profile);
        assertTrue(profile.contains("index_rebuild_denials=1"), profile);
        assertTrue(profile.contains("index_scan_lookups=1"), profile);
      }
      assertEquals(0, holderBytes(database.memoryStatus(), "rebuilt indexes"));
      long tableId = -1;
      for (NodeTableSource table : database.storage().nodeTables().values()) {
        if (table.tableName().equals("StringPk")) {
          tableId = table.tableId();
        }
      }
      String reason = database.indexDescriptors(tableId).getFirst().accessPath().reason();
      // The back-off runs from the denial inside the query, not from the query's start; the
      // reason gives what remains of it, rounded up to whole milliseconds.
      long readAt = System.nanoTime();
      String retryPrefix = "rebuild denied; retry after ";
      assertTrue(reason.startsWith(retryPrefix), reason);
      long remainingMillis =
          Long.parseLong(reason.substring(retryPrefix.length(), reason.indexOf(" ms")));
      assertTrue(remainingMillis <= 1_000, reason);
      long backoffEnds = readAt + TimeUnit.MILLISECONDS.toNanos(remainingMillis);
      memory.release(hog, hog.bytes());
      hog.close();
      if (backoffEnds - System.nanoTime() > TimeUnit.MILLISECONDS.toNanos(500)) {
        // Well before the back-off ends the plan scans with a filter, with the same row.
        try (QueryResults.Rows result =
            QueryResults.materialize(connection.query(STRING_PK_QUERY))) {
          assertEquals("beta", result.getString(0, 0));
          String profile = result.renderProfile();
          assertFalse(profile.contains("PRIMARY_KEY_SCAN_NODE_TABLE"), profile);
          assertFalse(profile.contains("indexMode=REBUILT"), profile);
        }
      }
      long waitNanos = backoffEnds - System.nanoTime();
      if (waitNanos > 0) {
        Thread.sleep(TimeUnit.NANOSECONDS.toMillis(waitNanos) + 50);
      }
      try (QueryResults.Rows result = QueryResults.materialize(connection.query(STRING_PK_QUERY))) {
        assertEquals("beta", result.getString(0, 0));
        String profile = result.renderProfile();
        assertTrue(profile.contains("indexMode=REBUILT"), profile);
        assertFalse(profile.contains("index_scan_lookups"), profile);
      }
      assertTrue(holderBytes(database.memoryStatus(), "rebuilt indexes") > 0);
      assertEquals(
          "rebuilt on retry after a denied rebuild",
          database.indexDescriptors(tableId).getFirst().accessPath().reason());
    }
  }

  @Test
  @Timeout(60)
  void resultBatchesAreReservedOnlyUnderTheirOwnClientResultsHolder() {
    try (Database database =
            Database.open(
                NativeFixtures.bulkDatabase(),
                options(2, 1L << 30, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT));
        Connection first = database.connect();
        Connection second = database.connect()) {
      long executionBefore = database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes();
      QueryResult one = first.query(BULK_QUERY);
      QueryResult two = second.query("MATCH (b:bulk) WHERE b.id < 10 RETURN b.id");
      List<ResultBatch> oneBatches = drainKeeping(one);
      List<ResultBatch> twoBatches = drainKeeping(two);
      MemoryStatus open = database.memoryStatus();
      assertEquals(executionBefore, open.pool(MemoryPool.EXECUTION).currentBytes());
      List<MemoryStatus.HolderStatus> results = new ArrayList<>();
      for (MemoryStatus.HolderStatus holder : open.holders()) {
        if (holder.name().startsWith("result ")) {
          assertEquals(MemoryPool.CLIENT_RESULTS, holder.pool());
          results.add(holder);
        }
        assertFalse(holder.name().startsWith("query "), holder.name());
      }
      assertEquals(2, results.size(), String.valueOf(results));
      assertFalse(results.get(0).name().equals(results.get(1).name()));
      // Each result's batches are slices of its own stream region, reserved at
      // chunk granularity under its own holder.
      long oneBytes = one.holder().governor().outstandingBytes();
      long twoBytes = two.holder().governor().outstandingBytes();
      assertTrue(oneBytes >= retained(oneBatches));
      assertTrue(twoBytes >= retained(twoBatches));
      assertEquals(oneBytes, holderBytes(open, "result " + one.executionId()));
      assertEquals(twoBytes, holderBytes(open, "result " + two.executionId()));
      assertEquals(oneBytes + twoBytes, open.pool(MemoryPool.CLIENT_RESULTS).currentBytes());
      assertEquals(131_080, rows(oneBatches));
      assertEquals(10, rows(twoBatches));
      assertTrue(oneBatches.getFirst().getLong(0, 0) >= 0, "rows readable after query cleanup");

      one.close();
      assertEquals(
          oneBytes,
          holderBytes(database.memoryStatus(), "result " + one.executionId()),
          "taken batches keep their bytes after the result closed");
      for (ResultBatch batch : oneBatches) {
        batch.close();
      }
      MemoryStatus afterOne = database.memoryStatus();
      assertEquals(
          open.pool(MemoryPool.CLIENT_RESULTS).currentBytes() - oneBytes,
          afterOne.pool(MemoryPool.CLIENT_RESULTS).currentBytes());
      assertEquals(1, holderNames(afterOne).stream().filter(n -> n.startsWith("result ")).count());
      two.close();
      for (ResultBatch batch : twoBatches) {
        batch.close();
      }
      MemoryStatus closed = database.memoryStatus();
      assertEquals(0, closed.pool(MemoryPool.CLIENT_RESULTS).currentBytes());
      assertFalse(holderNames(closed).stream().anyMatch(n -> n.startsWith("result ")));
    }
  }

  private static List<ResultBatch> drainKeeping(QueryResult result) {
    List<ResultBatch> batches = new ArrayList<>();
    for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
      batches.add(batch);
    }
    return batches;
  }

  private static long retained(List<ResultBatch> batches) {
    long bytes = 0;
    for (ResultBatch batch : batches) {
      bytes += batch.retainedBytes();
    }
    return bytes;
  }

  private static long rows(List<ResultBatch> batches) {
    long rows = 0;
    for (ResultBatch batch : batches) {
      rows += batch.rowCount();
    }
    return rows;
  }

  @Test
  @Timeout(60)
  void aFailedQueryCreatesNoResultHolder() {
    try (Database database =
            Database.open(
                NativeFixtures.bulkDatabase(),
                options(1, 1L << 30, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT)
                    .withQueryMemoryLimitBytes(64 * 1024));
        Connection connection = database.connect()) {
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, () -> connection.query(BULK_QUERY));
      assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
      MemoryStatus after = database.memoryStatus();
      assertEquals(0, after.pool(MemoryPool.CLIENT_RESULTS).currentBytes());
      assertFalse(holderNames(after).stream().anyMatch(n -> n.startsWith("result ")));
      assertEquals(0, after.pool(MemoryPool.EXECUTION).currentBytes());
    }
  }
}
