package io.github.semyonsinchenko.ladybug4j.main.nested;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Struct, map and union query semantics end to end, against expectations derived from the pinned
 * {@code v0.22.1} sources ({@code src/function/struct}, {@code src/function/map}, {@code
 * src/function/union}, {@code src/function/comparison_functions.cpp}) and checked against the
 * released oracle while writing them: constructors, field access, map and union functions,
 * comparisons with native's name-sensitive equality, grouping and DISTINCT, over constants and over
 * the native {@code scan-struct-db} fixture. The three recorded divergences from native, where
 * native loses information, are pinned here with native's output named in the assertion message.
 */
@Timeout(120)
class StructMapUnionQueriesTest {

  private static Database database;
  private static Connection connection;

  @BeforeAll
  static void open() {
    database = Database.open(PipelineFixture.fixture("node-scan/scan-struct-db/scan-struct-db"));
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

  private static List<List<Object>> rows(String query) {
    try (QueryResults.Rows rows = QueryResults.materialize(connection.query(query))) {
      List<List<Object>> out = new ArrayList<>();
      for (Object[] values : rows.rows()) {
        out.add(Arrays.asList(values));
      }
      return out;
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
      if (cause instanceof BinderException binder) {
        return binder.getMessage();
      }
    }
    throw new AssertionError(query + " failed without an evaluation error", failure);
  }

  @Test
  void constructorsProduceValidValuesKeepingNulls() {
    assertEquals(
        List.of(struct(1L, "x"), list(struct("k", 1L)), union(0, 2L), list(struct(1L), struct(2L))),
        row("RETURN {a: 1, b: 'x'}, map(['k'], [1]), union_value(n := 2), [{a: 1}, {a: 2}]"));
    assertEquals(
        Arrays.asList(struct(1L, null), true, union(0, null), true),
        row(
            "RETURN {a: 1, b: NULL}, {a: 1, b: NULL} IS NOT NULL, union_value(a := NULL),"
                + " union_value(a := NULL) IS NOT NULL"));
  }

  @Test
  void structFieldsReadTheirValuesAndNulls() {
    assertEquals(Arrays.asList(null, 1L), row("RETURN {a: 1, b: NULL}.b, {a: 1, b: 'x'}.a"));
    assertEquals(
        List.of(1L, 1L, 7L),
        row("RETURN {a: 1}.A, struct_extract({a: [1,2], b: {c: 1}}, 'b').c, id({_ID: 7})"));
    // Row 2 of S has a null st.a under a valid st; row 1 a null st.
    assertEquals(
        List.of(Arrays.asList(0L, 748L), Arrays.asList(1L, null), Arrays.asList(2L, null)),
        rows("MATCH (s:S) WHERE s.id < 3 RETURN s.id, s.st.a ORDER BY s.id"));
  }

  @Test
  void nestedNullsCompareEqualAndOrderLast() {
    // Row 2's st.a is a null INT64, so {a: s.st.a} is a valid struct with a null field.
    assertEquals(
        List.of(true, false, true, false),
        row(
            "MATCH (s:S) WHERE s.id = 2 RETURN {a: 1} < {a: s.st.a}, {a: 1} = {a: s.st.a},"
                + " {a: s.st.a} = {a: s.st.a}, {a: s.st.a} < {a: 1}"));
  }

  @Test
  void structComparisonsFollowNativeNameSensitiveEquality() {
    assertEquals(
        List.of(true, false, false, true, false),
        row(
            "RETURN {a: 1, b: 'x'} = {a: 1, b: 'x'}, {a: 1} = {b: 1}, {a: 1, b: 2} = {b: 2, a: 1},"
                + " {a: 1} < {a: 2}, union_value(a := 1) = union_value(b := 1)"));
    // Native LessThan is !(GreaterThan || Equals), and Equals fails on the different names.
    assertEquals(
        List.of(true, true, false, false, true, true),
        row(
            "RETURN {a: 1} < {b: 1}, {a: 1} <= {b: 1}, {a: 1} >= {b: 1}, {a: 2} < {b: 1},"
                + " union_value(a := 1) < union_value(b := 1), union_value(b := 1) <"
                + " union_value(a := 1)"));
    assertEquals(
        List.of(true, true, true),
        row(
            "RETURN map([1,2],[3,4]) = map([1,2],[3,4]), map([1],[3]) < map([1,2],[3,4]),"
                + " list_contains([{a: 1}], {a: 1})"));
  }

  @Test
  void mapsPairListsAndExtractEveryMatchingValue() {
    assertEquals(
        List.of(list(2L, 3L), list(), 2L),
        row(
            "RETURN map_extract(map([1,1],[2,3]), 1), element_at(map(['a'],[1]), 'b'),"
                + " size(map([1,2],[3,4]))"));
    assertEquals(
        List.of(list(1L), list("a"), list(1L), 1L),
        row(
            "RETURN map_extract(map(['a'],[1]), 'a'), map_keys(map(['a'],[1])),"
                + " map_values(map(['a'],[1])), size(map(['a'],[1]))"));
    // Row 2 stores the map {k=1, k=2}: duplicate keys survive, in stored order.
    assertEquals(
        List.of(list(1L, 2L), list("k", "k"), 2L),
        row(
            "MATCH (s:S) WHERE s.id = 2 RETURN map_extract(s.mp, 'k'), map_keys(s.mp),"
                + " size(s.mp)"));
  }

  @Test
  void mapKeysAndValuesKeepFixedWidthNullsUnlikeNative() {
    assertEquals(
        List.of(list(3L, null), list(1L, null)),
        row("RETURN map_values(map([1,2],[3,NULL])), map_keys(map([1,NULL],[3,4]))"),
        "recorded divergence: native v0.22.1 returns [3,0] and [1,0]");
  }

  @Test
  void aNullMapKeyNeverMatchesUnlikeNative() {
    assertEquals(
        List.of(list(), list()),
        row(
            "RETURN map_extract(map([NULL, 1], [5, 6]), 0), map_extract(map([NULL, 'a'], [5, 6]),"
                + " '')"),
        "recorded divergence: native v0.22.1 returns [5] and [5], because it compares a null"
            + " key's zeroed value bytes");
  }

  @Test
  void unalignedListsFailTheBatch() {
    assertEquals(
        "Runtime exception: Unaligned key list and value list.", failure("RETURN map([1],[2,3])"));
    assertEquals(
        "Runtime exception: Unaligned key list and value list.",
        failure("MATCH (s:S) RETURN map([s.id], [1, 2])"));
  }

  @Test
  void unionTagsTellANullUnionFromANullMember() {
    assertEquals(
        List.of("a", "x", "q"),
        row(
            "RETURN union_tag(union_value(a := NULL)), union_tag(union_value(x := 1)),"
                + " union_extract(union_value(y := 'q'), 'y')"));
    // Row 2 is a valid x union whose value is null; row 19 is a null union.
    assertEquals(
        List.of(Arrays.asList(2L, "x", true), Arrays.asList(19L, null, false)),
        rows(
            "MATCH (s:S) WHERE s.id IN [2, 19] RETURN s.id, union_tag(s.u), s.u IS NOT NULL"
                + " ORDER BY s.id"));
  }

  @Test
  void extractingAnInactiveMemberIsNullUnlikeNative() {
    assertEquals(
        List.of(
            Arrays.asList(0L, null, 0L),
            Arrays.asList(1L, "later", null),
            Arrays.asList(2L, null, null),
            Arrays.asList(19L, null, null)),
        rows(
            "MATCH (s:S) WHERE s.id IN [0, 1, 2, 19] RETURN s.id, union_extract(s.u, 'y'),"
                + " union_extract(s.u, 'x') ORDER BY s.id"),
        "recorded divergence: native v0.22.1 returns the stored inactive bytes, 0 for INT64");
  }

  @Test
  void sameTypedUnionMembersKeepTheirTag() {
    assertEquals(
        List.of(Arrays.asList("b", union(1, 0L))),
        rows("MATCH (s:S) WHERE s.id = 0 RETURN union_tag(s.u2), s.u2"));
  }

  @Test
  void groupingSeparatesANullUnionFromANullMember() {
    List<List<Object>> groups =
        new ArrayList<>(rows("MATCH (s:S) WHERE s.id IN [2, 19, 20] RETURN s.u, count(*)"));
    groups.sort(Comparator.comparing(group -> (Long) group.get(1)));
    assertEquals(List.of(Arrays.asList(union(0, null), 1L), Arrays.asList(null, 2L)), groups);
    assertEquals(List.of(2855L, 2855L), row("MATCH (s:S) RETURN count(DISTINCT s.u), count(s.u)"));
    assertEquals(
        List.of(2L), row("MATCH (s:S) WHERE s.id IN [2, 2, 19] RETURN count(DISTINCT {k: s.u})"));
  }

  /**
   * Stored structs and maps with repeats, null parents and null fields: the counts are those of the
   * committed typed fixture values ({@code expected-values.json}). Rows 2, 261, 703 and 1141 store
   * {@code {a: NULL, b: NULL, c: NULL}}, row 1 a null struct; rows 1, 23, 48 and 63 store an empty
   * map.
   */
  @Test
  void groupingAndDistinctShareKeysOfEqualStoredStructsAndMaps() {
    assertEquals(
        List.of(2849L, 2866L, 2513L, 2865L),
        row(
            "MATCH (s:S) RETURN count(DISTINCT s.st), count(s.st), count(DISTINCT s.mp),"
                + " count(s.mp)"));
    List<List<Object>> structs =
        new ArrayList<>(
            rows("MATCH (s:S) WHERE s.id IN [0, 1, 2, 261, 703, 1141] RETURN s.st, count(*)"));
    structs.sort(Comparator.comparing(group -> (Long) group.get(1)));
    assertEquals(3, structs.size(), structs.toString());
    assertEquals(Arrays.asList(struct(null, null, null), 4L), structs.get(2));
    List<List<Object>> maps =
        new ArrayList<>(rows("MATCH (s:S) WHERE s.id IN [0, 1, 23, 48, 63] RETURN s.mp, count(*)"));
    maps.sort(Comparator.comparing(group -> (Long) group.get(1)));
    assertEquals(
        List.of(Arrays.asList(list(struct("xyZaéZ9", 974L)), 1L), Arrays.asList(list(), 4L)), maps);
  }

  @Test
  void orderingAndMinMaxOverUnionsAndMapsFailWithNativeMessages() {
    assertEquals(
        "Binder exception: Cannot order by s.u. Order by UNION(x INT64, y STRING) is not"
            + " supported.",
        failure("MATCH (s:S) RETURN s.u ORDER BY s.u"));
    assertEquals(
        "Binder exception: Cannot order by s.mp. Order by MAP(STRING, INT64) is not supported.",
        failure("MATCH (s:S) RETURN s.mp ORDER BY s.mp"));
    for (String function : List.of("MIN", "MAX")) {
      for (String argument : List.of("s.u", "s.mp", "s.st")) {
        String message =
            failure("MATCH (s:S) RETURN " + function.toLowerCase() + "(" + argument + ")");
        assertEquals(
            true,
            message.startsWith(
                "Binder exception: Function "
                    + function
                    + " did not receive correct arguments:\nActual:   ("),
            message);
      }
    }
  }
}
