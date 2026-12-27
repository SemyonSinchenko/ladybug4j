package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Floating {@code SUM} and {@code AVG} are compensated and integer {@code AVG} is the exact
 * quotient rounded once, in every tier with 1 and 4 workers.
 */
@Timeout(300)
class CompensatedSumQueryTest {

  private static final InMemoryTables TABLES = table();

  private static final InMemoryStorage STORAGE = InMemoryStorage.of(TABLES);

  @AfterAll
  static void close() {
    TABLES.close();
  }

  private static InMemoryTables table() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("g", LogicalTypeId.INT64),
                property("d", LogicalTypeId.DOUBLE),
                property("i", LogicalTypeId.INT64))
            .build();
    return InMemoryTables.builder(catalog)
        .column("T", "id", 0L, 1L, 2L, 3L, 4L, 5L)
        .column("T", "g", 0L, 0L, 0L, 1L, 1L, 1L)
        .column("T", "d", 1e16, 1.0, -1e16, 0.1, 0.2, 0.3)
        .column("T", "i", Long.MAX_VALUE, Long.MAX_VALUE, 1L, 1L, 2L, 2L)
        .build();
  }

  private static List<List<Object>> query(String cypher, CodegenOptions.Mode mode, int threads) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    STORAGE,
                    InMemoryStatistics.of(STORAGE),
                    cypher,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
                .rows());
    rows.sort(Comparator.comparing(r -> (Long) r.getFirst()));
    return rows;
  }

  private static void check(String cypher, List<List<Object>> expected) {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(expected, query(cypher, mode, threads), cypher + " " + mode + " x" + threads);
      }
    }
  }

  @Test
  void floatingSumsKeepWhatAPlainSumLoses() {
    // A plain sum in scan order gives 0.0 for group 0 (native's result) and 0.6000000000000001
    // for group 1; the compensated sums are the exact sums rounded once.
    check(
        "MATCH (t:T) RETURN t.g, SUM(t.d), AVG(t.d)",
        List.of(List.of(0L, 1.0, 1.0 / 3), List.of(1L, 0.6, 0.6 / 3)));
  }

  @Test
  void integerAverageIsTheExactQuotientRoundedOnce() {
    // (2 * (2^63 - 1) + 1) / 3 = (2^64 - 1) / 3 = 6148914691236517205, nearest double 2^62 * 4/3.
    check(
        "MATCH (t:T) RETURN t.g, AVG(t.i)",
        List.of(List.of(0L, 6148914691236517205.0), List.of(1L, 5.0 / 3)));
  }
}
