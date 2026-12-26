package io.github.semyonsinchenko.ladybug4j.main.list;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.main.testing.BenchmarkData;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * List regions in every execution tier, over in-memory benchmark data: interpreted, eager, and
 * adaptive execution return the same values and the same first error, a list kernel reports its
 * specific fusion boundary in the code-generation report, and an independent scalar region of the
 * same query still compiles. The RESULT copies per tier are in {@link ListCopiesQueryEventTest}.
 */
@Timeout(180)
class ListCodegenModesTest {

  static final List<String> QUERIES =
      List.of(
          "MATCH (p:Person) WHERE p.ID > 10 RETURN p.ID, [p.ID, NULL, p.ID][-1],"
              + " size([p.firstName])",
          "MATCH (p:Person) WHERE list_contains([p.ID, 1, 2, 3], 2) AND p.ID > 0 RETURN p.ID,"
              + " list_filter([p.ID, 3, NULL], x -> x > 2), list_transform([p.firstName], y -> y ="
              + " 'a')",
          "MATCH (p:Person) WHERE [p.ID] < [500] RETURN p.ID, range(p.ID, p.ID, 1)[1:],"
              + " list_reverse(list_append([p.ID], p.ID))",
          "MATCH (p:Person) RETURN [p.firstName] AS l, COUNT(*)",
          "MATCH (p:Person) WHERE any(x IN [p.ID, 3] WHERE x > 20) RETURN p.ID,"
              + " all(x IN [p.ID, NULL] WHERE x > 10), none(y IN [p.firstName] WHERE y = 'a'),"
              + " single(x IN [p.ID, 1, 2] WHERE x < 2)");

  private static final InMemoryStorage STORAGE = BenchmarkData.standard();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryQueries.Outcome run(CodegenOptions.Mode mode, String query) {
    return InMemoryQueries.execute(
        STORAGE,
        STATISTICS,
        query,
        ExecutionOptions.withThreads(1),
        CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(java.time.Duration.ZERO));
  }

  private static List<String> rows(CodegenOptions.Mode mode, String query) {
    List<String> rendered = new ArrayList<>();
    for (List<Object> row : run(mode, query).rows()) {
      rendered.add(row.toString());
    }
    rendered.sort(null);
    return rendered;
  }

  @Test
  void everyTierReturnsTheInterpretedValuesAndFirstError() {
    List<List<String>> interpreted = new ArrayList<>();
    String interpretedError;
    for (String query : QUERIES) {
      interpreted.add(rows(CodegenOptions.Mode.INTERPRETED, query));
    }
    interpretedError = firstError(CodegenOptions.Mode.INTERPRETED);
    assertFalse(interpreted.getFirst().isEmpty(), "the data has persons");
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE)) {
      int i = 0;
      for (String query : QUERIES) {
        assertEquals(interpreted.get(i++), rows(mode, query), mode + " " + query);
      }
      assertEquals(interpretedError, firstError(mode), mode.toString());
    }
  }

  private static String firstError(CodegenOptions.Mode mode) {
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () -> run(mode, "MATCH (p:Person) WHERE p.ID > 10 RETURN [p.ID][0]"));
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation.nativeMessage() + " at " + evaluation.source().renderedText();
      }
    }
    return failure.toString();
  }

  @Test
  void theReportNamesTheListFusionBoundaryAndCompilesTheScalarRegion() {
    String report =
        run(
                CodegenOptions.Mode.EAGER,
                "MATCH (p:Person)<-[:hasModerator]-(f:Forum) WHERE p.birthday >"
                    + " DATE(\"1990-01-01\") AND f.title CONTAINS \"e\""
                    + " RETURN f.ID, list_filter([p.ID, 3], x -> x > p.ID)")
            .codegenReport();
    assertTrue(report.contains("status GENERATED"), report);
    assertTrue(report.contains("evaluates its lambda in the list's element domain"), report);
  }
}
