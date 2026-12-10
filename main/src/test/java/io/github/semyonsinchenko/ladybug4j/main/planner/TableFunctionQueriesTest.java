package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 157: in-query {@code CALL} of the catalog table functions, over the native-decoded
 * benchmark catalog ({@code bench-schema-only-db}) with empty tables. The expected rows were
 * captured from the released {@code liblbug} {@code v0.22.1} on the same schema ({@code
 * tools/generate-binder-fixtures.py}'s oracle; the binder corpus entries {@code call-*} pin the
 * columns and errors). Native lists rows in hash-map order; these rows are in catalog ID order, so
 * the comparisons sort or order explicitly (design D3).
 */
@Timeout(120)
class TableFunctionQueriesTest {

  private static List<String> run(InMemoryStorage storage, String query, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    List<String> rows = new ArrayList<>();
    for (List<Object> row :
        InMemoryQueries.execute(storage, plan, ExecutionOptions.withThreads(threads))) {
      rows.add(row.toString());
    }
    return rows;
  }

  private static List<String> run(String query) {
    InMemoryStorage storage =
        InMemoryStorage.of(InMemoryTables.builder(NativeFixtures.benchmarkSnapshot()).build());
    List<String> one = run(storage, query, 1);
    assertEquals(one, run(storage, query, 3), "3 workers: " + query);
    return one;
  }

  private static List<String> sorted(List<String> rows) {
    List<String> copy = new ArrayList<>(rows);
    copy.sort(null);
    return copy;
  }

  @Test
  void tableInfoMatchesNative() {
    assertEquals(
        List.of(
            "[0, ID, INT64, NULL, true]",
            "[1, firstName, STRING, NULL, false]",
            "[2, lastName, STRING, NULL, false]",
            "[3, gender, STRING, NULL, false]",
            "[4, birthday, DATE, NULL, false]",
            "[5, creationDate, TIMESTAMP, NULL, false]",
            "[6, locationIP, STRING, NULL, false]",
            "[7, browserUsed, STRING, NULL, false]"),
        run("CALL table_info('Person') RETURN *"));
    assertEquals(
        List.of(
            "[0, ID, INT64, NULL, true]",
            "[1, creationDate, TIMESTAMP, NULL, false]",
            "[2, locationIP, STRING, NULL, false]",
            "[3, browserUsed, STRING, NULL, false]",
            "[4, content, STRING, NULL, false]",
            "[5, length, INT64, NULL, false]"),
        run("CALL table_info('comment') RETURN *"));
    assertEquals(
        List.of("[1, creationDate, TIMESTAMP, NULL, both]"),
        run("CALL table_info('knows') RETURN *"));
    assertEquals(
        List.of("[Person, Person, ID, ID]"), run("CALL show_connection('knows') RETURN *"));
  }

  @Test
  void showTablesListsEveryTable() {
    assertEquals(List.of("[31]"), run("CALL show_tables() RETURN count(*)"));
    assertEquals(
        List.of(
            "[0, Comment, NODE, main(graph), ]",
            "[1, Forum, NODE, main(graph), ]",
            "[2, Organisation, NODE, main(graph), ]"),
        run("CALL show_tables() RETURN * ORDER BY id LIMIT 3"));
    assertEquals(
        sorted(
            List.of(
                "[Person]",
                "[Place]",
                "[Tag]",
                "[Tagclass]",
                "[Comment]",
                "[Forum]",
                "[Organisation]",
                "[Post]")),
        sorted(run("CALL show_tables() WHERE type = 'NODE' RETURN name")));
    assertEquals(
        List.of("[Comment, NODE]", "[Forum, NODE]"),
        run(
            "CALL show_tables() YIELD id AS i, name AS n, type AS t, `database name` AS d,"
                + " comment AS c RETURN n, t ORDER BY n LIMIT 2"));
  }

  @Test
  void fixedAndEmptyFunctions() {
    assertEquals(List.of("[0.22.1]"), run("CALL db_version() RETURN *"));
    assertEquals(List.of("[49]"), run("CALL storage_version() RETURN *"));
    List<String> extensions = run("CALL show_official_extensions() RETURN name");
    assertEquals(15, extensions.size());
    assertEquals("[ADBC]", extensions.getFirst());
    assertEquals("[VECTOR]", extensions.getLast());
    assertEquals(
        sorted(
            List.of(
                "[Comment, _PK, HASH, [ID], true, ]",
                "[Forum, _PK, HASH, [ID], true, ]",
                "[Organisation, _PK, HASH, [ID], true, ]",
                "[Person, _PK, HASH, [ID], true, ]",
                "[Place, _PK, HASH, [ID], true, ]",
                "[Post, _PK, HASH, [ID], true, ]",
                "[Tag, _PK, HASH, [ID], true, ]",
                "[Tagclass, _PK, HASH, [ID], true, ]")),
        sorted(run("CALL show_indexes() RETURN *")));
    for (String function :
        List.of(
            "show_sequences",
            "show_macros",
            "show_attached_databases",
            "show_warnings",
            "show_loaded_extensions",
            "show_projected_graphs")) {
      assertEquals(List.of(), run("CALL " + function + "() RETURN *"), function);
    }
  }

  /** A clause after others joins them by a cross product, as native plans it. */
  @Test
  void callAfterOtherClauses() {
    assertEquals(List.of("[0]"), run("MATCH (p:Person) CALL show_tables() RETURN count(*)"));
    assertEquals(
        List.of("[1, 0.22.1]", "[2, 0.22.1]"),
        sorted(run("UNWIND [1, 2] AS x CALL db_version() RETURN x, version")));
    assertEquals(
        List.of("[ID]"),
        run("CALL table_info('Person') WITH name AS n, `primary key` AS k WHERE k RETURN n"));
  }

  /** More rows than one chunk holds arrive in several batches. */
  @Test
  void manyRowsSpanSeveralBatches() {
    int count = 5000;
    TestCatalog.Property[] properties = new TestCatalog.Property[count];
    properties[0] = property("id", LogicalTypeId.INT64);
    for (int i = 1; i < count; i++) {
      properties[i] = property("p" + i, i % 2 == 0 ? LogicalTypeId.STRING : LogicalTypeId.DOUBLE);
    }
    InMemoryStorage storage =
        InMemoryStorage.of(
            InMemoryTables.builder(new TestCatalog().node("Wide", "id", properties)).build());
    List<String> rows = run(storage, "CALL table_info('Wide') RETURN `property id`, name, type", 1);
    assertEquals(count, rows.size());
    assertEquals("[0, id, INT64]", rows.getFirst());
    assertEquals("[4999, p4999, DOUBLE]", rows.getLast());
    assertTrue(rows.contains("[2048, p2048, STRING]"));
    assertEquals(
        List.of("[" + count + "]"), run(storage, "CALL table_info('Wide') RETURN count(*)", 3));
  }
}
