package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenVerificationException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Compilation modes, per-execution bindings, the database-wide cache, fallback on compile failure,
 * and verification mode through the public API (design D10).
 */
class CodegenModesTest {

  static final String FILTERS =
      "MATCH (c:Comment) WHERE c.content CONTAINS \"a\" AND c.length > 100 RETURN c.ID, c.length";

  static final String DATES =
      "MATCH (p:Person)<-[:hasModerator]-(f:Forum) WHERE p.birthday > DATE(\"1990-01-01\")"
          + " AND f.title CONTAINS \"e\" RETURN p.ID, f.ID";

  static Path database() {
    return BinderFixtures.repositoryRoot()
        .resolve("fixtures/native-v47/optimizer/benchmark-small-db");
  }

  static Database open(CodegenOptions codegen) {
    return Database.open(database(), DatabaseOptions.defaults().withCodegen(codegen));
  }

  /** The result rows rendered and sorted, with the profile. */
  record Outcome(List<String> rows, QueryProfile profile) {}

  static Outcome run(Connection connection, PreparedStatement statement) {
    try (QueryResult result = connection.execute(statement)) {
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

  static long generatedBatches(QueryProfile profile, Map<Integer, String> status) {
    long batches = 0;
    for (int operator : status.keySet()) {
      batches += profile.get(QueryProfile.Metric.GENERATED_BATCHES, operator);
    }
    return batches;
  }

  static List<String> scalarRows(String query) {
    try (Database database =
            open(CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
        Connection connection = database.connect()) {
      return run(connection, connection.prepare(query)).rows();
    }
  }

  @Test
  void interpretedModeNeverCompiles() {
    try (Database database =
            open(CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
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

  @Test
  void eagerModeCompilesAtPrepareAndEqualsScalar() {
    for (String query : List.of(FILTERS, DATES)) {
      List<String> expected = scalarRows(query);
      try (Database database = open(CodegenOptions.defaults());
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

  private static String connectionFor(CodegenOptions.Mode mode, String query) {
    try (Database database = open(CodegenOptions.defaults().withMode(mode));
        Connection connection = database.connect()) {
      return connection.prepare(query).explain();
    }
  }

  @Test
  void tieredModeRunsScalarUntilTheThresholdThenGenerated() {
    List<String> expected = scalarRows(FILTERS);
    try (Database database = open(CodegenOptions.defaults().withMode(CodegenOptions.Mode.TIERED));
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
    try (Database database = open(CodegenOptions.defaults().withMode(CodegenOptions.Mode.TIERED));
        Connection first = database.connect();
        Connection second = database.connect()) {
      PreparedStatement statement = first.prepare(FILTERS);
      int source = statement.plan().pipelines().getFirst().source().id();
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        List<Future<Outcome>> outcomes = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
          Connection connection = i % 2 == 0 ? first : second;
          outcomes.add(
              pool.submit(
                  () -> {
                    synchronized (connection) {
                      return run(connection, statement);
                    }
                  }));
        }
        for (Future<Outcome> future : outcomes) {
          Outcome outcome = future.get(60, TimeUnit.SECONDS);
          assertEquals(expected, outcome.rows());
          long generated = generatedBatches(outcome.profile(), statement.codegenStatus());
          long pulled = outcome.profile().get(QueryProfile.Metric.BATCHES, source);
          assertTrue(
              generated == 0 || generated == pulled,
              generated + " generated of " + pulled + " batches: one backend per execution");
        }
      } finally {
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
      }
    }
  }

  @Test
  void aSecondConnectionPreparingTheSameQueryHitsTheCache() {
    try (Database database = open(CodegenOptions.defaults());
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
            open(CodegenOptions.defaults().withFault(CodegenOptions.Fault.COMPILE_FAILURE));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertTrue(statement.codegenStatus().containsValue("COMPILE_FAILED"));
      assertFalse(statement.codegenStatus().containsValue("GENERATED"));
      Outcome outcome = run(connection, statement);
      assertEquals(expected, outcome.rows());
      assertEquals(0, generatedBatches(outcome.profile(), statement.codegenStatus()));
      String report = statement.explainCodegen();
      assertTrue(report.contains("status COMPILE_FAILED: injected compile failure"), report);
    }
  }

  @Test
  void verificationModeEqualsScalarAndReportsAnInjectedMismatch() {
    List<String> expected = scalarRows(FILTERS);
    try (Database database = open(CodegenOptions.defaults().withVerify(true));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertEquals(expected, run(connection, statement).rows());
    }
    try (Database database =
            open(
                CodegenOptions.defaults()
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
