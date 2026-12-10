package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 154: {@code UNION ALL}, {@code UNION}, and disconnected patterns through a cross product,
 * end to end through {@link InMemoryQueries} with 1 and 3 workers, against hand-derived rows.
 */
class UnionQueriesTest {

  private static final int N = 3000;

  /** Person {@code i} knows {@code i+1} and {@code i+2}; three organisations. */
  private static InMemoryTables tables() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "P", "id", property("id", LogicalTypeId.INT64), property("g", LogicalTypeId.INT64))
            .node("O", "id", property("id", LogicalTypeId.INT64))
            .rel("K", "P", "P");
    Object[] ids = new Object[N];
    Object[] groups = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 3);
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog)
            .column("P", "id", ids)
            .column("P", "g", groups)
            .column("O", "id", 0L, 1L, 2L);
    for (int i = 0; i < N; i++) {
      builder.edge("K", i, (i + 1) % N);
      builder.edge("K", i, (i + 2) % N);
    }
    return builder.build();
  }

  private static List<String> run(InMemoryStorage storage, String query, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    List<String> rows = new ArrayList<>();
    for (List<Object> row :
        InMemoryQueries.execute(storage, plan, ExecutionOptions.withThreads(threads))) {
      rows.add(row.toString());
    }
    rows.sort(null);
    return rows;
  }

  private static void assertRows(InMemoryStorage storage, String query, List<String> expected) {
    List<String> sorted = new ArrayList<>(expected);
    sorted.sort(null);
    for (int threads : new int[] {1, 3}) {
      assertEquals(sorted, run(storage, query, threads), threads + " workers: " + query);
    }
  }

  private static String row(Object... values) {
    return List.of(values).toString();
  }

  @Test
  void unionAllKeepsEveryRowAndUnionRemovesDuplicates() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<String> all = new ArrayList<>();
      List<String> distinct = new ArrayList<>();
      for (long g = 0; g < 3; g++) {
        for (int copy = 0; copy < N / 3; copy++) {
          all.add(row(g));
          all.add(row(g));
        }
        distinct.add(row(g));
      }
      assertRows(storage, "MATCH (a:P) RETURN a.g UNION ALL MATCH (b:P) RETURN b.g", all);
      assertRows(storage, "MATCH (a:P) RETURN a.g UNION MATCH (b:P) RETURN b.g", distinct);
    }
  }

  /** Arms with extends, so their groups are expanded, and an arm without rows. */
  @Test
  void armsOfDifferentShapes() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<String> expected = new ArrayList<>();
      for (long i = 0; i < 10; i++) {
        expected.add(row(i, (i + 1) % N));
        expected.add(row(i, (i + 2) % N));
      }
      for (long o = 0; o < 3; o++) {
        expected.add(row(o, o));
      }
      assertRows(
          storage,
          "MATCH (a:P)-[:K]->(b:P) WHERE a.id < 10 RETURN a.id, b.id UNION ALL MATCH (o:O)"
              + " RETURN o.id, o.id UNION ALL MATCH (c:P) WHERE c.id < 0 RETURN c.id, c.g",
          expected);
    }
  }

  /** An arm with its own order and limit. */
  @Test
  void anArmWithALimit() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      assertRows(
          storage,
          "MATCH (a:P) RETURN a.id ORDER BY a.id LIMIT 2 UNION ALL MATCH (o:O) RETURN o.id",
          List.of(row(0L), row(1L), row(0L), row(1L), row(2L)));
    }
  }

  /** A disconnected pattern joins by a cross product, the larger side probing. */
  @Test
  void disconnectedPatterns() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<String> pairs = new ArrayList<>();
      for (long i = 0; i < N; i++) {
        for (long o = 0; o < 3; o++) {
          pairs.add(row(i, o));
        }
      }
      assertRows(storage, "MATCH (a:P), (o:O) RETURN a.id, o.id", pairs);
      List<String> filtered = new ArrayList<>();
      for (long i = 0; i < 5; i++) {
        filtered.add(row(i, i + 1, 2L));
        filtered.add(row(i, i + 2, 2L));
      }
      assertRows(
          storage,
          "MATCH (a:P)-[:K]->(b:P), (o:O) WHERE a.id < 5 AND o.id = 2 RETURN a.id, b.id, o.id",
          filtered);
      assertRows(storage, "MATCH (a:P), (o:O) WHERE o.id = 9 RETURN a.id, o.id", List.of());
      assertEquals(
          List.of(row((long) N * 3)), run(storage, "MATCH (a:P), (o:O) RETURN count(*)", 3));
    }
  }

  @Test
  void explainShowsTheUnionScan() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String explain =
          InMemoryQueries.map(
                  storage,
                  InMemoryStatistics.of(storage),
                  "MATCH (a:P) RETURN a.g UNION MATCH (b:P) RETURN b.g")
              .explain();
      assertTrue(explain.contains("UNION_ALL_SCAN"), explain);
      assertTrue(explain.contains("union arm"), explain);
    }
  }
}
