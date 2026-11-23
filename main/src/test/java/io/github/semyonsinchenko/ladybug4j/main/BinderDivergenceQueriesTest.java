package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Binder outcomes that depart from native {@code v0.22.1} on purpose (change 135.17), end to end
 * over the benchmark-small fixture in every codegen mode and with one and four workers: two aliases
 * of one carried node keep their own names (D6), items with one unique name share one computed
 * value, and a simplification never drops an aggregate, so the projection still returns one row per
 * group (D7).
 */
@Timeout(600)
class BinderDivergenceQueriesTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static Database open(CodegenOptions.Mode mode, int threads) {
    return Database.open(
        TestDatabases.benchmark(),
        TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(20))
            .withCodegen(CodegenOptions.defaults().withMode(mode).withAdaptiveBatchThreshold(1)));
  }

  private static QueryResults.Rows run(Database database, String query) {
    try (Connection connection = database.connect()) {
      return QueryResults.materialize(connection.query(query));
    }
  }

  private static List<List<String>> text(QueryResults.Rows rows) {
    List<List<String>> out = new ArrayList<>();
    for (Object[] row : rows.rows()) {
      List<String> values = new ArrayList<>();
      for (Object value : row) {
        values.add(value == null ? null : value.toString());
      }
      out.add(values);
    }
    return out;
  }

  /** Runs {@code query} twice per mode and worker count; returns the agreed column names. */
  private static List<String> assertEveryMode(String query, List<List<String>> expected) {
    List<String> names = null;
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        try (Database database = open(mode, threads)) {
          // Twice, so the adaptive mode also runs its compiled stage.
          for (int run = 0; run < 2; run++) {
            QueryResults.Rows rows = run(database, query);
            assertEquals(expected, text(rows), query + " " + mode + " threads " + threads);
            names = rows.names();
          }
        }
      }
    }
    return names;
  }

  private static long scalar(String query) {
    try (Database database = Database.open(TestDatabases.benchmark())) {
      return (Long) run(database, query).rows().getFirst()[0];
    }
  }

  /** Rows of {@code query} on a single-worker database, as the expected text. */
  private static List<List<String>> reference(String query) {
    try (Database database = Database.open(TestDatabases.benchmark())) {
      return text(run(database, query));
    }
  }

  /** Each row of {@code rows} with its columns taken at {@code columns}, in that order. */
  private static List<List<String>> columns(List<List<String>> rows, int... columns) {
    List<List<String>> out = new ArrayList<>();
    for (List<String> row : rows) {
      List<String> picked = new ArrayList<>();
      for (int column : columns) {
        picked.add(row.get(column));
      }
      out.add(picked);
    }
    return out;
  }

  @Test
  void twoAliasesOfOneNodeKeepTheirNames() {
    // Column 0 the node value, column 1 its name, ordered by name (names are unique).
    List<List<String>> organisations =
        reference("MATCH (a:Organisation) RETURN a, a.name ORDER BY a.name");
    assertEquals(
        List.of("k", "j", "a.name", "a.name"),
        assertEveryMode(
            "MATCH (a:Organisation) WITH a AS k, a AS j WHERE k = j"
                + " RETURN k, j, k.name, j.name ORDER BY k.name",
            columns(organisations, 0, 0, 1, 1)));
    // Native rejects ORDER BY over a node value ("Order by NODE is not supported."), so the
    // order key reaches the node through either name.
    assertEquals(
        List.of("k", "j"),
        assertEveryMode(
            "MATCH (a:Organisation) WITH a AS k, a AS j RETURN k, j ORDER BY j.name, k.name",
            columns(organisations, 0, 0)));
    assertEquals(
        List.of("x", "y"),
        assertEveryMode(
            "MATCH (a:Organisation) RETURN a AS x, a AS y ORDER BY x.name",
            columns(organisations, 0, 0)));
    assertEveryMode(
        "MATCH (a:Organisation) WITH a AS k, a AS j WHERE k = j RETURN count(k)",
        List.of(List.of(Long.toString(organisations.size()))));
  }

  /**
   * Items with one unique name are one value computed once: a repeated node, relationship, computed
   * value, grouping key or aggregate is read by each of its items.
   */
  @Test
  void repeatedItemsShareOneValue() {
    long persons = scalar("MATCH (p:Person) RETURN count(*)");
    String count = Long.toString(persons);
    assertEquals(
        List.of("COUNT(p.ID)", "COUNT(p.ID)", "COUNT_STAR()", "c"),
        assertEveryMode(
            "MATCH (p:Person) RETURN count(p.ID), count(p.ID), count(*), count(*) AS c",
            List.of(List.of(count, count, count, count))));
    List<List<String>> genders =
        reference("MATCH (p:Person) RETURN p.gender, count(*) ORDER BY p.gender");
    assertEquals(
        List.of("a", "b", "COUNT_STAR()", "n"),
        assertEveryMode(
            "MATCH (p:Person) RETURN p.gender AS a, p.gender AS b, count(*), count(*) AS n"
                + " ORDER BY a",
            columns(genders, 0, 0, 1, 1)));
    assertEveryMode(
        "MATCH (p:Person) RETURN DISTINCT p.gender AS a, p.gender AS b ORDER BY a",
        columns(genders, 0, 0));
    List<List<String>> plusOne = reference("MATCH (p:Person) RETURN p.ID + 1 ORDER BY p.ID");
    assertEveryMode(
        "MATCH (p:Person) RETURN p.ID + 1 AS x, p.ID + 1 AS y ORDER BY x", columns(plusOne, 0, 0));
    List<List<String>> works =
        reference("MATCH (a:Organisation)<-[e:workAt]-(p:Person) RETURN e ORDER BY p.ID, a.name");
    assertEveryMode(
        "MATCH (a:Organisation)<-[e:workAt]-(p:Person) RETURN e AS x, e AS y"
            + " ORDER BY p.ID, a.name",
        columns(works, 0, 0));
  }

  @Test
  void aSimplificationKeepsTheAggregate() {
    assertEquals(
        List.of("v", "w"),
        assertEveryMode(
            "MATCH (p:Person) RETURN CASE WHEN true THEN 0 ELSE count(*) END AS v,"
                + " CASE WHEN false THEN count(*) ELSE 1 END AS w",
            List.of(List.of("0", "1"))));
    assertEveryMode(
        "MATCH (p:Person) RETURN false AND count(*) > 0 AS a, true OR count(*) > 0 AS b",
        List.of(List.of("false", "true")));
    assertEveryMode(
        "MATCH (p:Person) WITH CASE WHEN true THEN 0 ELSE count(*) END AS v RETURN v",
        List.of(List.of("0")));
    // An aggregate over no input still returns its one row.
    assertEveryMode(
        "MATCH (p:Person) WHERE p.ID < 0 RETURN CASE WHEN true THEN 0 ELSE count(*) END AS v",
        List.of(List.of("0")));
    // Grouped: one row per key, not per input.
    assertEveryMode(
        "MATCH (p:Person) RETURN p.ID % 2 AS g, CASE WHEN true THEN 1 ELSE count(*) END AS v"
            + " ORDER BY g",
        List.of(List.of("0", "1"), List.of("1", "1")));
    // A kept operand that still decides the value: count(*) is the person count.
    long persons = scalar("MATCH (p:Person) RETURN count(*)");
    assertEveryMode(
        "MATCH (p:Person) RETURN true AND count(*) > 0 AS a, CASE WHEN true THEN count(*) ELSE 0"
            + " END AS c",
        List.of(List.of("true", Long.toString(persons))));
  }
}
