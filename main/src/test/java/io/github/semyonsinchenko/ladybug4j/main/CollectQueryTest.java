package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code COLLECT} end to end: grouped and ungrouped, {@code DISTINCT}, nulls skipped, an empty or
 * all-null group as an empty list, factorized multiplicity, and fixed-width, Boolean, 128-bit and
 * string elements, in every execution tier with one and four workers. Element order within a list
 * is arrival order, which parallel execution does not fix, so lists are compared sorted.
 */
@Timeout(300)
class CollectQueryTest {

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
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING),
                property("city", LogicalTypeId.STRING),
                property("age", LogicalTypeId.INT32),
                property("ok", LogicalTypeId.BOOL),
                property("big", LogicalTypeId.INT128))
            .build();
    return InMemoryTables.builder(catalog)
        .column("P", "id", 1L, 2L, 3L, 4L, 5L)
        .column("P", "name", "ann", "a rather long name over twelve", null, "dan", "eve")
        .column("P", "city", "x", "x", "y", "y", null)
        .column("P", "age", 30, null, 30, 40, null)
        .column("P", "ok", true, false, null, true, false)
        .column(
            "P",
            "big",
            new java.math.BigInteger("170141183460469231731687303715884105727"),
            java.math.BigInteger.ONE,
            null,
            java.math.BigInteger.TWO.negate(),
            java.math.BigInteger.ZERO)
        .build();
  }

  private static List<List<Object>> rows(String cypher, CodegenOptions.Mode mode, int threads) {
    List<List<Object>> rows = new ArrayList<>();
    for (List<Object> row :
        InMemoryQueries.execute(
                STORAGE,
                InMemoryStatistics.of(STORAGE),
                cypher,
                ExecutionOptions.withThreads(threads),
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
            .rows()) {
      List<Object> sorted = new ArrayList<>();
      for (Object value : row) {
        if (value instanceof List<?> list) {
          List<Object> elements = new ArrayList<>(list);
          elements.sort(Comparator.comparing(String::valueOf));
          sorted.add(elements);
        } else {
          sorted.add(value);
        }
      }
      rows.add(sorted);
    }
    rows.sort(Comparator.comparing(String::valueOf));
    return rows;
  }

  private static void check(String cypher, List<List<Object>> expected) {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(expected, rows(cypher, mode, threads), cypher + " " + mode + " x" + threads);
      }
    }
  }

  private static List<Object> row(Object... values) {
    return new ArrayList<>(Arrays.asList(values));
  }

  @Test
  void groupedStringsSkipNulls() {
    check(
        "MATCH (p:P) RETURN p.city, collect(p.name)",
        List.of(
            row(null, List.of("eve")),
            row("x", List.of("a rather long name over twelve", "ann")),
            row("y", List.of("dan"))));
  }

  @Test
  void ungroupedFixedWidthAndBooleanElements() {
    check(
        "MATCH (p:P) RETURN collect(p.age), collect(p.ok), collect(p.id)",
        List.of(
            row(
                List.of(30, 30, 40),
                List.of(false, false, true, true),
                List.of(1L, 2L, 3L, 4L, 5L))));
    // INT128 list elements come back as their two words; sorted by their text.
    check(
        "MATCH (p:P) RETURN collect(p.big)",
        List.of(
            row(
                List.of(
                    new Int128(-1, Long.MAX_VALUE),
                    new Int128(-2, -1),
                    new Int128(0, 0),
                    new Int128(1, 0)))));
  }

  @Test
  void emptyAndAllNullGroupsAreEmptyLists() {
    check("MATCH (p:P) WHERE p.id > 100 RETURN collect(p.name)", List.of(row(List.of())));
    check(
        "MATCH (p:P) RETURN p.city, collect(p.age)",
        List.of(row(null, List.of()), row("x", List.of(30)), row("y", List.of(30, 40))));
  }

  @Test
  void distinctElements() {
    check(
        "MATCH (p:P) RETURN collect(DISTINCT p.city), collect(DISTINCT p.age)",
        List.of(row(List.of("x", "y"), List.of(30, 40))));
    check(
        "MATCH (p:P) RETURN p.age, collect(DISTINCT p.city)",
        List.of(row(30L, List.of("x", "y")), row(40L, List.of("y")), row(null, List.of("x"))));
  }

  @Test
  void multiplicityRepeatsElements() {
    check(
        "UNWIND [1, 2] AS k MATCH (p:P) WHERE p.id < 3 RETURN collect(p.name)",
        List.of(
            row(
                List.of(
                    "a rather long name over twelve",
                    "a rather long name over twelve",
                    "ann",
                    "ann"))));
    check(
        "UNWIND [1, 2] AS k MATCH (p:P) WHERE p.id < 3 RETURN k, collect(p.id)",
        List.of(row(1L, List.of(1L, 2L)), row(2L, List.of(1L, 2L))));
  }

  @Test
  void aCollectedListFeedsUnwindAndSize() {
    check(
        "MATCH (p:P) WITH p.city AS c, collect(p.id) AS ids WHERE c IS NOT NULL"
            + " UNWIND ids AS i RETURN c, i",
        List.of(row("x", 1L), row("x", 2L), row("y", 3L), row("y", 4L)));
    check(
        "MATCH (p:P) RETURN p.city, size(collect(p.name))",
        List.of(row(null, 1L), row("x", 2L), row("y", 1L)));
  }
}
