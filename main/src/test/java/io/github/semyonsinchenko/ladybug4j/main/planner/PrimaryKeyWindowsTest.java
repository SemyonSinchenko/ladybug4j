package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A primary-key equality on a node of several tables whose key is each table's primary key: the
 * scan looks the key up in every table's index and reads only the window holding each found node,
 * where native scans every table. Rows equal the full scan's.
 */
@Timeout(300)
class PrimaryKeyWindowsTest {

  /** Rows of each table: A holds ids [0, 10000), B ids [5000, 15000). */
  private static final int ROWS = 10_000;

  private static final InMemoryTables TABLES = tables();

  private static final InMemoryStorage STORAGE = InMemoryStorage.of(TABLES);

  @AfterAll
  static void close() {
    TABLES.close();
  }

  private static InMemoryTables tables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "A", "id", property("id", LogicalTypeId.INT64), property("x", LogicalTypeId.INT64))
            .node(
                "B", "id", property("id", LogicalTypeId.INT64), property("y", LogicalTypeId.STRING))
            .build();
    Object[] aIds = new Object[ROWS];
    Object[] xs = new Object[ROWS];
    Object[] bIds = new Object[ROWS];
    Object[] ys = new Object[ROWS];
    for (int i = 0; i < ROWS; i++) {
      aIds[i] = (long) i;
      xs[i] = (long) i * 3;
      bIds[i] = (long) i + 5000;
      ys[i] = "b" + (i + 5000);
    }
    return InMemoryTables.builder(catalog)
        .column("A", "id", aIds)
        .column("A", "x", xs)
        .column("B", "id", bIds)
        .column("B", "y", ys)
        .build();
  }

  private static final String QUERY = "MATCH (n:A:B {id: $k}) RETURN label(n), n.id, n.x, n.y";

  private static List<List<Object>> rows(BoundValue key, CodegenOptions.Mode mode, int threads) {
    Map<String, BoundValue> values = new HashMap<>();
    values.put("k", key);
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.executeRepeatedly(
                    STORAGE,
                    InMemoryStatistics.of(STORAGE),
                    QUERY,
                    ParameterValues.of(values),
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO),
                    2)
                .getLast()
                .rows());
    rows.sort(Comparator.comparing(r -> String.valueOf(r.getFirst())));
    return rows;
  }

  private static BoundValue key(long value) {
    return new BoundValue.IntegerValue(LogicalTypeId.INT64, value);
  }

  @Test
  void aKeyOverBothTablesReadsOnlyTheLookupWindows() {
    PhysicalPlan plan =
        InMemoryQueries.map(
            STORAGE,
            InMemoryStatistics.of(STORAGE),
            QUERY,
            ParameterValues.of(Map.of("k", key(7000))));
    assertTrue(plan.explain().contains("keyWindows=$k index=_PK"), plan.explain());
    assertTrue(plan.explain().contains("FILTER"), plan.explain());
    QueryProfile profile =
        InMemoryQueries.executeRepeatedly(
                STORAGE,
                InMemoryStatistics.of(STORAGE),
                QUERY,
                ParameterValues.of(Map.of("k", key(7000))),
                ExecutionOptions.withThreads(4),
                CodegenOptions.defaults(),
                1)
            .getFirst()
            .profile();
    // One window per table holding the key, not every morsel of both tables.
    assertEquals(2, profile.total(QueryProfile.Metric.MORSELS));
  }

  @Test
  void rowsEqualTheFullScanForEveryKeyTierAndWorkerCount() {
    Map<Long, List<List<Object>>> expected = new HashMap<>();
    expected.put(7000L, List.of(List.of("A", 7000L, 21000L), List.of("B", 7000L)));
    expected.put(100L, List.of(List.of("A", 100L, 300L)));
    expected.put(14999L, List.of(List.of("B", 14999L)));
    expected.put(20000L, List.of());
    expected.put(2047L, List.of(List.of("A", 2047L, 6141L)));
    expected.put(2048L, List.of(List.of("A", 2048L, 6144L)));
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        for (Map.Entry<Long, List<List<Object>>> entry : expected.entrySet()) {
          List<List<Object>> want = new ArrayList<>();
          for (List<Object> row : entry.getValue()) {
            boolean inA = row.getFirst().equals("A");
            want.add(
                Arrays.asList(
                    row.get(0),
                    row.get(1),
                    inA ? row.get(2) : null,
                    inA ? null : "b" + row.get(1)));
          }
          assertEquals(
              want,
              rows(key(entry.getKey()), mode, threads),
              "key " + entry.getKey() + " " + mode + " x" + threads);
        }
        assertEquals(List.of(), rows(new BoundValue.NullValue(), mode, threads), "null key");
      }
    }
  }

  @Test
  void aKeyThatIsNotThePrimaryKeyOfEveryTableScans() {
    PhysicalPlan plan =
        InMemoryQueries.map(
            STORAGE, InMemoryStatistics.of(STORAGE), "MATCH (n:A:B {x: 3}) RETURN n.id");
    assertFalse(plan.explain().contains("keyWindows"), plan.explain());
  }
}
