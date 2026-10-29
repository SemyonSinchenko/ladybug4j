package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryBudgetExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryBudgetLeakException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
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

  /** Fills the free budget with an {@code EXECUTION} holder, leaving {@code leaveFree} bytes. */
  private static MemoryManager.Holder fillBudget(Database database, long leaveFree) {
    MemoryManager memory = database.memory();
    MemoryManager.Holder hog = memory.createHolder("hog", MemoryPool.EXECUTION);
    memory.reserve(hog, memory.budgetBytes() - memory.totalBytes() - leaveFree);
    return hog;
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
            ReadOnlyApiTest.benchmarkDatabase(),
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
  void statusAfterAQueryAndCleanClose() {
    Database database =
        Database.open(
            ReadOnlyApiTest.bulkDatabase(),
            options(2, 1L << 30, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT));
    long before;
    try (Connection connection = database.connect()) {
      before = database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes();
      try (QueryResult result = connection.query(BULK_QUERY)) {
        assertEquals(131_080, result.rowCount());
        MemoryStatus during = database.memoryStatus();
        assertTrue(holderNames(during).stream().anyMatch(name -> name.startsWith("query ")));
        assertTrue(during.pool(MemoryPool.EXECUTION).currentBytes() > before, "result bytes");
      }
      MemoryStatus after = database.memoryStatus();
      assertEquals(before, after.pool(MemoryPool.EXECUTION).currentBytes());
      // The peak covers at least the floor of one chunk per worker plus the result.
      assertTrue(after.pool(MemoryPool.EXECUTION).highWaterBytes() >= 2 * MIB);
      assertFalse(holderNames(after).stream().anyMatch(name -> name.startsWith("query ")));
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
  void anUnclosedResultIsReportedAtCloseAndMayStillBeReleased() {
    Database database =
        Database.open(
            ReadOnlyApiTest.bulkDatabase(),
            options(2, 1L << 30, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT));
    Connection connection = database.connect();
    QueryResult result = connection.query(BULK_QUERY);
    long resultBytes = database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes();
    MemoryBudgetLeakException leak = assertThrows(MemoryBudgetLeakException.class, database::close);
    assertEquals(1, leak.holders().size(), leak.getMessage());
    MemoryStatus.HolderStatus holder = leak.holders().getFirst();
    assertTrue(holder.name().startsWith("query "), holder.name());
    assertEquals(MemoryPool.EXECUTION, holder.pool());
    assertEquals(resultBytes, holder.bytes());
    assertTrue(leak.getMessage().contains(holder.name()), leak.getMessage());
    // The file, indexes, and workers were released before the leak was reported.
    assertThrows(FormatException.class, () -> database.file().acquireReadSnapshot());
    assertEquals(0, database.memoryStatus().pool(MemoryPool.DERIVED).currentBytes());
    // A late close of the result succeeds and returns its bytes.
    assertEquals(131_080, result.rowCount());
    result.close();
    assertEquals(0, database.memoryStatus().totalBytes());
    assertEquals(List.of(), database.memoryStatus().holders());
    assertThrows(
        IllegalStateException.class,
        () -> database.memory().createHolder("late", MemoryPool.EXECUTION));
    assertThrows(IllegalStateException.class, () -> connection.query(BULK_QUERY));
  }

  @Test
  @Timeout(60)
  void aDeniedAdmissionRunsNoOperatorAndCountsADenial() {
    try (Database database =
            Database.open(
                ReadOnlyApiTest.benchmarkDatabase(),
                options(2, 256 * MIB, Duration.ofMillis(200)));
        Connection connection = database.connect()) {
      PreparedStatement statement =
          connection.prepare("MATCH (p:Person) WHERE p.firstName = 'First001' RETURN p.ID");
      MemoryManager.Holder hog = fillBudget(database, MIB);
      MemoryStatus before = database.memoryStatus();
      long start = System.nanoTime();
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, () -> connection.execute(statement));
      assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(200));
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
      try (QueryResult result = connection.execute(statement)) {
        assertEquals(11, result.rowCount(), "admission succeeds once memory is free");
      }
    }
  }

  @Test
  @Timeout(60)
  void admissionWaitsForTheMinimumAndRunsToCompletion() throws Exception {
    try (Database database =
            Database.open(
                ReadOnlyApiTest.bulkDatabase(), options(2, 256 * MIB, Duration.ofSeconds(20)));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(BULK_QUERY);
      MemoryManager.Holder hog = fillBudget(database, MIB);
      CompletableFuture<Long> rows =
          CompletableFuture.supplyAsync(
              () -> {
                try (QueryResult result = connection.execute(statement)) {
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
                ReadOnlyApiTest.bulkDatabase(), options(1, 256 * MIB, Duration.ofSeconds(30)));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(BULK_QUERY);
      // Exactly the one-worker minimum stays free: admission succeeds, execution must wait.
      MemoryManager.Holder hog = fillBudget(database, MIB);
      CompletableFuture<RuntimeException> outcome =
          CompletableFuture.supplyAsync(
              () -> {
                try (QueryResult ignored = connection.execute(statement)) {
                  return null;
                } catch (RuntimeException failure) {
                  return failure;
                }
              });
      awaitWaits(database, 1);
      long cancelledAt = System.nanoTime();
      connection.interrupt();
      RuntimeException failure = outcome.get(10, TimeUnit.SECONDS);
      assertTrue(System.nanoTime() - cancelledAt < TimeUnit.SECONDS.toNanos(5));
      QueryExecutionException cancelled = assertInstanceOf(QueryExecutionException.class, failure);
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      assertEquals(0, database.memoryStatus().pool(MemoryPool.EXECUTION).denialCount());
      database.memory().release(hog, hog.bytes());
      assertEquals(
          0, database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes(), "all returned");
    }
  }

  /** Waits until {@code EXECUTION} counted at least {@code waits} waits; bounded. */
  private static void awaitWaits(Database database, long waits) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (database.memoryStatus().pool(MemoryPool.EXECUTION).waitCount() < waits) {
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
    Path path = ReadOnlyApiTest.bulkDatabase();
    long derived;
    long peak;
    // Calibrate: one query's peak EXECUTION demand under a generous budget.
    try (Database database =
            Database.open(path, options(2, 1L << 30, DatabaseOptions.DEFAULT_MEMORY_WAIT_TIMEOUT));
        Connection connection = database.connect();
        QueryResult ignored = connection.query(BULK_QUERY)) {
      derived = database.memoryStatus().pool(MemoryPool.DERIVED).highWaterBytes();
      peak = database.memoryStatus().pool(MemoryPool.EXECUTION).highWaterBytes();
    }
    // Four concurrent queries demand about four peaks; the budget fits about two.
    long budget = derived + 2 * peak + peak / 2;
    int connections = 4;
    try (Database database = Database.open(path, options(2, budget, Duration.ofMillis(500)))) {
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
                        try (QueryResult result = connection.execute(statement)) {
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
        assertTrue(completed.get() > 0);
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

  private static boolean managedDenial(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof MemoryBudgetExceededException) {
        return true;
      }
    }
    return false;
  }

  @Test
  @Timeout(60)
  void twoDatabasesHaveIndependentBudgets() {
    Path path = ReadOnlyApiTest.bulkDatabase();
    try (Database first = Database.open(path, options(1, 256 * MIB, Duration.ofMillis(200)));
        Database second = Database.open(path, options(1, 256 * MIB, Duration.ofMillis(200)));
        Connection connection = second.connect()) {
      MemoryManager.Holder hog = fillBudget(first, 0);
      long firstTotal = first.memoryStatus().totalBytes();
      long start = System.nanoTime();
      try (QueryResult result = connection.query(BULK_QUERY)) {
        assertEquals(131_080, result.rowCount());
        assertTrue(second.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes() > 0);
      }
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(30));
      assertEquals(0, second.memoryStatus().pool(MemoryPool.EXECUTION).waitCount());
      assertEquals(firstTotal, first.memoryStatus().totalBytes());
      assertEquals(0, first.memoryStatus().pool(MemoryPool.EXECUTION).waitCount());
      first.memory().release(hog, hog.bytes());
    }
  }
}
