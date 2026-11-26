package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import java.time.Duration;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link Connection#close()} against an execution that entered {@link Connection#execute} but has
 * not yet published its execution context: the close is never lost, and the execution fails with
 * the cancellation diagnostic before any operator runs.
 */
class ConnectionCloseTest {

  private static final long MIB = 1L << 20;
  private static final String BULK_QUERY = "MATCH (b:bulk) RETURN b.id";

  private static DatabaseOptions options(int threads, long budget) {
    return DatabaseOptions.defaults()
        .withExecution(new ExecutionOptions(threads, Duration.ofMinutes(2), Duration.ofSeconds(30)))
        .withMemoryBudgetBytes(budget)
        .withMemoryWaitTimeout(Duration.ofSeconds(20));
  }

  @Test
  @Timeout(60)
  void aCloseWhileTheExecutionWaitsForAdmissionCancelsIt() throws Exception {
    try (Database database = Database.open(NativeFixtures.bulkDatabase(), options(2, 256 * MIB));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(BULK_QUERY);
      MemoryManager memory = database.memory();
      MemoryManager.Holder hog = memory.createHolder("hog", MemoryPool.EXECUTION);
      // Leaves less than the two-worker minimum free: admission waits, with no context published.
      memory.reserve(hog, memory.budgetBytes() - memory.totalBytes() - MIB);
      CompletableFuture<RuntimeException> outcome =
          CompletableFuture.supplyAsync(
              () -> {
                try (QueryResults.Rows ignored =
                    QueryResults.materialize(connection.execute(statement))) {
                  return null;
                } catch (RuntimeException failure) {
                  return failure;
                }
              });
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (database.memoryStatus().pool(MemoryPool.EXECUTION).waitCount() < 1) {
        assertTrue(System.nanoTime() < deadline, "admission never started waiting");
        Thread.sleep(5);
      }
      connection.close();
      memory.release(hog, hog.bytes());
      RuntimeException failure = outcome.get(30, TimeUnit.SECONDS);
      QueryExecutionException cancelled = assertInstanceOf(QueryExecutionException.class, failure);
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      assertEquals(0, database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).highWaterBytes());
      IllegalStateException closed =
          assertThrows(IllegalStateException.class, () -> connection.execute(statement));
      assertTrue(closed.getMessage().contains("connection is closed"), closed.getMessage());
    }
  }

  @Test
  @Timeout(120)
  void aCloseRacingTheStartOfAnExecutionIsNeverLost() throws Exception {
    SplittableRandom random = new SplittableRandom(0x34C105EL);
    int cancelledRuns = 0;
    try (Database database = Database.open(NativeFixtures.bulkDatabase(), options(2, 1L << 30))) {
      for (int iteration = 0; iteration < 200; iteration++) {
        Connection connection = database.connect();
        PreparedStatement statement = connection.prepare(BULK_QUERY);
        CountDownLatch start = new CountDownLatch(1);
        int spins = random.nextInt(20_000);
        CompletableFuture<RuntimeException> outcome =
            CompletableFuture.supplyAsync(
                () -> {
                  start.countDown();
                  try (QueryResults.Rows result =
                      QueryResults.materialize(connection.execute(statement))) {
                    assertEquals(131_080, result.rowCount());
                    return null;
                  } catch (RuntimeException failure) {
                    return failure;
                  }
                });
        assertTrue(start.await(10, TimeUnit.SECONDS));
        for (int spin = 0; spin < spins; spin++) {
          Thread.onSpinWait();
        }
        connection.close();
        RuntimeException failure = outcome.get(30, TimeUnit.SECONDS);
        if (failure instanceof QueryExecutionException execution) {
          assertEquals(QueryExecutionException.CANCELLED, execution.diagnosticId());
          cancelledRuns++;
        } else if (failure != null) {
          // The close landed before execute's entry check: nothing ran.
          IllegalStateException closed = assertInstanceOf(IllegalStateException.class, failure);
          assertTrue(closed.getMessage().contains("connection is closed"), closed.getMessage());
        }
        assertThrows(IllegalStateException.class, () -> connection.execute(statement));
      }
      assertTrue(cancelledRuns > 0, "some closes landed while an execution was running");
      assertFalse(
          database.memoryStatus().holders().stream().anyMatch(h -> h.name().startsWith("result ")),
          "no result holder outlives its execution");
    }
  }

  private static boolean holds(Database database, String prefix) {
    return database.memoryStatus().holders().stream()
        .anyMatch(holder -> holder.name().startsWith(prefix));
  }

  @Test
  @Timeout(60)
  void theConnectionIsReusableOnceProductionEndedWithBatchesStillUntaken() throws Exception {
    try (Database database = Database.open(NativeFixtures.bulkDatabase(), options(2, 256 * MIB));
        Connection connection = database.connect()) {
      // Ten rows: one batch, which the hand-off holds untaken after production ended.
      QueryResult first = connection.query("MATCH (b:bulk) WHERE b.id < 10 RETURN b.id");
      assertTrue(first.awaitProductionEnded(TimeUnit.SECONDS.toNanos(20)));
      assertFalse(holds(database, "query "), "production released its EXECUTION holder");
      assertTrue(holds(database, "result " + first.executionId()), "the untaken batch is held");
      try (QueryResults.Rows second =
          QueryResults.materialize(connection.query("MATCH (b:bulk) WHERE b.id < 5 RETURN b.id"))) {
        assertEquals(5, second.rowCount(), "the same connection executes again");
      }
      try (QueryResults.Rows rows = QueryResults.materialize(first)) {
        assertEquals(10, rows.rowCount(), "the first result's batch is still delivered");
      }
      assertFalse(holds(database, "result "));
    }
  }

  @Test
  @Timeout(60)
  void aFailureBeforeTheFirstBatchFailsExecuteWithNoResultHolder() {
    DatabaseOptions limited = options(1, 256 * MIB).withQueryMemoryLimitBytes(64 * 1024);
    // Pins the default capacity: the 64 KiB limit is sized for its batches.
    limited =
        limited.withExecution(
            limited.execution().withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY));
    try (Database database = Database.open(NativeFixtures.bulkDatabase(), limited);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(BULK_QUERY);
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, () -> connection.execute(statement));
      assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
      assertFalse(holds(database, "result "), "no result holder");
      assertFalse(holds(database, "query "), "production ended before execute failed");
      assertEquals(0, database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
      // The slot was released with production: the connection runs the next statement.
      try (QueryResults.Rows rows = QueryResults.materialize(connection.query("RETURN 1"))) {
        assertEquals(1, rows.rowCount());
      }
    }
  }
}
