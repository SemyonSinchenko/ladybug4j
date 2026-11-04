package io.github.semyonsinchenko.ladybug4j.main.list;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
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
 * List and array query semantics end to end, against hand-derived expectations from the pinned
 * {@code v0.22.1} sources ({@code src/function/list}): constructors, extraction, slices,
 * membership, position, movement, ranges, comparisons, and the lambdas, over constants and over an
 * in-memory table whose rows carry their own lists and thresholds.
 */
@Timeout(120)
class ListQueriesTest {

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

  private static String failure(String query) {
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () -> QueryResults.materialize(connection.query(query)).close(),
            query);
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation.nativeMessage();
      }
      // A constant list expression folds, and fails, at prepare, as native does.
      if (cause instanceof BinderException binder) {
        return binder.getMessage();
      }
    }
    throw new AssertionError(query + " failed without an evaluation error", failure);
  }

  @Test
  void constructorsKeepNullElementsAndDefaultTheirChildType() {
    assertEquals(
        List.of(
            list(), list((Object) null), list(1L, null), list(list(1L), list(2L)), list(1L, 2L)),
        row("RETURN [], [NULL], [1,NULL], [[1],[2]], array_value(1,2)"));
    try (QueryResults.Rows rows =
        QueryResults.materialize(connection.query("RETURN [1,,3], array_value('a', NULL)"))) {
      assertEquals(List.of("LIST_CREATION(1,,3)", "ARRAY_VALUE(a,)"), rows.names());
      assertEquals(List.of(LogicalTypeId.LIST, LogicalTypeId.ARRAY), rows.types());
      assertEquals(list(1L, null, 3L), rows.rows().getFirst()[0]);
      assertEquals(list("a", null), rows.rows().getFirst()[1]);
    }
  }

  @Test
  void extractionIsOneBasedWithNegativeIndicesFromTheEnd() {
    assertEquals(List.of(10L, 20L, "b"), row("RETURN [10,20][1], [10,20][-1], ['a','b'][2]"));
    assertEquals(Arrays.asList((Object) null), row("RETURN [10,NULL][2]"));
    assertEquals(List.of(list(2L, 3L)), row("RETURN [[1],[2,3]][-1]"));
    assertEquals(
        "Runtime exception: List extract takes 1-based position.", failure("RETURN [10,20][0]"));
    assertEquals(
        "Runtime exception: list_extract(list, index): index=3 is out of range.",
        failure("RETURN [10,20][3]"));
    assertEquals(
        "Runtime exception: list_extract(list, index): index=-3 is out of range.",
        failure("RETURN list_element(array_value(10,20), -3)"));
  }

  @Test
  void slicesNormalizeTheirInclusiveEndpoints() {
    assertEquals(
        List.of(list(20L, 30L), list(), list(10L, 20L, 30L), list(10L, 20L), list(30L)),
        row(
            "RETURN list_slice([10,20,30], 2, -1), list_slice([10,20,30], 3, 1), [10,20,30][:],"
                + " [10,20,30][..2], array_slice(array_value(10,20,30), -1, 9)"));
    assertEquals(List.of(list(10L), list()), row("RETURN [10,20][-9:1], [10,20][3:]"));
  }

  @Test
  void membershipSkipsNullElementsAndPropagatesNullOperands() {
    assertEquals(
        Arrays.asList(false, true, null, null),
        row("RETURN 2 IN [1,NULL], 1 IN [1,NULL], NULL IN [1,NULL], list_contains(NULL, 1)"));
    // Nested elements compare with native nested equality, where two nulls are equal.
    assertEquals(
        List.of(true, false, true, true),
        row(
            "RETURN list_has(['a','b'],'b'), list_contains([], 1), [1] IN [[2],[1]],"
                + " [NULL] IN [[NULL]]"));
  }

  @Test
  void positionReportsTheFirstMatchOrZero() {
    assertEquals(
        List.of(2L, 0L, 0L, 1L, 2L),
        row(
            "RETURN list_position([1,2,2],2), list_position([1,NULL],3), list_position([1,2],'a'),"
                + " list_indexof([[1],[1]], [1]), array_position([date('2020-01-01'),"
                + " date('2021-01-01')], date('2021-01-01'))"));
  }

  @Test
  void movementFunctionsKeepElementNullsAndPropagateNullLists() {
    assertEquals(
        Arrays.asList(list(1L, 2L, 3L), list(1L, 2L), list(2L, 1L), list(3L, null, 1L), null),
        row(
            "RETURN list_concat([1],[2,3]), list_append([1],2), list_prepend([1],2),"
                + " list_reverse([1,NULL,3]), list_concat(NULL, [1])"));
    assertEquals(
        Arrays.asList(null, null, list("a", "b"), list(list(1L), list(2L))),
        row(
            "RETURN list_append([1,2], NULL), list_prepend([1], NULL), list_cat([], ['a','b']),"
                + " array_push_back([[1]], [2])"));
  }

  @Test
  void rangesIncludeTheirEndAndRejectStepZero() {
    assertEquals(
        List.of(list(1L, 2L, 3L), list(3L, 2L, 1L), list(), list(5L), list(0L, 3L, 6L)),
        row("RETURN range(1,3), range(3,1,-1), range(3,1), range(5,5), range(0,7,3)"));
    assertEquals("Runtime exception: Step of range cannot be 0.", failure("RETURN range(1,3,0)"));
    assertTrue(
        failure("RETURN range(0, 9223372036854775807)").startsWith("Runtime exception: range("),
        "an unrepresentable range fails with a managed error");
  }

  @Test
  void comparisonsAreLexicographicWithNullsLast() {
    assertEquals(
        Arrays.asList(true, true, true, false, null, true, true),
        row(
            "RETURN [1,NULL] = [1,NULL], [1,NULL] > [1,2], [1] < [1,0], [] > [1], [1] = NULL,"
                + " ['a','b'] <> ['a'], array_value(1,2) <= array_value(1,3)"));
  }

  private static long count(String query) {
    return (Long) row(query).getFirst();
  }

  @Test
  void internalIdListsCompareWithTheScalarIdOrder() {
    String edges = "MATCH (a:del)-[:dr]->(b:del) ";
    // All six operators over INTERNAL_ID leaves agree with the scalar ID comparison per edge.
    for (String op : List.of("=", "<>", "<", "<=", ">", ">=")) {
      assertEquals(
          count(edges + "WHERE id(a) " + op + " id(b) RETURN count(*)"),
          count(edges + "WHERE [id(a)] " + op + " [id(b)] RETURN count(*)"),
          op);
      assertEquals(
          count(edges + "WHERE id(a) " + op + " id(b) RETURN count(*)"),
          count(edges + "WHERE [id(a), id(b)] " + op + " [id(b), id(a)] RETURN count(*)"),
          "first difference decides: " + op);
    }
    assertTrue(
        count(edges + "WHERE id(a) = id(b) RETURN count(*)")
                + count(edges + "WHERE id(a) <> id(b) RETURN count(*)")
            > 0);
    // A null element is greater than every ID; a shorter equal prefix is less.
    assertEquals(
        Arrays.asList(true, true, false, true, null),
        row(
            "MATCH (a:del) WHERE a.id = 0 RETURN [NULL, id(a)] > [id(a)], [id(a)] < [id(a), NULL],"
                + " [id(a)] <> [id(a)], [[id(a)]] >= [[id(a)]], [id(a)] < NULL"));
  }

  @Test
  void sizeCountsElementsOfListsAndArrays() {
    assertEquals(
        Arrays.asList(3L, 2L, 0L, null),
        row(
            "RETURN size([1,2,3]), cardinality(array_value(1,2)), size([]), size(list_concat(NULL,"
                + " [1]))"));
  }

  @Test
  void lambdasTransformAndFilterInElementOrder() {
    assertEquals(
        List.of(list(3L), list(true, false, null), list(list(2L), list()), list(1L, 1L)),
        row(
            "RETURN list_filter([1,NULL,3], x -> x > 1), list_transform([1,2,NULL], x -> x = 1),"
                + " list_transform([[1,2],[3]], y -> list_filter(y, z -> z = 2)),"
                + " list_transform([5,6], x -> 1)"));
    assertEquals(
        Arrays.asList(list(), list(1L, 2L)),
        row("RETURN list_filter([], x -> x > 1), list_filter([1,2], (x, y) -> x = y)"));
  }

  // ---------------------------------------------------------------------------------------------
  // Table-backed: per-row lists, captured parent values, keys.

  private static final int LONG = 5000;

  private static InMemoryTables table() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("v", LogicalTypeId.STRING),
                property("t", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING))
            .build();
    catalog =
        InMemoryTables.withPropertyType(catalog, "T", "v", LogicalType.list(LogicalType.INT64));
    catalog =
        InMemoryTables.withPropertyType(catalog, "T", "s", LogicalType.list(LogicalType.STRING));
    List<Object> longList = new ArrayList<>();
    for (long i = 0; i < LONG; i++) {
      longList.add(i % 7 == 0 ? null : i);
    }
    return InMemoryTables.builder(catalog)
        .column("T", "id", 0L, 1L, 2L, 3L, 4L, 5L)
        .column("T", "v", longList, list(1L, 2L, 3L), null, list(), list(1L, 2L, 3L), list(3L))
        .column("T", "t", 4990L, 1L, 0L, 0L, 2L, null)
        .column("T", "s", list("a"), list(), null, list("a"), list("b", null), list("a"))
        .build();
  }

  private static List<List<Object>> query(InMemoryTables tables, String cypher) {
    InMemoryStorage storage = InMemoryStorage.of(tables);
    List<List<Object>> rows =
        new ArrayList<>(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), cypher));
    rows.sort(Comparator.comparing(r -> String.valueOf(r.getFirst())));
    return rows;
  }

  private static String failure(InMemoryTables tables, String cypher) {
    InMemoryStorage storage = InMemoryStorage.of(tables);
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () -> InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), cypher),
            cypher);
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation.nativeMessage();
      }
    }
    throw new AssertionError(cypher + " failed without an evaluation error", failure);
  }

  @Test
  void aLambdaBodyReportsTheFirstFailingParentAndSkipsUnselectedRows() {
    // Row 0 fails in its first child batch, row 4 in a later one; only selected rows evaluate.
    String body = "RETURN n.id, list_transform(n.v, x -> [x][n.t])";
    try (InMemoryTables tables = table()) {
      assertEquals(
          "Runtime exception: list_extract(list, index): index=4990 is out of range.",
          failure(tables, "MATCH (n:T) " + body));
      assertEquals(
          "Runtime exception: list_extract(list, index): index=2 is out of range.",
          failure(tables, "MATCH (n:T) WHERE n.id > 0 " + body));
      assertEquals(
          List.of(List.of(1L, list(1L, 2L, 3L)), List.of(5L, Arrays.asList((Object) null))),
          query(tables, "MATCH (n:T) WHERE n.id IN [1, 5] " + body));
    }
  }

  @Test
  void filtersUseTheirOwnRowsCapturedThresholdAcrossChildBatches() {
    try (InMemoryTables tables = table()) {
      List<List<Object>> rows =
          query(
              tables,
              "MATCH (n:T) RETURN n.id, list_filter(n.v, x -> x > n.t),"
                  + " list_transform(n.v, x -> x = n.t), size(n.v)");
      assertEquals(6, rows.size());
      List<Object> expectedLong = new ArrayList<>();
      List<Object> transformed = new ArrayList<>();
      for (long i = 0; i < LONG; i++) {
        Long value = i % 7 == 0 ? null : i;
        if (value != null && value > 4990) {
          expectedLong.add(value);
        }
        transformed.add(value == null ? null : value == 4990);
      }
      assertEquals(List.of(0L, expectedLong, transformed, (long) LONG), rows.get(0));
      assertEquals(List.of(1L, list(2L, 3L), list(true, false, false), 3L), rows.get(1));
      assertEquals(Arrays.asList(2L, null, null, null), rows.get(2));
      assertEquals(List.of(3L, list(), list(), 0L), rows.get(3));
      assertEquals(List.of(4L, list(3L), list(false, true, false), 3L), rows.get(4));
      assertEquals(Arrays.asList(5L, list(), Arrays.asList((Object) null), 1L), rows.get(5));
    }
  }

  @Test
  void listKeysGroupCountAndDeduplicateUnderNativeNullEquality() {
    try (InMemoryTables tables = table()) {
      List<List<Object>> groups = query(tables, "MATCH (n:T) RETURN n.s, COUNT(*)");
      assertEquals(
          List.of(
              List.of(list(), 1L),
              List.of(list("a"), 3L),
              List.of(list("b", null), 1L),
              Arrays.asList(null, 1L)),
          groups);
      assertEquals(
          List.of(List.of(3L, 5L)),
          query(tables, "MATCH (n:T) RETURN COUNT(DISTINCT n.s), COUNT(n.s)"));
      assertEquals(4, query(tables, "MATCH (n:T) RETURN DISTINCT n.s").size());
      List<List<Object>> ordered = query(tables, "MATCH (n:T) RETURN n.id, n.s ORDER BY n.id");
      assertEquals(list("b", null), ordered.get(4).get(1));
      assertEquals(
          List.of(List.of(1L, true), List.of(4L, true)),
          query(tables, "MATCH (n:T) WHERE n.v = [1,2,3] RETURN n.id, 2 IN n.v"));
    }
  }
}
