package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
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
 * Three-valued {@code NOT} through whole queries in every execution tier: interpreted, eager and
 * adaptive execution return the same rows over in-memory benchmark data, as a filter and as a
 * projected value. The vector evaluator and generated stages are checked value by value against the
 * row oracle in {@link ScalarDifferentialTest}.
 */
@Timeout(180)
class NotCodegenModesTest {

  private static final List<String> QUERIES =
      List.of(
          "MATCH (p:Person) WHERE NOT p.ID > 1000100 RETURN p.ID",
          "MATCH (p:Person) WHERE NOT (p.ID > 1000050 AND p.ID < 1000200) RETURN p.ID, NOT p.ID ="
              + " 1000004",
          "MATCH (p:Person) RETURN p.ID, NOT p.firstName CONTAINS 'a', NOT NOT p.ID < 1000020");

  private static final InMemoryStorage STORAGE = BenchmarkData.standard();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static List<String> rows(CodegenOptions.Mode mode, String query) {
    List<String> rendered = new ArrayList<>();
    for (List<Object> row :
        InMemoryQueries.execute(
                STORAGE,
                STATISTICS,
                query,
                ExecutionOptions.withThreads(1),
                CodegenOptions.defaults()
                    .withMode(mode)
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO))
            .rows()) {
      rendered.add(row.toString());
    }
    rendered.sort(null);
    return rendered;
  }

  @Test
  void everyTierReturnsTheInterpretedRows() {
    List<List<String>> interpreted = new ArrayList<>();
    for (String query : QUERIES) {
      interpreted.add(rows(CodegenOptions.Mode.INTERPRETED, query));
    }
    assertFalse(interpreted.getFirst().isEmpty(), "some persons have an ID of at most 1000100");
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE)) {
      int i = 0;
      for (String query : QUERIES) {
        assertEquals(interpreted.get(i++), rows(mode, query), mode + " " + query);
      }
    }
  }

  @Test
  void notAsAFilterKeepsExactlyTheRowsWhereItsOperandIsFalse() {
    CodegenOptions.Mode mode = CodegenOptions.Mode.INTERPRETED;
    List<String> negated = rows(mode, "MATCH (p:Person) WHERE NOT p.ID > 1000100 RETURN p.ID");
    List<String> complement = rows(mode, "MATCH (p:Person) WHERE p.ID <= 1000100 RETURN p.ID");
    assertEquals(complement, negated);
    // Person IDs are 1000000 to 1000249, so 101 of the 250 persons pass.
    assertEquals(101, negated.size());
    assertTrue(negated.size() < rows(mode, "MATCH (p:Person) RETURN p.ID").size());
  }
}
