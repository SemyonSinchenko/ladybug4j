package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for change 118-1: a filter whose predicate reads an unflat group must see the group's
 * full input selection on every flat tuple a flatten re-emits.
 *
 * <p>The {@code csr-scan/csr-deletes-db} fixture has live out-neighbours m0 {1,2,4,5,6,7}, m1
 * {3,4}, m3 {4}, m4 {5} and m6 {7,8}; the other {@code del} nodes have no live outgoing edge. With
 * {@code m} the centre of {@code (a)<-[:dr]-(m)-[:dr]->(b)}, the hand counts are:
 *
 * <ul>
 *   <li>{@code a <> b}: sum d(d-1) = 30 + 2 + 0 + 0 + 2 = 34.
 *   <li>{@code a.id < b.id}: sum d(d-1)/2 = 15 + 1 + 0 + 0 + 1 = 17.
 *   <li>{@code a.id > 3 AND a <> b}: m0 keeps a in {4,5,6,7} and any b != a gives 20; m1 keeps a =
 *       4 and b = 3 gives 1; m3, m4 keep nothing; m6 keeps a in {7,8} and b != a gives 2; total 23.
 * </ul>
 *
 * <p>Before the fix the second and later {@code b} values of a re-emitted {@code a} batch saw the
 * previous {@code b}'s refined selection, so {@code a <> b} returned 17. The other two queries
 * happened to return their hand counts on this fixture, so the first query is the regression.
 */
class FilterAcrossFlattenTest {

  private static final String LOOP = "MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del)";

  private static final String NOT_EQUAL = LOOP + " WHERE a <> b RETURN count(*)";
  private static final String LESS = LOOP + " WHERE a.id < b.id RETURN count(*)";
  private static final String GREATER_NOT_EQUAL =
      LOOP + " WHERE a.id > 3 AND a <> b RETURN count(*)";

  private static Path database() {
    return PipelineFixture.fixture("csr-scan/csr-deletes-db/csr-deletes-db");
  }

  private static long count(Connection connection, PreparedStatement statement) {
    try (QueryResults.Rows rows = QueryResults.materialize(connection.execute(statement))) {
      assertEquals(1, rows.rowCount(), "a count query returns one row");
      return rows.getLong(0, 0);
    }
  }

  /** Whether some generated region covers a FILTER operator in the codegen report. */
  private static boolean filterRegionGenerated(PreparedStatement statement) {
    boolean filterRegion = false;
    for (String line : statement.explainCodegen().split("\n")) {
      String trimmed = line.trim();
      if (trimmed.startsWith("REGION")) {
        filterRegion = trimmed.contains(" FILTER");
      } else if (filterRegion && trimmed.startsWith("status GENERATED")) {
        return true;
      }
    }
    return false;
  }

  private static long generatedBatches(PreparedStatement statement, QueryResults.Rows rows) {
    long batches = 0;
    for (int operator : statement.codegenStatus().keySet()) {
      batches += rows.profile().get(QueryProfile.Metric.GENERATED_BATCHES, operator);
    }
    return batches;
  }

  @Test
  @Timeout(120)
  void everyModeReturnsTheHandCountsAcrossAFlatten() {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      try (Database database =
              Database.open(
                  database(),
                  DatabaseOptions.defaults()
                      .withCodegen(CodegenOptions.defaults().withMode(mode)));
          Connection connection = database.connect()) {
        PreparedStatement notEqual = connection.prepare(NOT_EQUAL);
        assertMode(connection, notEqual, mode, 34);
        assertEquals(17, count(connection, connection.prepare(LESS)), LESS + " in " + mode);
        assertEquals(
            23,
            count(connection, connection.prepare(GREATER_NOT_EQUAL)),
            GREATER_NOT_EQUAL + " in " + mode);
      }
    }
  }

  /**
   * Runs {@code statement} three times when tiered (past the default threshold of 2), asserting
   * {@code expected} on every execution and that the compiled executions really run generated.
   */
  private static void assertMode(
      Connection connection, PreparedStatement statement, CodegenOptions.Mode mode, long expected) {
    int executions = mode == CodegenOptions.Mode.TIERED ? 3 : 1;
    boolean compiledFilter = mode == CodegenOptions.Mode.EAGER && filterRegionGenerated(statement);
    if (mode == CodegenOptions.Mode.EAGER) {
      assertTrue(
          compiledFilter,
          "eager compiles a region containing the filter: " + statement.explainCodegen());
    }
    for (int execution = 1; execution <= executions; execution++) {
      try (QueryResults.Rows rows = QueryResults.materialize(connection.execute(statement))) {
        assertEquals(1, rows.rowCount());
        assertEquals(expected, rows.getLong(0, 0), mode + " execution " + execution);
        long generated = generatedBatches(statement, rows);
        if (mode == CodegenOptions.Mode.INTERPRETED) {
          assertEquals(0, generated, mode + " execution " + execution + " compiles nothing");
        }
        if (mode == CodegenOptions.Mode.EAGER && compiledFilter) {
          assertTrue(
              generated > 0, "the compiled filter region ran: " + statement.explainCodegen());
        }
        if (mode == CodegenOptions.Mode.TIERED && execution <= 2) {
          assertEquals(0, generated, "tiered execution " + execution + " is still scalar");
        }
        if (mode == CodegenOptions.Mode.TIERED && execution == executions) {
          assertTrue(
              filterRegionGenerated(statement),
              "tiered mode compiles a region containing the filter: " + statement.explainCodegen());
          assertTrue(generated > 0, "the compiled filter region ran in tiered mode");
        }
      }
    }
  }

  @Test
  @Timeout(120)
  void adaptiveModeKeepsTheSelectionRefinementCountAcrossASwitch() throws Exception {
    CodegenOptions options =
        CodegenOptions.defaults()
            .withMode(CodegenOptions.Mode.ADAPTIVE)
            .withAdaptiveBatchThreshold(1);
    try (Database database =
            Database.open(database(), DatabaseOptions.defaults().withCodegen(options));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(LESS);
      assertEquals(17, count(connection, statement), "the first, interpreted execution");
      long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
      while (statement.codegenStatus().values().stream()
          .noneMatch(status -> status.equals("GENERATED"))) {
        assertTrue(
            System.nanoTime() < deadline,
            "the adaptive compile finished: " + statement.codegenStatus());
        Thread.sleep(10);
      }
      try (QueryResults.Rows rows = QueryResults.materialize(connection.execute(statement))) {
        assertEquals(1, rows.rowCount());
        assertEquals(17, rows.getLong(0, 0), "after the switch");
        long generated = 0;
        for (int operator : statement.codegenStatus().keySet()) {
          generated += rows.profile().get(QueryProfile.Metric.GENERATED_BATCHES, operator);
        }
        assertTrue(generated > 0, "the compiled region ran");
      }
    }
  }

  @Test
  @Timeout(120)
  void theInMemoryChainReturnsTheHandCounts() {
    InMemoryStorage storage = CsrDeletesInMemory.storage();
    assertEquals(
        List.of(List.of(34L)),
        InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), NOT_EQUAL));
    assertEquals(
        List.of(List.of(17L)),
        InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), LESS));
    assertEquals(
        List.of(List.of(23L)),
        InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), GREATER_NOT_EQUAL));
  }
}
