package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenVerificationException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Compilation modes, per-execution bindings, the database-wide cache, fallback on compile failure,
 * and verification mode through the public API.
 */
class CodegenModesTest {

  static final String FILTERS =
      "MATCH (c:Comment) WHERE c.content CONTAINS \"a\" AND c.length > 100 RETURN c.ID, c.length";

  static final String DATES =
      "MATCH (p:Person)<-[:hasModerator]-(f:Forum) WHERE p.birthday > DATE(\"1990-01-01\")"
          + " AND f.title CONTAINS \"e\" RETURN p.ID, f.ID";

  static Database openMidScale(Path path, CodegenOptions codegen, int threads) {
    return warmOnPublish(
        Database.open(
            path,
            DatabaseOptions.defaults()
                // One morsel per worker, so the mid-scale scans fan out to every thread.
                .withExecution(ExecutionOptions.withThreads(threads).withRowsPerWorker(1))
                .withCodegen(codegen)));
  }

  /**
   * These tests pin when a stage is published and adopted, not how long it takes to warm or which
   * path measures faster: workers always choose a published generated path.
   */
  private static Database warmOnPublish(Database database) {
    database.codegen().testForceGenerated(true);
    return database;
  }

  /**
   * A database with {@code codegen} and no plan cache, so every preparation prepares its regions
   * and the class cache, not the plan cache, serves a repeated query.
   */
  static Database open(Path path, CodegenOptions codegen) {
    return warmOnPublish(
        Database.open(
            path, DatabaseOptions.defaults().withCodegen(codegen).withPlanCacheEntries(0)));
  }

  /** The result rows rendered and sorted, with the profile. */
  record Outcome(List<String> rows, QueryProfile profile) {}

