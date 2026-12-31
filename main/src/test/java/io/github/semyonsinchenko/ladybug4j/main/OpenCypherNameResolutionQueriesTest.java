package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.main.testing.BenchmarkData;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Name and scope resolution that follows openCypher where native {@code v0.22.1} departs from it,
 * end to end over the benchmark-shaped in-memory data: ORDER BY after a projection, result column
 * names, path names, the precedence of postfix list operators over IN, and the types of struct
 * literals. The native outcomes are recorded in {@code upstream-defects.md}.
 */
@Timeout(300)
class OpenCypherNameResolutionQueriesTest {

  private static final InMemoryStorage STORAGE = BenchmarkData.standard();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryQueries.Outcome run(String query) {
    return InMemoryQueries.execute(
        STORAGE, STATISTICS, query, ExecutionOptions.withThreads(1), CodegenOptions.defaults());
  }

  private static List<List<String>> rows(String query) {
    List<List<String>> out = new ArrayList<>();
    for (List<Object> row : run(query).rows()) {
      List<String> values = new ArrayList<>();
      for (Object value : row) {
        values.add(value == null ? null : value.toString());
      }
      out.add(values);
    }
    return out;
  }

  private static List<String> names(String query) {
    return run(query).plan().columnNames();
  }

  private static String binderError(String query) {
    return assertThrows(BinderException.class, () -> run(query), query).getMessage();
  }

  /** Native sorts by the variable an alias hides; openCypher sorts by the projected value. */
  @Test
  void orderByAfterAProjectionSeesTheNewAliases() {
    assertEquals(
        List.of(List.of("-3"), List.of("-2"), List.of("-1")),
        rows("UNWIND [3, 1, 2] AS x RETURN -x AS x ORDER BY x"));
    assertEquals(
        List.of(List.of("-3")),
        rows("UNWIND [3, 1, 2] AS x WITH -x AS x ORDER BY x LIMIT 1 RETURN x"));
    assertEquals(
        List.of(List.of("3", "-3"), List.of("2", "-2"), List.of("1", "-1")),
        rows("UNWIND [3, 1, 2] AS x RETURN x AS y, -x AS x ORDER BY x"));
  }

  /** An order key written as a projection item sorts by that item, before names resolve. */
  @Test
  void orderByMatchesAProjectionItemByItsText() {
    // By the item c + 1 (k); by the new alias c the count would put [3, 1] first.
    assertEquals(
        List.of(List.of("2", "2"), List.of("3", "1")),
        rows("UNWIND [1, 1, 2] AS c RETURN c + 1 AS k, count(*) AS c ORDER BY c + 1"));
    // By the item -x; by the new alias x the key would be x itself, in the other order.
    assertEquals(
        List.of(List.of("-3"), List.of("-2"), List.of("-1")),
        rows("UNWIND [3, 1, 2] AS x RETURN DISTINCT -x AS x ORDER BY -x"));
  }

  @Test
  void columnNamesFollowTheWrittenItem() {
    assertEquals(List.of("m.ID"), names("MATCH (a:Person) WITH a AS m RETURN m.ID"));
    assertEquals(
        List.of("m.ID", "a.ID"), names("MATCH (a:Person) WITH a AS m, a RETURN m.ID, a.ID"));
    assertEquals(
        List.of("IS_NULL(p)", "IS_NULL(r)", "IS_NOT_NULL(p)"),
        names(
            "MATCH (a:Person) OPTIONAL MATCH p = (a)-[r:knows]->(b:Person)"
                + " RETURN p IS NULL, r IS NULL, p IS NOT NULL"));
    assertEquals(
        List.of("IS_NULL(p)", "IS_NULL(r)"),
        names(
            "MATCH (a:Person) OPTIONAL MATCH p = (a)-[r:knows*1..2]->(b:Person)"
                + " RETURN p IS NULL, r IS NULL"));
  }

  @Test
  void aPathNameAlreadyInScopeIsABinderError() {
    String message = "Binder exception: Variable p already exists.";
    assertEquals(
        message,
        binderError(
            "MATCH p = (a:Person)-[:knows]->(b:Person) MATCH p = (b)-[:knows]->(c:Person)"
                + " RETURN p"));
    assertEquals(message, binderError("WITH 123 AS p MATCH p = (a:Person) RETURN p"));
    assertEquals(message, binderError("MATCH (p:Person) MATCH p = (a:Person) RETURN a"));
    assertEquals(message, binderError("MATCH p = (a:Person), p = (b:Person) RETURN p"));
  }

  @Test
  void aNodeOnlyPathIsAPath() {
    assertEquals(
        List.of(List.of("0", "0", "1", "true", "true")),
        rows(
            "MATCH p = (a:Person) WITH p LIMIT 1"
                + " RETURN length(p), size(rels(p)), size(nodes(p)), is_trail(p), is_acyclic(p)"));
  }

  @Test
  void postfixListOperatorsBindTighterThanIn() {
    assertEquals(
        List.of(List.of("true", "false", "true", "true")),
        rows(
            "RETURN 1 IN [1, 2][1..2], 1 IN [1, 2][2..3], 2 IN [[1], [2]][2],"
                + " 2 IN [1, 2] IN [true]"));
  }

  @Test
  void structLiteralsTakeTheTypesTheyMeet() {
    assertEquals(
        List.of(List.of("[5, null]", "[null, 5]")),
        rows(
            "RETURN list_transform([{count: 5}, {count: NULL}], s -> s.count),"
                + " list_transform([{count: NULL}, {count: 5}], s -> s.count)"));
    assertEquals(
        List.of(List.of("[x, y]", "2")),
        rows(
            "RETURN list_transform([{a: 1, b: 'x'}, {b: 'y', a: 2}], s -> s.b),"
                + " (CASE WHEN false THEN {a: 1, b: 'x'} ELSE {b: 'y', a: 2} END).a"));
  }
}
