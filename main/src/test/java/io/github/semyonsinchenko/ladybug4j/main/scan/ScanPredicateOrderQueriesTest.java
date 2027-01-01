package io.github.semyonsinchenko.ladybug4j.main.scan;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The measured order of a scan's predicates: when the planned first conjunct drops no row and a
 * later one drops almost every row, the scan moves the selective conjunct ahead during the
 * execution, reports the switch in its profile, keeps the planned order in EXPLAIN, and returns the
 * rows of the planned order, interpreted and adaptive, with one and several workers.
 */
@Timeout(300)
class ScanPredicateOrderQueriesTest {

  private static final int N = 600_000;

  /** Both conjuncts get the same default estimate, so the planned order is the written order. */
  static final String QUERY = "MATCH (p:P) WHERE p.a % 1 = 0 AND p.b % 50 = 0 RETURN count(p.id)";

  private static final InMemoryStorage STORAGE = storage(N);
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  /** A table of {@code n} nodes whose {@code b % 50 = 0} holds for one in fifty. */
  static InMemoryStorage storage(int n) {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("a", LogicalTypeId.INT64),
                property("b", LogicalTypeId.INT64));
    Object[] ids = new Object[n];
    Object[] a = new Object[n];
    Object[] b = new Object[n];
    for (int i = 0; i < n; i++) {
      ids[i] = (long) i;
      a[i] = (long) ((i * 7919L) % 1000);
      b[i] = (long) ((i * 31L) % 10_000);
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(catalog.build())
            .column("P", "id", ids)
            .column("P", "a", a)
            .column("P", "b", b)
            .build());
  }

  private static long handCount() {
    long count = 0;
    for (int i = 0; i < N; i++) {
      if ((i * 31L) % 10_000 % 50 == 0) {
        count++;
      }
    }
    return count;
  }

  private static String scanLine(InMemoryQueries.Prepared statement) {
    for (String line : statement.plan().explain().split("\n")) {
      if (line.contains("SCAN_NODE_TABLE")) {
        return line;
      }
    }
    throw new AssertionError("no scan in " + statement.plan().explain());
  }

  @Test
  void theSelectiveConjunctMovesAheadAndResultsMatch() {
    long expected = handCount();
    for (CodegenOptions.Mode mode :
        new CodegenOptions.Mode[] {CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.ADAPTIVE}) {
      try (InMemoryQueries.Prepared statement =
          InMemoryQueries.prepare(
              STORAGE, STATISTICS, QUERY, CodegenOptions.defaults().withMode(mode))) {
        String scan = scanLine(statement);
        assertTrue(scan.contains(" predicates=["), scan);
        assertTrue(scan.indexOf("p.a") < scan.indexOf("p.b"), "planned order in EXPLAIN: " + scan);

        InMemoryQueries.Outcome single = statement.execute(ExecutionOptions.withThreads(1));
        assertEquals(expected, single.rows().getFirst().getFirst(), mode.name());
        assertTrue(
            single.profile().total(QueryProfile.Metric.PREDICATE_ORDER_CHANGES) > 0,
            mode + ": " + single.profile());

        InMemoryQueries.Outcome several = statement.execute(ExecutionOptions.withThreads(4));
        assertEquals(expected, several.rows().getFirst().getFirst(), mode + " at 4 workers");
        assertTrue(scanLine(statement).equals(scan), "EXPLAIN keeps the planned order");
      }
    }
  }

  @Test
  void aWellPlannedScanKeepsItsOrder() {
    String query = "MATCH (p:P) WHERE p.b % 50 = 0 AND p.a % 1 = 0 RETURN count(p.id)";
    try (InMemoryQueries.Prepared statement =
        InMemoryQueries.prepare(
            STORAGE,
            STATISTICS,
            query,
            CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED))) {
      InMemoryQueries.Outcome outcome = statement.execute(ExecutionOptions.withThreads(1));
      assertEquals(handCount(), outcome.rows().getFirst().getFirst());
      assertEquals(0, outcome.profile().total(QueryProfile.Metric.PREDICATE_ORDER_CHANGES));
    }
  }
}