  static Outcome run(Connection connection, PreparedStatement statement) {
    try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
      List<String> rows = new ArrayList<>();
      for (long row = 0; row < result.rowCount(); row++) {
        StringBuilder rendered = new StringBuilder();
        for (int column = 0; column < result.columnCount(); column++) {
          rendered.append(column == 0 ? "" : "|");
          if (result.isNull(row, column)) {
            rendered.append("null");
            continue;
          }
          LogicalTypeId type = result.columnType(column);
          rendered.append(
              switch (type) {
                case BOOL -> String.valueOf(result.getBoolean(row, column));
                case STRING -> result.getString(row, column);
                case INT64, DATE, SERIAL -> String.valueOf(result.getLong(row, column));
                default -> String.valueOf(result.getInternalId(row, column));
              });
        }
        rows.add(rendered.toString());
      }
      rows.sort(null);
      return new Outcome(rows, result.profile());
    }
  }

  private static final String MID_SCALE_FILTER =
      "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.firstName < \"M\" RETURN a.ID, b.ID";

  static long interpretedBatches(QueryProfile profile, Map<Integer, String> status) {
    long batches = 0;
    for (int operator : status.keySet()) {
      batches += profile.get(QueryProfile.Metric.INTERPRETED_BATCHES, operator);
    }
    return batches;
  }

  static long generatedBatches(QueryProfile profile, Map<Integer, String> status) {
    long batches = 0;
    for (int operator : status.keySet()) {
      batches += profile.get(QueryProfile.Metric.GENERATED_BATCHES, operator);
    }
    return batches;
  }

  static List<String> scalarRows(String query) {
    try (Database database =
            open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
        Connection connection = database.connect()) {
      return run(connection, connection.prepare(query)).rows();
    }
  }

  static List<String> scalarRows(Path database, String query) {
    try (Database opened =
            Database.open(
                database,
                DatabaseOptions.defaults()
                    .withCodegen(
                        CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED)));
        Connection connection = opened.connect()) {
      return run(connection, connection.prepare(query)).rows();
    }
  }

  @Test
  void interpretedModeNeverCompiles() {
    try (Database database =
            open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertFalse(statement.codegenStatus().isEmpty());
      for (String status : statement.codegenStatus().values()) {
        assertEquals("NOT_COMPILED", status);
      }
      Outcome outcome = run(connection, statement);
      assertFalse(outcome.rows().isEmpty());
      assertEquals(0, generatedBatches(outcome.profile(), statement.codegenStatus()));
      assertTrue(statement.explainCodegen().contains("cache NOT_COMPILED"));
    }
  }

  /** Spec scenario “Default mode”: default options compile nothing and equal eager mode. */
  @Test
  void defaultOptionsAreAdaptiveAndAShortQueryEqualsEagerModeInterpreted() {
    List<String> eager;
    try (Database database =
            open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertTrue(statement.codegenStatus().containsValue("GENERATED"), "FILTERS is eligible");
      eager = run(connection, statement).rows();
    }
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase());
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertFalse(statement.codegenStatus().isEmpty());
      for (String status : statement.codegenStatus().values()) {
        assertEquals("NOT_COMPILED", status);
      }
      String report = statement.explainCodegen();
      assertTrue(report.startsWith("CODEGEN mode=adaptive "), report);
      Outcome outcome = run(connection, statement);
      assertFalse(outcome.rows().isEmpty());
      assertEquals(eager, outcome.rows());
      assertEquals(0, generatedBatches(outcome.profile(), statement.codegenStatus()));
    }
  }

  /**
   * Spec scenario “Explicit eager mode”: the same statement compiles at prepare and runs generated.
   */
  @Test
  void explicitEagerModeCompilesTheDefaultModeStatement() {
    try (Database database =
            open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertTrue(statement.codegenStatus().containsValue("GENERATED"), statement.explainCodegen());
      assertTrue(statement.explainCodegen().startsWith("CODEGEN mode=eager "));
      assertTrue(statement.explainCodegen().contains(" cache MISS "), statement.explainCodegen());
      Outcome outcome = run(connection, statement);
      assertTrue(generatedBatches(outcome.profile(), statement.codegenStatus()) > 0);
    }
  }

  @Test
  void eagerModeCompilesAtPrepareAndEqualsScalar() {
    for (String query : List.of(FILTERS, DATES)) {
      List<String> expected = scalarRows(query);
      try (Database database =
              open(
                  NativeFixtures.benchmarkDatabase(),
                  CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
          Connection connection = database.connect()) {
        PreparedStatement statement = connection.prepare(query);
        assertTrue(
            statement.codegenStatus().containsValue("GENERATED"), statement.explainCodegen());
        Outcome outcome = run(connection, statement);
        assertEquals(expected, outcome.rows(), query);
        assertTrue(generatedBatches(outcome.profile(), statement.codegenStatus()) > 0);
        assertEquals(
            statement.explain(),
            connectionFor(CodegenOptions.Mode.INTERPRETED, query),
            "the physical plan is identical with code generation on or off");
      }
    }
  }

  private static CodegenOptions adaptive(java.time.Duration budget) {
    return CodegenOptions.defaults()
        .withMode(CodegenOptions.Mode.ADAPTIVE)
        .withAdaptiveTimeBudget(budget);
  }

  /** Adaptive options that request a compilation after the first flushed batch. */
  private static CodegenOptions adaptive() {
    return adaptive(java.time.Duration.ZERO);
  }

  /** A deterministic test clock: every read advances it by one microsecond. */
  private static java.util.function.LongSupplier tickClock() {
    java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong();
    return () -> now.addAndGet(1_000);
  }

  static long interpretedNanos(QueryProfile profile, Map<Integer, String> status) {
    long nanos = 0;
    for (int operator : status.keySet()) {
      nanos += profile.get(QueryProfile.Metric.INTERPRETED_REGION_NANOS, operator);
    }
    return nanos;
  }

  private static void awaitStatus(
      PreparedStatement statement, long timeoutMillis, Predicate<Map<Integer, String>> done) {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    Map<Integer, String> status = statement.codegenStatus();
    while (!done.test(status)) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timeout waiting for the region status: " + status);
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted while waiting for the region status", interrupted);
      }
      status = statement.codegenStatus();
    }
  }

  @Test
  void adaptiveShortQueryNeverCompiles() throws Exception {
    List<String> expected = scalarRows(FILTERS);
    try (Database database =
            open(NativeFixtures.benchmarkDatabase(), adaptive(java.time.Duration.ofDays(1)));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      for (String status : statement.codegenStatus().values()) {
        assertEquals("NOT_COMPILED", status);
      }
      String report = statement.explainCodegen();
      assertTrue(report.startsWith("CODEGEN mode=adaptive "), report);
      assertTrue(
          report.contains(
              "adaptive batches=0 interpretedMs=0.000 budgetMs=86400000.000 state=IDLE"),
          report);
      Outcome outcome = run(connection, statement);
      assertEquals(expected, outcome.rows());
      assertEquals(0, generatedBatches(outcome.profile(), statement.codegenStatus()));
      assertTrue(interpretedBatches(outcome.profile(), statement.codegenStatus()) > 0, "scalar");
      Thread.sleep(100);
      for (String status : statement.codegenStatus().values()) {
        assertEquals("NOT_COMPILED", status, "no compilation was requested");
      }
    }
  }

  @Test
  @Timeout(120)
  void adaptiveLongExecutionRequestsCompilationAndTheNextStartsGenerated() throws Exception {
    List<String> expected = scalarRows(NativeFixtures.midScaleDatabase(), MID_SCALE_FILTER);
    try (Database database = openMidScale(NativeFixtures.midScaleDatabase(), adaptive(), 1);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(MID_SCALE_FILTER);
      database.codegen().testCompileDelayMillis(20);
      Outcome first = run(connection, statement);
      assertEquals(expected, first.rows());
      assertTrue(
          statement.codegenStatus().values().stream()
              .anyMatch(status -> !status.equals("NOT_COMPILED")),
          "the long execution requested a compilation: " + statement.codegenStatus());
      awaitStatus(statement, 60_000, status -> status.containsValue("GENERATED"));
      Outcome second = run(connection, statement);
      assertEquals(expected, second.rows());
      assertTrue(generatedBatches(second.profile(), statement.codegenStatus()) > 0, "generated");
    }
  }

  @Test
  @Timeout(120)
  void adaptiveTimeAccumulatesOverExecutions() throws Exception {
    List<String> expected = scalarRows(FILTERS);
    // One execution's measured time under the tick clock, which is the same for every execution.
    long perExecution;
    try (Database database =
            open(NativeFixtures.benchmarkDatabase(), adaptive(java.time.Duration.ofDays(1)));
        Connection connection = database.connect()) {
      database.codegen().testClock(tickClock());
      PreparedStatement statement = connection.prepare(FILTERS);
      perExecution =
          interpretedNanos(run(connection, statement).profile(), statement.codegenStatus());
    }
    assertTrue(perExecution > 0, "measured time " + perExecution);
    // A budget of 2.5 executions: the third execution's flush reaches it.
    java.time.Duration budget = java.time.Duration.ofNanos(perExecution * 5 / 2);
    try (Database database = open(NativeFixtures.benchmarkDatabase(), adaptive(budget));
        Connection connection = database.connect()) {
      database.codegen().testClock(tickClock());
      PreparedStatement statement = connection.prepare(FILTERS);
      for (int execution = 1; execution <= 2; execution++) {
        Outcome outcome = run(connection, statement);
        assertEquals(expected, outcome.rows(), "execution " + execution);
        assertEquals(perExecution, interpretedNanos(outcome.profile(), statement.codegenStatus()));
        assertEquals(
            "NOT_COMPILED",
            statement.codegenStatus().values().iterator().next(),
            "execution " + execution + " is below the budget");
      }
      Outcome third = run(connection, statement);
      assertEquals(expected, third.rows());
      assertTrue(
          statement.codegenStatus().values().stream()
              .anyMatch(status -> !status.equals("NOT_COMPILED")),
          "the third execution reaches the budget: " + statement.codegenStatus());
      awaitStatus(statement, 60_000, status -> status.containsValue("GENERATED"));
      Outcome fourth = run(connection, statement);
      assertEquals(expected, fourth.rows());
      assertTrue(generatedBatches(fourth.profile(), statement.codegenStatus()) > 0);
    }
  }

  @Test
  void adaptiveTimeAccumulatesOverTextsThatDifferOnlyInALiteral() throws Exception {
    long perExecution;
    try (Database database =
            open(NativeFixtures.benchmarkDatabase(), adaptive(java.time.Duration.ofDays(1)));
        Connection connection = database.connect()) {
      database.codegen().testClock(tickClock());
      PreparedStatement statement = connection.prepare(FILTERS);
      perExecution =
          interpretedNanos(run(connection, statement).profile(), statement.codegenStatus());
    }
    assertTrue(perExecution > 0, "measured time " + perExecution);
    java.time.Duration budget = java.time.Duration.ofNanos(perExecution * 5 / 2);
    try (Database database = open(NativeFixtures.benchmarkDatabase(), adaptive(budget));
        Connection connection = database.connect()) {
      database.codegen().testClock(tickClock());
      // Each text is its own prepared statement; their regions share one stage key.
      for (int length = 100; length <= 101; length++) {
        PreparedStatement statement =
            connection.prepare(FILTERS.replace("c.length > 100", "c.length > " + length));
        run(connection, statement);
        assertEquals(
            "NOT_COMPILED",
            statement.codegenStatus().values().iterator().next(),
            "text " + length + " is below the budget");
      }
      PreparedStatement third =
          connection.prepare(FILTERS.replace("c.length > 100", "c.length > 102"));
      run(connection, third);
      assertTrue(
          third.codegenStatus().values().stream()
              .anyMatch(status -> !status.equals("NOT_COMPILED")),
          "the third text reaches the key's budget: " + third.codegenStatus());
    }
  }

  @Test
  @Timeout(180)
  void adaptiveSwitchesAtMorselBoundariesWithFourWorkers() throws Exception {
    List<String> expected = scalarRows(NativeFixtures.midScaleDatabase(), MID_SCALE_FILTER);
    CodegenOptions options = adaptive();
    long switches = 0;
    for (int repetition = 0; repetition < 20; repetition++) {
      try (Database database = openMidScale(NativeFixtures.midScaleDatabase(), options, 4);
          Connection connection = database.connect()) {
        PreparedStatement statement = connection.prepare(MID_SCALE_FILTER);
        // The filter compiles in the build pipeline, about 60 ms warm on 4 workers over 30
        // morsels: a short delay lands the stage mid-pipeline, before the workers' last morsels.
        database.codegen().testCompileDelayMillis(10);
        Outcome outcome = run(connection, statement);
        assertEquals(expected, outcome.rows(), "repetition " + repetition);
        awaitStatus(statement, 60_000, status -> status.containsValue("GENERATED"));
        long switched = 0;
        long interpreted = 0;
        long generated = 0;
        for (int operator : statement.codegenStatus().keySet()) {
          switched += outcome.profile().get(QueryProfile.Metric.SWITCHED_WORKERS, operator);
          interpreted += outcome.profile().get(QueryProfile.Metric.INTERPRETED_BATCHES, operator);
          generated += outcome.profile().get(QueryProfile.Metric.GENERATED_BATCHES, operator);
        }
        switches += switched;
        if (switched > 0) {
          assertTrue(interpreted > 0 && generated > 0, interpreted + " + " + generated);
        }
        int first = statement.codegenStatus().keySet().iterator().next();
        int input = statement.plan().operator(first).children().getFirst().id();
        assertEquals(
            outcome.profile().get(QueryProfile.Metric.BATCHES, input),
            interpreted + generated,
            "every input batch ran on exactly one path");
      }
    }
    assertTrue(switches >= 1, "a worker switched during one of the executions");
  }

  @Test
  @Timeout(120)
  void adaptiveVerificationAcrossASwitchDetectsAWrongResult() throws Exception {
    try (Database database =
            openMidScale(
                NativeFixtures.midScaleDatabase(),
                adaptive().withVerify(true).withFault(CodegenOptions.Fault.WRONG_RESULT),
                4);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(MID_SCALE_FILTER);
      database.codegen().testCompileDelayMillis(20);
      Throwable failure = null;
      for (int execution = 0; execution < 3 && failure == null; execution++) {
        try {
          run(connection, statement);
          awaitStatus(statement, 60_000, status -> status.containsValue("GENERATED"));
        } catch (QueryExecutionException mismatch) {
          failure = mismatch;
        }
      }
      assertNotNull(failure, "verification rejected the injected wrong result");
      Throwable cause = failure;
      while (cause != null && !(cause instanceof CodegenVerificationException)) {
        cause = cause.getCause();
      }
      assertInstanceOf(CodegenVerificationException.class, cause, String.valueOf(cause));
      assertTrue(String.valueOf(cause).contains("region"), String.valueOf(cause));
    }
  }

  @Test
  @Timeout(120)
  void adaptiveSingleMorselPipelineSwitchesOnTheNextExecution() throws Exception {
    List<String> expected = scalarRows(FILTERS);
    try (Database database = open(NativeFixtures.benchmarkDatabase(), adaptive());
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      Outcome first = run(connection, statement);
      assertEquals(expected, first.rows());
      assertEquals(0, generatedBatches(first.profile(), statement.codegenStatus()), "interpreted");
      awaitStatus(statement, 60_000, status -> status.containsValue("GENERATED"));
      Outcome second = run(connection, statement);
      assertEquals(expected, second.rows());
      assertTrue(generatedBatches(second.profile(), statement.codegenStatus()) > 0);
      assertEquals(0, interpretedBatches(second.profile(), statement.codegenStatus()));
    }
  }

  @Test
  @Timeout(120)
  void aCompileFinishingAfterTheQueryServesTheNextExecution() throws Exception {
    List<String> expected = scalarRows(FILTERS);
    try (Database database = open(NativeFixtures.benchmarkDatabase(), adaptive());
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      CountDownLatch gate = new CountDownLatch(1);
      database.codegen().testCompileGate(gate);
      Outcome first = run(connection, statement);
      assertEquals(expected, first.rows());
      assertEquals(0, generatedBatches(first.profile(), statement.codegenStatus()));
      assertTrue(
          statement.codegenStatus().values().stream()
              .anyMatch(status -> !status.equals("NOT_COMPILED")),
          statement.codegenStatus().toString());
      gate.countDown();
      awaitStatus(statement, 60_000, status -> status.containsValue("GENERATED"));
      Outcome second = run(connection, statement);
      assertEquals(expected, second.rows());
      assertTrue(generatedBatches(second.profile(), statement.codegenStatus()) > 0);
    }
  }

  @Test
  @Timeout(120)
  void theProfileReportsCompilingWhenTheQueryEndsFirst() throws Exception {
    try (Database database = open(NativeFixtures.benchmarkDatabase(), adaptive());
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      CountDownLatch gate = new CountDownLatch(1);
      database.codegen().testCompileGate(gate);
      Outcome outcome = run(connection, statement);
      int first = statement.codegenStatus().keySet().iterator().next();
      String status = outcome.profile().codegenStatus(first);
      assertTrue(
          "REQUESTED".equals(status) || "COMPILING".equals(status), "profile status " + status);
      assertEquals(0, outcome.profile().get(QueryProfile.Metric.GENERATED_BATCHES, first));
      gate.countDown();
    }
  }

  @Test
  @Timeout(120)
  void closingTheDatabaseStopsTheCompileThreads() throws Exception {
    try (Database database = open(NativeFixtures.benchmarkDatabase(), adaptive());
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      CountDownLatch gate = new CountDownLatch(1);
      database.codegen().testCompileGate(gate);
      run(connection, statement);
      awaitStatus(
          statement,
          60_000,
          status -> status.containsValue("COMPILING") || status.containsValue("REQUESTED"));
      database.close();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (compileThreadAlive()) {
        assertTrue(System.nanoTime() < deadline, "a compile thread is still alive");
        Thread.sleep(10);
      }
    }
  }

  @Test
  @Timeout(180)
  void cancellingTheOnlyWaiterDropsTheQueuedCompile() throws Exception {
    // A scan predicate never reads a CASE, so the conjunct stays a filter and every
    // batch reaches its region.
    String containsQuery =
        "MATCH (p:Person) WHERE CASE WHEN p.firstName CONTAINS \"a\" THEN true"
            + " ELSE p.ID + 1 < 0 END RETURN p.ID";
    // Nor does the first query's CASE: a scan predicate's kernel compiles at prepare and would
    // serve the identical filter region from the cache, so the region would never queue.
    String firstQuery =
        "MATCH (a:Person)-[:knows]->(b:Person) WHERE CASE WHEN a.firstName < \"M\" THEN true"
            + " ELSE a.ID < 0 END RETURN a.ID, b.ID";
    CodegenOptions options = adaptive().withCompileThreads(1).withCompileQueueCapacity(2);
    try (Database database = openMidScale(NativeFixtures.midScaleDatabase(), options, 1);
        Connection first = database.connect();
        Connection second = database.connect()) {
      PreparedStatement firstStatement = first.prepare(firstQuery);
      PreparedStatement secondStatement = second.prepare(containsQuery);
      int leasesBefore = database.file().outstandingLeases();
      long executionBefore = database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes();
      long resultsBefore = database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
      CountDownLatch gate = new CountDownLatch(1);
      database.codegen().testCompileGate(gate);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        Future<?> firstRun =
            pool.submit(
                () -> {
                  try {
                    run(first, firstStatement);
                  } catch (RuntimeException ignored) {
                    // The first execution keeps its request; only the second one is cancelled.
                  }
                });
        awaitStatus(firstStatement, 60_000, status -> status.containsValue("COMPILING"));
        Future<QueryExecutionException> secondRun =
            pool.submit(
                () -> {
                  try {
                    run(second, secondStatement);
                    return null;
                  } catch (QueryExecutionException failure) {
                    return failure;
                  }
                });
        awaitStatus(secondStatement, 60_000, status -> status.containsValue("REQUESTED"));
        second.interrupt();
        QueryExecutionException failure = secondRun.get(30, TimeUnit.SECONDS);
        assertNotNull(failure, "the cancelled execution reports its cancellation");
        assertEquals(QueryExecutionException.CANCELLED, failure.diagnosticId());
        gate.countDown();
        firstRun.get(30, TimeUnit.SECONDS);
        awaitStatus(firstStatement, 60_000, status -> status.containsValue("GENERATED"));
        awaitMemoryBaseline(database, leasesBefore, executionBefore, resultsBefore);
        PreparedStatement fresh = second.prepare(containsQuery);
        assertEquals(
            "NOT_COMPILED",
            fresh.codegenStatus().values().iterator().next(),
            "the cancelled queued compile never ran");
      } finally {
        gate.countDown();
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
      }
    }
  }

  /**
   * Waits until a cancelled execution released its native bytes, leases, and query scope: the
   * execution and client-result pools are back at the baseline, no query or result holder remains,
   * and the file's outstanding leases are unchanged.
   */
  private static void awaitMemoryBaseline(
      Database database, int leases, long execution, long results) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (true) {
      boolean clean =
          database.file().outstandingLeases() == leases
              && database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes() == execution
              && database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes() == results
              && database.memoryStatus().holders().stream()
                  .noneMatch(
                      holder ->
                          holder.name().startsWith("query ")
                              || holder.name().startsWith("result "));
      if (clean) {
        return;
      }
      if (System.nanoTime() > deadline) {
        throw new AssertionError(
            "native memory did not return to its baseline: leases "
                + database.file().outstandingLeases()
                + " (was "
                + leases
                + "), execution "
                + database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes()
                + " (was "
                + execution
                + "), results "
                + database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes()
                + " (was "
                + results
                + "), holders "
                + database.memoryStatus().holders());
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted while waiting for the memory baseline", interrupted);
      }
    }
  }

  private static boolean compileThreadAlive() {
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.isAlive() && thread.getName().startsWith("ladybug4j-compile-")) {
        return true;
      }
    }
    return false;
  }

  private static String connectionFor(CodegenOptions.Mode mode, String query) {
    try (Database database =
            open(NativeFixtures.benchmarkDatabase(), CodegenOptions.defaults().withMode(mode));
        Connection connection = database.connect()) {
      return connection.prepare(query).explain();
    }
  }

  @Test
  void tieredModeRunsScalarUntilTheThresholdThenGenerated() {
    List<String> expected = scalarRows(FILTERS);
    try (Database database =
            open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.TIERED));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      for (int execution = 1; execution <= 3; execution++) {
        Outcome outcome = run(connection, statement);
        assertEquals(expected, outcome.rows(), "execution " + execution);
        long generated = generatedBatches(outcome.profile(), statement.codegenStatus());
        if (execution <= 2) {
          assertEquals(0, generated, "execution " + execution + " runs scalar");
        } else {
          assertTrue(generated > 0, "execution 3 runs generated");
        }
      }
      assertTrue(statement.codegenStatus().containsValue("GENERATED"));
    }
  }

  @Test
  @Timeout(120)
  void concurrentTieredExecutionsUseOneBackendPerExecution() throws Exception {
    List<String> expected = scalarRows(FILTERS);
    try (Database database =
            open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.TIERED));
        Connection first = database.connect();
        Connection second = database.connect()) {
      PreparedStatement statement = first.prepare(FILTERS);
      int source = statement.plan().pipelines().getFirst().source().id();
      List<Outcome> outcomes = new ArrayList<>();
      // Executions 1 and 2 run scalar; 3 and 4 meet at the threshold from two connections.
      outcomes.add(run(first, statement));
      outcomes.add(run(second, statement));
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        CyclicBarrier together = new CyclicBarrier(2);
        List<Future<Outcome>> racing = new ArrayList<>();
        for (Connection connection : List.of(first, second)) {
          racing.add(
              pool.submit(
                  () -> {
                    together.await(30, TimeUnit.SECONDS);
                    return run(connection, statement);
                  }));
        }
        for (Future<Outcome> future : racing) {
          outcomes.add(future.get(60, TimeUnit.SECONDS));
        }
      } finally {
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
      }
      outcomes.add(run(first, statement));
      int generatedExecutions = 0;
      for (int i = 0; i < outcomes.size(); i++) {
        Outcome outcome = outcomes.get(i);
        assertEquals(expected, outcome.rows(), "execution " + (i + 1));
        long generated = generatedBatches(outcome.profile(), statement.codegenStatus());
        long pulled = outcome.profile().get(QueryProfile.Metric.BATCHES, source);
        assertTrue(
            generated == 0 || generated == pulled,
            generated + " generated of " + pulled + " batches: one backend per execution");
        if (i < 2) {
          assertEquals(0, generated, "execution " + (i + 1) + " is below the threshold");
        }
        generatedExecutions += generated > 0 ? 1 : 0;
      }
      assertTrue(generatedExecutions >= 1, "the threshold compiled the statement");
      long last = generatedBatches(outcomes.getLast().profile(), statement.codegenStatus());
      assertTrue(last > 0, "every execution after the compilation runs generated");
    }
  }

  @Test
  void aSecondConnectionPreparingTheSameQueryHitsTheCache() {
    try (Database database =
            open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
        Connection first = database.connect();
        Connection second = database.connect()) {
      String before = first.prepare(FILTERS).explainCodegen();
      String after = second.prepare(FILTERS).explainCodegen();
      assertTrue(before.contains(" cache MISS "), before);
      assertTrue(after.contains(" cache HIT "), after);
      assertFalse(after.contains(" cache MISS "), after);
    }
  }

  @Test
  void anInjectedCompileFailureFallsBackToScalar() {
    List<String> expected = scalarRows(FILTERS);
    try (Database database =
            open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults()
                    .withMode(CodegenOptions.Mode.EAGER)
                    .withFault(CodegenOptions.Fault.COMPILE_FAILURE));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertTrue(statement.codegenStatus().containsValue("COMPILE_FAILED"));
      assertFalse(statement.codegenStatus().containsValue("GENERATED"));
      Outcome outcome = run(connection, statement);
      assertEquals(expected, outcome.rows());
      assertEquals(0, generatedBatches(outcome.profile(), statement.codegenStatus()));
      String report = statement.explainCodegen();
      assertTrue(report.contains("status COMPILE_FAILED: injected compile failure"), report);
      assertTrue(report.contains(" cache FAILED "), report);
      // The failure and its compile time are in the execution profile too.
      int failed = -1;
      for (Map.Entry<Integer, String> region : statement.codegenStatus().entrySet()) {
        if (region.getValue().equals("COMPILE_FAILED")) {
          failed = region.getKey();
        }
      }
      assertEquals("COMPILE_FAILED", outcome.profile().codegenStatus(failed));
      assertTrue(outcome.profile().codegenCompileNanos(failed) > 0);
      assertTrue(
          outcome.profile().render(statement.plan()).contains("codegen=COMPILE_FAILED"),
          outcome.profile().render(statement.plan()));
    }
  }

  @Test
  void verificationModeEqualsScalarAndReportsAnInjectedMismatch() {
    List<String> expected = scalarRows(FILTERS);
    try (Database database =
            open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER).withVerify(true));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertEquals(expected, run(connection, statement).rows());
    }
    try (Database database =
            open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults()
                    .withMode(CodegenOptions.Mode.EAGER)
                    .withVerify(true)
                    .withFault(CodegenOptions.Fault.WRONG_RESULT));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, () -> run(connection, statement));
      Throwable cause = failure.getCause();
      while (cause != null && !(cause instanceof CodegenVerificationException)) {
        cause = cause.getCause();
      }
      CodegenVerificationException mismatch =
          assertInstanceOf(CodegenVerificationException.class, cause, String.valueOf(failure));
      assertTrue(mismatch.getMessage().startsWith(CodegenVerificationException.DIAGNOSTIC));
      assertTrue(mismatch.getMessage().contains("region ["), mismatch.getMessage());
      assertTrue(mismatch.getMessage().contains("row"), mismatch.getMessage());
    }
  }
}
