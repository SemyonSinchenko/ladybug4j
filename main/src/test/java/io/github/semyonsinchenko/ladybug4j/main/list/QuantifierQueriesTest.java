package io.github.semyonsinchenko.ladybug4j.main.list;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 114 quantifiers end to end, against hand-derived expectations from the pinned {@code
 * v0.22.1} {@code execQuantifierFunc}: only valid true predicates count, a null list gives null, an
 * empty list compares a zero count with a zero size, each parent uses its own elements and captured
 * threshold across child batches, and a predicate without its variable is unsupported.
 */
@Timeout(120)
class QuantifierQueriesTest {

  private static Database database;
  private static Connection connection;

  @BeforeAll
  static void open() {
    database = Database.open(PipelineFixture.fixture("csr-scan/csr-deletes-db/csr-deletes-db"));
    connection = database.connect();
  }

  @AfterAll
  static void close() {
    connection.close();
    database.close();
  }

  private static List<Object> row(String query) {
    try (QueryResults.Rows rows = QueryResults.materialize(connection.query(query))) {
      assertEquals(1, rows.rowCount(), query);
      return Arrays.asList(rows.rows().getFirst());
    }
  }

  @Test
  void nullElementsAndPredicatesCountAsNotTrue() {
    assertEquals(
        List.of(false, false, true, true),
        row(
            "RETURN all(x IN [1, NULL] WHERE x > 0), any(x IN [NULL] WHERE x > 0),"
                + " none(x IN [NULL] WHERE x > 0), single(x IN [1, 2, NULL] WHERE x > 1)"));
  }

  @Test
  void emptyListsCompareZeroWithZeroAndNullListsAreNull() {
    assertEquals(
        List.of(true, false, true, false),
        row(
            "RETURN all(x IN [] WHERE x > 0), any(x IN [] WHERE x > 0),"
                + " none(x IN [] WHERE x > 0), single(x IN [] WHERE x > 0)"));
    assertEquals(
        Arrays.asList(null, null, null, null),
        row(
            "RETURN all(x IN list_concat(NULL, [1]) WHERE x > 0),"
                + " any(x IN list_concat(NULL, [1]) WHERE x > 0),"
                + " none(x IN list_concat(NULL, [1]) WHERE x > 0),"
                + " single(x IN list_concat(NULL, [1]) WHERE x > 0)"));
  }

  @Test
  void columnNamesFollowTheNativeFunctionNames() {
    try (QueryResults.Rows rows =
        QueryResults.materialize(
            connection.query(
                "RETURN all(x IN [1] WHERE x > 0), none(x IN [1] WHERE x > 0),"
                    + " single(x IN [1] WHERE x > 0), any(x IN [1] WHERE x > 0)"))) {
      assertEquals(
          List.of(
              "ALL(LIST_CREATION(1),x->x > 0)",
              "None(LIST_CREATION(1),x->x > 0)",
              "Single(LIST_CREATION(1),x->x > 0)",
              "ANY(LIST_CREATION(1),x->x > 0)"),
          rows.names());
    }
  }

  @Test
  void aPredicateWithoutItsVariableIsUnsupported() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> connection.query("RETURN all(x IN [1, 2] WHERE 1 = 1)").close());
    assertEquals("LBJ-binder-unsupported-expressions", failure.diagnosticId());
  }

  // ---------------------------------------------------------------------------------------------
  // Table-backed: per-row lists and captured thresholds across child batches.

  private static final int LONG = 5000;

  private static InMemoryTables table() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("v", LogicalTypeId.STRING),
                property("t", LogicalTypeId.INT64))
            .build();
    catalog =
        InMemoryTables.withPropertyType(catalog, "T", "v", LogicalType.list(LogicalType.INT64));
    List<Object> longList = new ArrayList<>();
    for (long i = 0; i < LONG; i++) {
      longList.add(i % 7 == 0 ? null : i);
    }
    return InMemoryTables.builder(catalog)
        .column("T", "id", 0L, 1L, 2L, 3L, 4L, 5L)
        .column("T", "v", longList, list(1L, 2L, 3L), null, list(), list(1L, 2L, 3L), list(3L))
        .column("T", "t", 4990L, 1L, 0L, 0L, 2L, null)
        .build();
  }

  private static List<List<Object>> query(InMemoryTables tables, String cypher) {
    InMemoryStorage storage = InMemoryStorage.of(tables);
    List<List<Object>> rows =
        new ArrayList<>(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), cypher));
    rows.sort(Comparator.comparing(r -> String.valueOf(r.getFirst())));
    return rows;
  }

  @Test
  void eachParentUsesItsOwnElementsAndThresholdAcrossChildBatches() {
    try (InMemoryTables tables = table()) {
      List<List<Object>> rows =
          query(
              tables,
              "MATCH (n:T) RETURN n.id, all(x IN n.v WHERE x > n.t), any(x IN n.v WHERE x > n.t),"
                  + " none(x IN n.v WHERE x > n.t), single(x IN n.v WHERE x = n.t)");
      // Row 0: 5000 elements over three child batches; nulls at multiples of 7. Values above
      // 4990 exist, so ALL is false (nulls and smaller values), ANY true, NONE false, and 4990 is
      // a multiple of neither 7 nor null, so SINGLE is true.
      assertEquals(List.of(0L, false, true, false, true), rows.get(0));
      assertEquals(List.of(1L, false, true, false, true), rows.get(1));
      assertEquals(Arrays.asList(2L, null, null, null, null), rows.get(2));
      assertEquals(List.of(3L, true, false, true, false), rows.get(3));
      assertEquals(List.of(4L, false, true, false, true), rows.get(4));
      // A null threshold makes every predicate null, which counts as not true.
      assertEquals(List.of(5L, false, false, true, false), rows.get(5));
    }
  }

  @Test
  void aFailingPredicateReportsTheFirstFailingParent() {
    try (InMemoryTables tables = table()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      RuntimeException failure =
          assertThrows(
              RuntimeException.class,
              () ->
                  InMemoryQueries.execute(
                      storage,
                      InMemoryStatistics.of(storage),
                      "MATCH (n:T) WHERE n.id > 0 RETURN n.id, any(x IN n.v WHERE [x][n.t] > 0)"));
      String message = null;
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        if (cause instanceof ExpressionEvaluationException evaluation) {
          message = evaluation.nativeMessage();
        }
      }
      assertTrue(message != null, failure.toString());
      assertEquals(
          "Runtime exception: list_extract(list, index): index=2 is out of range.", message);
    }
  }
}
