package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryBudgetLeakException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLeakException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.storage.BufferManager;
import io.github.semyonsinchenko.ladybug4j.storage.PageCachePins;
import io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The read-only main API over native fixture databases (task 6.1): typed rows from a filter query,
 * the stable hash-join diagnostic at prepare, interrupt, repeated execution of one prepared
 * statement, pending-WAL refusal at open, a bounded worker join at close (also with an execution
 * running), one execution at a time per connection, and query-scope failures that never mask the
 * execution's own failure.
 */
class ReadOnlyApiTest {

  static Path benchmarkDatabase() {
    return BinderFixtures.repositoryRoot()
        .resolve("fixtures/native-v49/optimizer/benchmark-small-db");
  }

  static Path bulkDatabase() {
    return BinderFixtures.repositoryRoot()
        .resolve("fixtures/native-v49/csr-scan/csr-scan-db/csr-scan-db");
  }

  /**
   * The exact-numeric node-scan fixture; node table {@code N} has the UINT128 column {@code u_mix}.
   */
  static Path exactNumericDatabase() {
    return BinderFixtures.repositoryRoot()
        .resolve("fixtures/native-v49/node-scan/exact-db/exact-db");
  }

  @Test
  void aFilterQueryReturnsTypedRows() {
    try (Database database = Database.open(benchmarkDatabase());
        Connection connection = database.connect();
        QueryResults.Rows result =
            QueryResults.materialize(
                connection.query(
                    "MATCH (p:Person) WHERE p.firstName = 'First001' RETURN p.ID, p.lastName"))) {
      assertEquals(2, result.columnCount());
      assertEquals("p.ID", result.columnName(0));
      assertEquals(LogicalTypeId.INT64, result.columnType(0));
      assertEquals(LogicalTypeId.STRING, result.columnType(1));
      assertEquals(11, result.rowCount());
      long[] ids = new long[11];
      for (int row = 0; row < 11; row++) {
        ids[row] = result.getLong(row, 0);
        assertTrue(result.getString(row, 1).startsWith("Last"));
      }
      Arrays.sort(ids);
      assertEquals(1000042, ids[0]);
      assertTrue(result.renderProfile().contains("SCAN_NODE_TABLE"));
    }
  }

