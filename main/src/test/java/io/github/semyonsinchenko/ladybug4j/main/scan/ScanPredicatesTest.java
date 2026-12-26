package io.github.semyonsinchenko.ladybug4j.main.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.main.testing.BenchmarkData;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scan predicates: conjuncts of the filters directly above a node scan run inside the scan,
 * fixed-width ones first, a conjunct that may raise behind the conjuncts applied before it, and the
 * results equal the same filters applied over the unfiltered scan in every codegen mode, over
 * in-memory benchmark data.
 */
class ScanPredicatesTest {

  private static final String SHAPE =
      "MATCH (c:Comment) WHERE c.content CONTAINS 'a' AND c.length > 100 RETURN count(c.ID)";

  private static final InMemoryStorage STORAGE = BenchmarkData.standard();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryQueries.Prepared prepare(String query, CodegenOptions.Mode mode) {
    return InMemoryQueries.prepare(
        STORAGE, STATISTICS, query, CodegenOptions.defaults().withMode(mode));
  }

  private static String scanLine(PhysicalPlan plan) {
    for (String line : plan.explain().split("\n")) {
      if (line.contains("SCAN_NODE_TABLE")) {
        return line;
      }
    }
    throw new AssertionError("no scan in " + plan.explain());
  }

  /** The expected count, from every comment's two properties filtered in Java. */
  private static long handCount() {
    long count = 0;
    for (List<Object> row :
        InMemoryQueries.execute(
            STORAGE, STATISTICS, "MATCH (c:Comment) RETURN c.content, c.length")) {
      String content = (String) row.get(0);
      if (content != null
          && content.contains("a")
          && row.get(1) != null
          && (Long) row.get(1) > 100) {
        count++;
      }
    }
    return count;
  }

  private static long count(InMemoryQueries.Prepared statement) {
    return (Long) statement.execute(ExecutionOptions.withThreads(1)).rows().getFirst().getFirst();
  }

  @Test
  @Timeout(120)
  void theFixedWidthPredicateRunsFirstAndResultsMatch() {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      try (InMemoryQueries.Prepared statement = prepare(SHAPE, mode)) {
        String scan = scanLine(statement.plan());
        int length = scan.indexOf("c.length");
        int contains = scan.indexOf("CONTAINS");
        // The scan decodes only the predicate columns and its source applies the row filter, so
        // it owns both conjuncts and their filters leave the plan.
        assertTrue(scan.contains(" predicates=["), scan);
        assertTrue(length >= 0 && contains > length, "length before CONTAINS: " + scan);
        String explain = statement.plan().explain();
        assertEquals(0, explain.split("FILTER", -1).length - 1, explain);
        long expected = handCount();
        assertTrue(expected > 0, "the data has matching comments");
        assertEquals(expected, count(statement), SHAPE + " in " + mode);
      }
    }
  }

  @Test
  @Timeout(120)
  void aPrimaryKeyScanTakesNoScanPredicates() {
    PhysicalPlan plan =
        InMemoryQueries.map(
            STORAGE, STATISTICS, "MATCH (c:Comment) WHERE c.ID = 1 AND c.length > 0 RETURN c.ID");
    assertFalse(scanLine(plan).contains("redicates=["), plan.explain());
  }

  @Test
  @Timeout(120)
  void aConjunctThatMayRaiseRunsBehindItsGuardInTheScan() {
    // The division divides by zero for every comment with a length, but the guard
    // written before it, `c.length < 0`, keeps no row. The scan may take both conjuncts; the
    // division then runs only behind the guard, so no row raises, in every mode.
    String query =
        "MATCH (c:Comment) WHERE c.length < 0 AND 100 / (c.length - c.length) > 1"
            + " RETURN count(*)";
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      try (InMemoryQueries.Prepared statement = prepare(query, mode)) {
        String scan = scanLine(statement.plan());
        assertTrue(scan.contains(" predicates=["), scan);
        assertEquals(0, count(statement), query + " in " + mode);
      }
    }
  }

  @Test
  @Timeout(120)
  void aConjunctThatMayRaiseWithoutAGuardStillFails() {
    // Alone, the division is needed at every row: the query fails whether or not the scan takes
    // it. (With an error-free conjunct after it, the planner may apply that one first and succeed.)
    String query = "MATCH (c:Comment) WHERE 100 / (c.length - c.length) > 1 RETURN count(*)";
    try (InMemoryQueries.Prepared statement = prepare(query, CodegenOptions.Mode.INTERPRETED)) {
      assertThrows(RuntimeException.class, () -> count(statement));
    }
  }
}
