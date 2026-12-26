package io.github.semyonsinchenko.ladybug4j.main.nested;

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
 * Struct, map and union regions in every execution tier, over in-memory benchmark data:
 * interpreted, eager, and adaptive execution return the same values and the same first error; each
 * structural kernel reports its specific fusion boundary in the code-generation report while an
 * independent INT64 comparison of the same query still compiles. A structural node never enters a
 * fused stage, so no generated class or stage cache entry depends on field names or union members;
 * they are resolved per evaluator.
 */
@Timeout(180)
class StructMapUnionCodegenModesTest {

  private static final List<String> QUERIES =
      List.of(
          "MATCH (p:Person) WHERE p.ID > 10 RETURN p.ID, {a: p.ID, b: p.firstName},"
              + " {a: p.ID, b: [p.ID]}.b",
          "MATCH (p:Person) WHERE map_extract(map([p.ID, 1], [p.firstName, 'x']), p.ID) <> []"
              + " AND p.ID > 0 RETURN p.ID, map_keys(map([p.firstName], [p.ID])),"
              + " size(map([p.ID], [p.ID]))",
          "MATCH (p:Person) WHERE union_tag(union_value(k := p.ID)) = 'k' RETURN p.ID,"
              + " union_value(v := p.firstName), union_extract(union_value(n := p.ID), 'n')",
          "MATCH (p:Person) WHERE {a: p.ID} < {a: 500} RETURN p.ID, {a: p.ID} = {b: p.ID}",
          "MATCH (p:Person) RETURN {g: p.gender} AS s, COUNT(*), COUNT(DISTINCT"
              + " union_value(i := p.ID))");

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
            () -> run(mode, "MATCH (p:Person) WHERE p.ID > 10 RETURN map([p.ID], [1, 2])"));
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation.nativeMessage() + " at " + evaluation.source().renderedText();
      }
    }
    return failure.toString();
  }

  @Test
  void theReportNamesEachStructuralBoundaryAndCompilesTheScalarRegion() {
    // A region reports its first unfusable node, so each structural kernel gets its own query.
    List<List<String>> cases =
        List.of(
            List.of("{a: p.ID}", "produces a struct from per-field sources"),
            List.of("map_extract(map([p.ID], [1]), p.ID)", "reads a map operand's entry domain"),
            List.of("map([p.ID], [1])", "produces a map's entry list"),
            List.of("union_value(t := p.ID)", "produces a dense union"),
            List.of(
                "union_tag(union_value(t := p.ID))",
                "reads a struct or union operand's child views"),
            List.of("{a: p.ID}.a", "copies a struct field or union member"));
    for (List<String> structural : cases) {
      String report =
          run(
                  CodegenOptions.Mode.EAGER,
                  "MATCH (p:Person)<-[:hasModerator]-(f:Forum) WHERE p.birthday >"
                      + " DATE(\"1990-01-01\") AND f.title CONTAINS \"e\""
                      + " RETURN f.ID, "
                      + structural.get(0))
              .codegenReport();
      assertTrue(report.contains("status GENERATED"), report);
      assertTrue(report.contains(structural.get(1)), report);
    }
  }
}