  @Test
  void aPreparedStatementExecutesRepeatedlyWithEqualResults() {
    try (Database database = Database.open(benchmarkDatabase(), options(4));
        Connection connection = database.connect()) {
      PreparedStatement statement =
          connection.prepare(
              "MATCH (a:Person)-[s:studyAt]->(o:Organisation) RETURN a.ID, s.classYear");
      long first;
      try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
        first = checksum(result);
      }
      try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
        assertEquals(first, checksum(result));
      }
      assertTrue(statement.explain().contains("SCAN_REL_TABLE"));
    }
  }

  private static long checksum(QueryResults.Rows result) {
    long sum = 0;
    for (long row = 0; row < result.rowCount(); row++) {
      sum += result.getLong(row, 0) * 31 + result.getLong(row, 1);
    }
    return sum * 1_000_003 + result.rowCount();
  }

  @Test
  void hashJoinAggregateAndTriangleQueriesExecuteAndAnUnwindQueryFailsAtPrepare()
      throws IOException {
    String join =
        "MATCH (p:Person)-[:personIsLocatedIn]->(pl:Place) WHERE pl.name = 'Place_7' "
            + "RETURN p.ID, pl.name";
    String aggregate =
        Files.readString(
            BinderFixtures.repositoryRoot()
                .resolve("benchmark/harness/workload/queries/q12.cypher"));
    try (Database database = Database.open(benchmarkDatabase());
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(join);
      try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
        assertEquals(6, result.rowCount());
        for (long row = 0; row < result.rowCount(); row++) {
          assertEquals("Place_7", result.getString(row, 1));
        }
      }
      try (QueryResults.Rows result =
          QueryResults.materialize(connection.execute(connection.prepare(aggregate)))) {
        assertEquals(1, result.rowCount(), "an ungrouped aggregate returns one row");
        assertEquals(0, result.getLong(0, 0), "no comment matches q12 in the small database");
      }
      // A triangle closes through a hash join while intersections are not costed (change 141).
      String triangle =
          "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:knows]->(c) "
              + "RETURN a.ID, b.ID, c.ID";
      try (QueryResults.Rows ignored =
          QueryResults.materialize(connection.execute(connection.prepare(triangle)))) {
        // Executing to the end is the point; NativeOracleTest pins triangle results.
      }
      UnsupportedFeatureException unwind =
          assertThrows(
              UnsupportedFeatureException.class,
              () -> connection.prepare("UNWIND [1, 2] AS x RETURN x"));
      assertEquals("LBJ-parser-unsupported-clauses", unwind.diagnosticId());
    }
  }

  @Test
  @Timeout(60)
  void interruptCancelsARunningExecution() throws Exception {
    try (Database database = Database.open(bulkDatabase(), options(2));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare("MATCH (b:bulk) RETURN b.id");
      AtomicBoolean done = new AtomicBoolean();
      CompletableFuture<QueryExecutionException> cancelled =
          CompletableFuture.supplyAsync(
              () -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                try {
                  while (System.nanoTime() < deadline) {
                    try (QueryResults.Rows ignored =
                        QueryResults.materialize(connection.execute(statement))) {
                      // Completed before the interrupt landed; try again.
                    } catch (QueryExecutionException failure) {
                      return failure;
                    }
                  }
                  return null;
                } finally {
                  done.set(true);
                }
              });
      while (!done.get()) {
        connection.interrupt();
        Thread.onSpinWait();
      }
      QueryExecutionException failure = cancelled.get(50, TimeUnit.SECONDS);
      assertEquals(QueryExecutionException.CANCELLED, failure.diagnosticId());
      try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
        assertEquals(131_080, result.rowCount(), "the connection stays usable after a cancel");
      }
    }
  }

  @Test
  void aPendingWalIsRefusedAtOpenWithNoFileModified(@TempDir Path directory) throws IOException {
    Path copy = directory.resolve("benchmark-small-db");
    Files.copy(benchmarkDatabase(), copy);
    Path wal = copy.resolveSibling("benchmark-small-db.wal");
    Files.write(wal, new byte[] {7});
    byte[] before = Files.readAllBytes(copy);
    assertThrows(PendingWalArtifacts.PendingArtifactException.class, () -> Database.open(copy));
    assertTrue(Arrays.equals(before, Files.readAllBytes(copy)));
    assertTrue(Arrays.equals(new byte[] {7}, Files.readAllBytes(wal)));
  }

  @Test
  void closeJoinsTheWorkersWithinTheJoinTimeout() {
    Database database = Database.open(benchmarkDatabase(), options(3));
    try (Connection connection = database.connect();
        QueryResults.Rows result =
            QueryResults.materialize(connection.query("MATCH (t:Tag) RETURN t.name"))) {
      assertEquals(120, result.rowCount());
    }
    long start = System.nanoTime();
    database.close();
    assertTrue(System.nanoTime() - start < Duration.ofSeconds(30).toNanos());
    database.close();
    assertThrows(IllegalStateException.class, database::connect);
  }

  @Test
  void aQueryScopeLeakIsAttachedToTheExecutionFailureInsteadOfReplacingIt() {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY);
    BufferLease lease = ScratchBuffers.allocate(64, governor, scope).lease();
    IllegalStateException execution = new IllegalStateException("execution failed");
    Throwable thrown = StreamingExecution.closeQueryScope(scope, execution);
    assertSame(execution, thrown, "the execution failure stays primary");
    assertEquals(1, thrown.getSuppressed().length);
    assertInstanceOf(MemoryLeakException.class, thrown.getSuppressed()[0]);
    lease.close();

    MemoryScope clean = MemoryScope.create("query", ScopeRole.QUERY);
    assertNull(StreamingExecution.closeQueryScope(clean, null));
  }

  @Test
  @Timeout(60)
  void aConnectionRejectsAConcurrentSecondExecution() throws Exception {
    try (Database database = Database.open(bulkDatabase(), options(2));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare("MATCH (b:bulk) RETURN b.id");
      AtomicInteger rejected = new AtomicInteger();
      AtomicBoolean stop = new AtomicBoolean();
      Runnable loop =
          () -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!stop.get() && System.nanoTime() < deadline) {
              try (QueryResults.Rows result =
                  QueryResults.materialize(connection.execute(statement))) {
                assertEquals(131_080, result.rowCount());
              } catch (IllegalStateException busy) {
                assertTrue(busy.getMessage().contains("already executing"), busy.getMessage());
                rejected.incrementAndGet();
                stop.set(true);
              }
            }
          };
      CompletableFuture<Void> first = CompletableFuture.runAsync(loop);
      CompletableFuture<Void> second = CompletableFuture.runAsync(loop);
      first.get(30, TimeUnit.SECONDS);
      second.get(30, TimeUnit.SECONDS);
      assertTrue(rejected.get() > 0, "a concurrent second execution is rejected");
      try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
        assertEquals(131_080, result.rowCount(), "the connection stays usable");
      }
    }
  }

  @Test
  @Timeout(60)
  void closingTheDatabaseCancelsARunningExecutionWithinTheJoinTimeout() throws Exception {
    Database database = Database.open(bulkDatabase(), options(2));
    Connection connection = database.connect();
    PreparedStatement statement = connection.prepare("MATCH (b:bulk) RETURN b.id");
    CountDownLatch running = new CountDownLatch(1);
    CompletableFuture<RuntimeException> outcome =
        CompletableFuture.supplyAsync(
            () -> {
              long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
              while (System.nanoTime() < deadline) {
                running.countDown();
                try (QueryResults.Rows ignored =
                    QueryResults.materialize(connection.execute(statement))) {
                  // Completed before the close landed; run again.
                } catch (RuntimeException failure) {
                  return failure;
                }
              }
              return null;
            });
    assertTrue(running.await(10, TimeUnit.SECONDS));
    long start = System.nanoTime();
    database.close();
    assertTrue(System.nanoTime() - start < Duration.ofSeconds(30).toNanos());
    RuntimeException failure = outcome.get(40, TimeUnit.SECONDS);
    if (failure instanceof QueryExecutionException cancelled) {
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
    } else {
      IllegalStateException closed = assertInstanceOf(IllegalStateException.class, failure);
      assertTrue(closed.getMessage().contains("database is closed"), closed.getMessage());
    }
  }

  @Test
  void theDefaultBudgetIsEightyPercentOfPhysicalMemory() {
    long physical =
        ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean())
            .getTotalMemorySize();
    long expected = physical / 100 * 80 + physical % 100 * 80 / 100;
    assertEquals(expected, DatabaseOptions.defaults().memoryBudgetBytes());
    try (Database database = Database.open(benchmarkDatabase())) {
      MemoryStatus status = database.memoryStatus();
      assertEquals(expected, status.budgetBytes());
      assertEquals(expected, status.queryLimitBytes(), "no per-query cap by default");
    }
  }

  @Test
  void withoutAPerQueryLimitTheEffectiveLimitIsTheBudget() {
    DatabaseOptions options = DatabaseOptions.defaults().withMemoryBudgetBytes(24L << 30);
    assertEquals(24L << 30, options.effectiveQueryMemoryLimitBytes());
    try (Database database = Database.open(benchmarkDatabase(), options)) {
      assertEquals(24L << 30, database.memoryStatus().queryLimitBytes());
    }
  }

  @Test
  void anExplicitBudgetCapsTheEffectiveQueryLimit() {
    DatabaseOptions options =
        DatabaseOptions.defaults()
            .withQueryMemoryLimitBytes(4L << 30)
            .withMemoryBudgetBytes(256L << 20);
    assertEquals(256L << 20, options.effectiveQueryMemoryLimitBytes());
    try (Database database = Database.open(benchmarkDatabase(), options)) {
      MemoryStatus status = database.memoryStatus();
      assertEquals(256L << 20, status.budgetBytes());
      assertEquals(256L << 20, status.queryLimitBytes());
    }
  }

  @Test
  void aZeroOrNegativeBudgetIsRejectedBeforeAnyFileOpens(@TempDir Path directory) {
    Path missing = directory.resolve("never-opened");
    for (long budget : new long[] {0, -1}) {
      IllegalArgumentException rejected =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  Database.open(missing, DatabaseOptions.defaults().withMemoryBudgetBytes(budget)));
      assertTrue(rejected.getMessage().contains("memoryBudgetBytes"), rejected.getMessage());
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> DatabaseOptions.defaults().withMemoryWaitTimeout(Duration.ZERO));
    assertTrue(Files.notExists(missing));
  }

  @Test
  @Timeout(60)
  void aCleanCloseAfterSeveralQueriesLeavesNoPageCacheBytes() {
    Database database = Database.open(benchmarkDatabase(), options(2));
    try (Connection connection = database.connect()) {
      for (String query :
          new String[] {
            "MATCH (t:Tag) RETURN t.name",
            "MATCH (p:Person) WHERE p.firstName = 'First001' RETURN p.ID, p.lastName",
            "MATCH (a:Person)-[s:studyAt]->(o:Organisation) RETURN a.ID, s.classYear"
          }) {
        try (QueryResults.Rows result = QueryResults.materialize(connection.query(query))) {
          assertTrue(result.rowCount() > 0, query);
        }
      }
      assertTrue(database.memoryStatus().pool(MemoryPool.PAGE_CACHE).currentBytes() > 0);
    }
    database.close();
    MemoryStatus closed = database.memoryStatus();
    assertEquals(0, closed.pool(MemoryPool.PAGE_CACHE).currentBytes());
    assertTrue(closed.pool(MemoryPool.PAGE_CACHE).highWaterBytes() > 0);
    assertEquals(java.util.List.of(), closed.holders());
    assertEquals(java.util.List.of(), database.file().drainLeakReports());
  }

  @Test
  void anOpenFailureAfterThePageCacheOpenedLeavesNoHolder(@TempDir Path directory)
      throws IOException {
    // Page-structured, so the file and its page cache open before the header decode fails.
    Path garbage = directory.resolve("garbage-db");
    Files.write(garbage, new byte[16 * 4096]);
    MemoryManager memory = new MemoryManager(256L << 20, Long.MAX_VALUE, Duration.ofSeconds(1));
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () -> Database.open(garbage, DatabaseOptions.defaults(), memory));
    assertEquals(0, failure.getSuppressed().length, "no leak was reported");
    assertTrue(memory.status().pool(MemoryPool.PAGE_CACHE).highWaterBytes() > 0);
    assertEquals(0, memory.status().pool(MemoryPool.PAGE_CACHE).currentBytes());
    assertEquals(java.util.List.of(), memory.status().holders());
    assertTrue(memory.isClosed());
  }

  @Test
  @Timeout(60)
  void anOutstandingPinAtCloseIsAPageCacheLeak() {
    Database database = Database.open(benchmarkDatabase(), options(1));
    BufferManager pageCache = database.pageCache();
    PageCachePins.pin(pageCache, 1);
    long stateBytes = database.file().filePageCount() * Long.BYTES;
    MemoryBudgetLeakException leak = assertThrows(MemoryBudgetLeakException.class, database::close);
    assertEquals(1, leak.holders().size(), leak.getMessage());
    MemoryStatus.HolderStatus holder = leak.holders().getFirst();
    assertEquals("page cache", holder.name());
    assertEquals(MemoryPool.PAGE_CACHE, holder.pool());
    assertEquals(256 * 1024 + stateBytes, holder.bytes(), "the pinned block and the state array");
    assertTrue(leak.getMessage().contains("'page cache' PAGE_CACHE"), leak.getMessage());
    assertTrue(
        database.file().drainLeakReports().stream()
            .anyMatch(report -> report.contains("1 outstanding pin")));
    PageCachePins.unpin(pageCache, 1);
    assertEquals(0, database.memoryStatus().pool(MemoryPool.PAGE_CACHE).currentBytes());
    assertEquals(java.util.List.of(), database.memoryStatus().holders());
  }

  private static DatabaseOptions options(int threads) {
    return DatabaseOptions.defaults()
        .withExecution(
            new ExecutionOptions(threads, Duration.ofMinutes(2), Duration.ofSeconds(30)));
  }

  @Test
  void aResultColumnWithoutAnExportMappingFailsAtPrepare() {
    try (Database database = Database.open(exactNumericDatabase());
        Connection connection = database.connect()) {
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () -> connection.prepare("MATCH (n:N) RETURN n.u_mix"));
      assertEquals("LBJ-main-arrow-export-type", failure.diagnosticId());
      assertTrue(failure.getMessage().contains("'n.u_mix'"), failure.getMessage());
      assertTrue(failure.getMessage().contains("UINT128"), failure.getMessage());
      assertTrue(
          database.memoryStatus().holders().stream()
              .noneMatch(holder -> holder.name().startsWith("query ")),
          "nothing was executed");
    }
  }
}
