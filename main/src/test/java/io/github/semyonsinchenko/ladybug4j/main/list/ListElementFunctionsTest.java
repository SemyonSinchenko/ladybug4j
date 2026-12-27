package io.github.semyonsinchenko.ladybug4j.main.list;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The list functions over one list's own elements ({@code src/function/list} at {@code v0.22.1}):
 * ordering, deduplication, membership of a second list, extremes, sums and products, joins, and the
 * reduce, over constants and over table rows of very different lengths, in every execution tier.
 * Expectations are hand-derived and match the native oracle except for the recorded divergences
 * from native defects: an integer sum or product fails on overflow instead of wrapping, the any
 * value of a list without a non-null element is NULL, nested elements sort, and a reduce requires a
 * lambda of two parameters whose body has the element type.
 */
@Timeout(300)
class ListElementFunctionsTest {

  /** Rows of the long list: every seventh element is NULL. */
  private static final int LONG = 5000;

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
                property("v", LogicalType.list(LogicalType.INT64)),
                property("t", LogicalTypeId.INT64),
                property("s", LogicalType.list(LogicalType.STRING)))
            .build();
    List<Object> longList = new ArrayList<>();
    for (long i = 0; i < LONG; i++) {
      longList.add(i % 7 == 0 ? null : (i * 37) % LONG);
    }
    return InMemoryTables.builder(catalog)
        .column("T", "id", 0L, 1L, 2L, 3L, 4L, 5L)
        .column(
            "T", "v", longList, list(3L, 1L, 2L, 1L), null, list(), list(2L, null, 2L), list(7L))
        .column("T", "t", 1L, 1L, 0L, 0L, 2L, null)
        .column("T", "s", list("b", "a"), list(), null, list("a"), list("b", null), list("c", "c"))
        .build();
  }

  private static List<List<Object>> query(String cypher) {
    return query(cypher, CodegenOptions.Mode.INTERPRETED, 1);
  }

  private static List<List<Object>> query(String cypher, CodegenOptions.Mode mode, int threads) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    STORAGE,
                    InMemoryStatistics.of(STORAGE),
                    cypher,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults()
                        .withMode(mode)
                        .withAdaptiveTimeBudget(java.time.Duration.ZERO))
                .rows());
    rows.sort(Comparator.comparing(r -> String.valueOf(r.getFirst())));
    return rows;
  }

  private static List<Object> row(String cypher) {
    List<List<Object>> rows = query(cypher);
    assertEquals(1, rows.size(), cypher);
    return rows.getFirst();
  }

  /** The first error's native message, raised at prepare (binder, folding) or while executing. */
  private static String failure(String cypher) {
    RuntimeException failure = assertThrows(RuntimeException.class, () -> query(cypher), cypher);
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation.nativeMessage();
      }
      if (cause instanceof BinderException binder) {
        return binder.getMessage();
      }
    }
    throw new AssertionError(cypher + " failed without an evaluation error", failure);
  }

  private static List<Long> longValues() {
    List<Long> values = new ArrayList<>();
    for (long i = 0; i < LONG; i++) {
      values.add(i % 7 == 0 ? null : (i * 37) % LONG);
    }
    return values;
  }

  @Test
  void sortsOrderElementsWithNullsFirstByDefault() {
    assertEquals(
        List.of(
            list(1L, 2L, 3L),
            list(3L, 2L, 1L),
            list(null, 1L, 3L),
            list(null, 3L, 1L),
            list(3L, 1L, null),
            list(1L, 3L, null)),
        row(
            "RETURN list_sort([3,1,2]), list_sort([3,1,2], 'DESC'), list_sort([3,NULL,1]),"
                + " list_reverse_sort([3,NULL,1]), list_reverse_sort([3,NULL,1], 'NULLS LAST'),"
                + " list_sort([3,NULL,1], 'asc', 'nulls last')"));
    // Strings sort by bytes; nested elements sort lexicographically with NULL first.
    assertEquals(
        List.of(list("A", "a", "b"), Arrays.asList(null, list(1L), list(1L, null), list(2L, 1L))),
        row("RETURN list_sort(['b', 'A', 'a']), list_sort([[2,1],[1,NULL],NULL,[1]])"));
    assertEquals("Runtime exception: Invalid sortOrder", failure("RETURN list_sort([3,1], 'X')"));
    assertEquals(
        "Runtime exception: Invalid nullOrder", failure("RETURN list_sort([3,1], 'ASC', 'NULLS')"));
  }

  @Test
  void distinctKeepsFirstOccurrencesAndUniqueCountsThem() {
    assertEquals(
        List.of(list(1L, 2L), 2L, list(), 0L, list("b", "a"), list(list(1L), list(2L))),
        row(
            "RETURN list_distinct([1,1,NULL,2]), list_unique([1,1,NULL,2]),"
                + " list_distinct([NULL, NULL]), list_unique([]), list_distinct(['b','a','b']),"
                + " list_distinct([[1],[1],[2]])"));
    assertEquals(Arrays.asList(null, null), row("RETURN list_distinct(NULL), list_unique(NULL)"));
  }

  @Test
  void membershipOfASecondListSkipsItsNulls() {
    assertEquals(
        List.of(true, true, false, true, false, true),
        row(
            "RETURN list_has_all([1,2,3],[1,2]), list_has_any([1,2,3],[5,2]),"
                + " list_has_all([1,2],[1,4]), list_has_all([1,2,NULL],[NULL]),"
                + " list_has_any([1,NULL],[NULL]), list_has_all([1,2],[])"));
    assertEquals(
        Arrays.asList(null, false), row("RETURN list_has_all(NULL, [1]), list_has_any([], [])"));
    assertEquals(
        "Binder exception: Cannot bind LIST_HAS_ANY with parameter type INT64[] and DOUBLE[].",
        failure("RETURN list_has_any([1,2],[2.0])"));
  }

  @Test
  void extremesAndAnyValueSkipNullElements() {
    assertEquals(
        Arrays.asList(1L, "c", "a", true, null, null, 3L, null),
        row(
            "RETURN list_min([3,1,2]), list_max(['a','c','b']), list_min(['b', NULL, 'a']),"
                + " list_max([true,false]), list_min([]), list_max([NULL, NULL]),"
                + " list_any_value([NULL,3,4]), list_any_value([NULL, NULL])"));
    assertEquals(
        "Binder exception: Unsupported inner data type for LIST_MAX: LIST",
        failure("RETURN list_max([[1,2],[1,3]])"));
  }

  @Test
  void sumsAndProductsKeepTheElementTypeAndFailOnIntegerOverflow() {
    assertEquals(
        List.of(6L, 4.0, 6L, 3.0, 0L, 1L, 1L),
        row(
            "RETURN list_sum([1,2,3]), list_sum([1.5,2.5]), list_product([1,2,3]),"
                + " list_product([1.5, 2.0]), list_sum([NULL]), list_product([]),"
                + " list_sum([NULL, 1])"));
    String floatSum = "RETURN list_sum([CAST(1.5 AS FLOAT)])";
    assertEquals(
        List.of(LogicalTypeId.FLOAT),
        InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), floatSum).columnTypes());
    assertEquals(1.5, ((Number) row(floatSum).getFirst()).doubleValue());
    assertEquals(
        "Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.",
        failure("RETURN list_sum([9223372036854775807, 1])"));
    assertEquals(
        "Overflow exception: Value 127 + 1 is not within INT8 range.",
        failure("RETURN list_sum([CAST(127 AS INT8), CAST(1 AS INT8)])"));
    assertEquals(
        "Overflow exception: Value 4611686018427387904 * 4 is not within INT64 range.",
        failure("RETURN list_product([4611686018427387904, 4])"));
    assertEquals(
        "Binder exception: Unsupported inner data type for LIST_SUM: STRING",
        failure("RETURN list_sum(['a'])"));
    assertEquals(
        "Binder exception: Unsupported inner data type for LIST_PRODUCT: BOOL",
        failure("RETURN list_product([true])"));
    // A 128-bit or decimal sum waits for those element types.
    assertThrows(
        UnsupportedFeatureException.class, () -> query("RETURN list_sum([CAST(1 AS INT128)])"));
  }

  @Test
  void toStringJoinsNonNullStringElements() {
    assertEquals(
        Arrays.asList("a,b", "ab", null, null),
        row(
            "RETURN list_to_string(',', ['a', NULL, 'b']), list_to_string('', ['a','b']),"
                + " list_to_string('-', NULL), list_to_string(NULL, ['a'])"));
    // Joining other element types needs their text casts.
    assertThrows(
        UnsupportedFeatureException.class, () -> query("RETURN list_to_string(',', [1,2])"));
  }

  @Test
  void reduceFoldsLeftToRightAndRejectsEmptyLists() {
    assertEquals(
        Arrays.asList(6L, 1L, null, "abc", 123L, list(1L, 2L)),
        row(
            "RETURN list_reduce([1,2,3], (x,y) -> x+y), list_reduce([1], (x,y) -> x+y),"
                + " list_reduce([1,NULL,3], (x,y) -> x+y), list_reduce(['a','b','c'], (x,y) ->"
                + " x+y), list_reduce([1,2,3], (x,y) -> x*10+y), list_reduce([[1],[2]], (x,y) ->"
                + " list_concat(x,y))"));
    assertEquals(
        "Runtime exception: Cannot execute list_reduce on an empty list.",
        failure("RETURN list_reduce([], (x,y) -> x+y)"));
    assertEquals(
        "Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.",
        failure("RETURN list_reduce([9223372036854775807, 1], (x,y) -> x+y)"));
    assertEquals(
        "Binder exception: LIST_REDUCE requires a lambda expression with two parameters, got 1.",
        failure("RETURN list_reduce([1,2,3], x -> x)"));
    assertEquals(
        "Binder exception: LIST_REDUCE requires the result type of lambda expression be INT64,"
            + " got BOOL.",
        failure("RETURN list_reduce([1,2,3], (x,y) -> x > y)"));
  }

  @Test
  void positionOfAnUntypedNullIsNull() {
    assertEquals(
        Arrays.asList(null, null),
        row("RETURN list_position([1,2], NULL), list_position(NULL, 1)"));
  }

  @Test
  void columnsOfVeryDifferentLengthsAgreeWithTheirElements() {
    List<List<Object>> rows =
        query(
            "MATCH (n:T) RETURN n.id, list_sort(n.v), list_reverse_sort(n.v, 'NULLS LAST'),"
                + " list_distinct(n.v), list_unique(n.v), list_min(n.v), list_max(n.v),"
                + " list_sum(n.v), list_any_value(n.v), list_has_all(n.v, [1, 2]),"
                + " list_has_any(n.v, [7, 99])");
    List<Long> values = longValues();
    List<Long> nonNull = new ArrayList<>();
    long sum = 0;
    for (Long value : values) {
      if (value != null) {
        nonNull.add(value);
        sum += value;
      }
    }
    List<Long> ascending = new ArrayList<>(nonNull);
    ascending.sort(null);
    List<Object> sorted = new ArrayList<>();
    for (int i = 0; i < values.size() - nonNull.size(); i++) {
      sorted.add(null);
    }
    sorted.addAll(ascending);
    List<Object> descending = new ArrayList<>(ascending.reversed());
    for (int i = 0; i < values.size() - nonNull.size(); i++) {
      descending.add(null);
    }
    // 37 is coprime to the length, so the non-null elements are already distinct.
    assertEquals(
        Arrays.asList(
            0L,
            sorted,
            descending,
            nonNull,
            (long) nonNull.size(),
            ascending.getFirst(),
            ascending.getLast(),
            sum,
            nonNull.getFirst(),
            true,
            true),
        rows.get(0));
    assertEquals(
        List.of(
            1L,
            list(1L, 1L, 2L, 3L),
            list(3L, 2L, 1L, 1L),
            list(3L, 1L, 2L),
            3L,
            1L,
            3L,
            7L,
            3L,
            true,
            false),
        rows.get(1));
    assertEquals(
        Arrays.asList(2L, null, null, null, null, null, null, null, null, null, null), rows.get(2));
    assertEquals(
        Arrays.asList(3L, list(), list(), list(), 0L, null, null, 0L, null, false, false),
        rows.get(3));
    assertEquals(
        Arrays.asList(
            4L, list(null, 2L, 2L), list(2L, 2L, null), list(2L), 1L, 2L, 2L, 4L, 2L, false, false),
        rows.get(4));
    assertEquals(
        List.of(5L, list(7L), list(7L), list(7L), 1L, 7L, 7L, 7L, 7L, false, true), rows.get(5));
  }

  @Test
  void reduceCapturesItsRowAcrossListsOfDifferentLengths() {
    List<List<Object>> rows =
        query(
            "MATCH (n:T) WHERE size(n.v) > 0 RETURN n.id,"
                + " list_reduce(list_distinct(n.v), (a, b) -> a + b + n.t)");
    long expected = 0;
    boolean first = true;
    for (Long value : longValues()) {
      if (value != null) {
        expected = first ? value : expected + value + 1;
        first = false;
      }
    }
    assertEquals(
        List.of(
            List.of(0L, expected),
            List.of(1L, 3L + 1L + 1L + 2L + 1L),
            List.of(4L, 2L),
            Arrays.asList(5L, 7L)),
        rows);
    assertEquals(
        List.of(List.of(0L, "ba"), List.of(3L, "a"), Arrays.asList(4L, null), List.of(5L, "cc")),
        query("MATCH (n:T) WHERE size(n.s) > 0 RETURN n.id, list_reduce(n.s, (a, b) -> a + b)"));
    assertEquals(
        "Runtime exception: Cannot execute list_reduce on an empty list.",
        failure("MATCH (n:T) RETURN list_reduce(n.v, (a, b) -> a + b)"));
  }

  @Test
  void everyTierAndWorkerCountReturnTheInterpretedValues() {
    List<String> queries =
        List.of(
            "MATCH (n:T) RETURN n.id, list_sort(n.v, 'DESC', 'NULLS LAST'), list_distinct(n.s),"
                + " list_to_string('|', n.s), list_has_any(n.s, ['c'])",
            "MATCH (n:T) RETURN n.id, list_sum(n.v), list_product(list_slice(n.v, 1, 3)),"
                + " list_max(n.s), list_any_value(n.v)",
            "MATCH (n:T) WHERE size(n.v) > 0 RETURN n.id,"
                + " list_reduce(n.v, (a, b) -> CASE WHEN b IS NULL THEN a ELSE a + b END)");
    for (String cypher : queries) {
      List<List<Object>> interpreted = query(cypher);
      for (CodegenOptions.Mode mode :
          List.of(
              CodegenOptions.Mode.INTERPRETED,
              CodegenOptions.Mode.EAGER,
              CodegenOptions.Mode.ADAPTIVE)) {
        for (int threads : new int[] {1, 4}) {
          assertEquals(
              interpreted, query(cypher, mode, threads), mode + "/" + threads + " " + cypher);
        }
      }
    }
  }
}
