package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A collected node whose list is read only by {@code UNWIND}, by {@code IN} or by a carrying {@code
 * WITH} carries only the properties the query reads, and a non-final {@code WITH} leaves out
 * carried properties nothing after it reads: the scans read fewer columns and the rows are those of
 * the full values.
 */
@Timeout(300)
class CollectedNodeNarrowingQueryTest {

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
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING),
                property("age", LogicalTypeId.INT64))
            .node("Post", "id", property("id", LogicalTypeId.INT64))
            .rel("KNOWS", "Person", "Person")
            .rel("HAS_CREATOR", "Post", "Person")
            .build();
    return InMemoryTables.builder(catalog)
        .column("Person", "id", 1L, 2L, 3L, 4L)
        .column("Person", "name", "ann", "bob", "cid", "dan")
        .column("Person", "age", 30L, 40L, 50L, 60L)
        .column("Post", "id", 10L, 11L, 12L)
        // ann knows bob and cid; bob knows dan.
        .edge("KNOWS", 0, 1)
        .edge("KNOWS", 0, 2)
        .edge("KNOWS", 1, 3)
        // 10 by bob, 11 by cid, 12 by dan.
        .edge("HAS_CREATOR", 0, 1)
        .edge("HAS_CREATOR", 1, 2)
        .edge("HAS_CREATOR", 2, 3)
        .build();
  }

  private static List<List<Object>> rows(String cypher, CodegenOptions.Mode mode, int threads) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    STORAGE,
                    InMemoryStatistics.of(STORAGE),
                    cypher,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
                .rows());
    rows.sort(Comparator.comparing(r -> String.valueOf(r)));
    return rows;
  }

  private static void check(String cypher, List<List<Object>> expected) {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(expected, rows(cypher, mode, threads), cypher + " " + mode + " x" + threads);
      }
    }
  }

  /** The property names every scan of {@code alias} reads. */
  private static Set<String> scanned(String cypher, String alias) {
    Set<String> names = new TreeSet<>();
    collect(InMemoryQueries.plan(STORAGE, cypher).root(), alias, names);
    return names;
  }

  private static void collect(LogicalOperator operator, String alias, Set<String> out) {
    if (operator instanceof ScanNodeTable scan && scan.node().variableName().equals(alias)) {
      scan.properties().forEach(property -> out.add(property.propertyName()));
    }
    for (LogicalOperator child : operator.children()) {
      collect(child, alias, out);
    }
  }

  @Test
  void anUnwoundListCarriesOnlyTheReadProperties() {
    String cypher =
        "MATCH (a:Person {id: 1})-[:KNOWS]->(f:Person) WITH a.id AS k, collect(DISTINCT f) AS fs"
            + " UNWIND fs AS g MATCH (g)<-[:HAS_CREATOR]-(p:Post) RETURN k, g.name, p.id";
    assertEquals(Set.of("name"), scanned(cypher, "f"), cypher);
    check(cypher, List.of(List.of(1L, "bob", 10L), List.of(1L, "cid", 11L)));
  }

  @Test
  void aMembershipTestCarriesNoProperty() {
    String cypher =
        "MATCH (a:Person {id: 1})-[:KNOWS]->(f:Person) WITH DISTINCT f"
            + " MATCH (f)<-[:HAS_CREATOR]-(p:Post) WITH p, collect(f) AS fs"
            + " MATCH (p)-[:HAS_CREATOR]->(c:Person) WHERE c IN fs RETURN p.id, c.name";
    assertEquals(Set.of(), scanned(cypher, "f"), cypher);
    check(cypher, List.of(List.of(10L, "bob"), List.of(11L, "cid")));
  }

  @Test
  void aReturnedOrMeasuredListKeepsEveryProperty() {
    String returned =
        "MATCH (a:Person {id: 2})-[:KNOWS]->(f:Person) WITH collect(f) AS fs"
            + " UNWIND fs AS g RETURN g.name, g.age";
    assertEquals(Set.of("age", "name"), scanned(returned, "f"), returned);
    check(returned, List.of(List.of("dan", 60L)));
    String sized =
        "MATCH (a:Person)-[:KNOWS]->(f:Person) WITH a, collect(f) AS fs"
            + " RETURN a.name, size(fs)";
    assertEquals(Set.of("age", "id", "name"), scanned(sized, "f"), sized);
    check(sized, List.of(List.of("ann", 2L), List.of("bob", 1L)));
    String whole =
        "MATCH (a:Person {id: 2})-[:KNOWS]->(f:Person) WITH collect(f) AS fs"
            + " UNWIND fs AS g RETURN g";
    assertEquals(Set.of("age", "id", "name"), scanned(whole, "f"), whole);
  }

  @Test
  void aCarriedNodeKeepsOnlyItsLaterReads() {
    String unread =
        "MATCH (f:Person) WHERE f.age > 35 WITH DISTINCT f"
            + " MATCH (f)<-[:HAS_CREATOR]-(p:Post) RETURN p.id";
    assertEquals(Set.of("age"), scanned(unread, "f"), unread);
    check(unread, List.of(List.of(10L), List.of(11L), List.of(12L)));
    String read =
        "MATCH (f:Person) WHERE f.age > 35 WITH DISTINCT f"
            + " MATCH (f)<-[:HAS_CREATOR]-(p:Post) RETURN p.id, f.name";
    assertEquals(Set.of("age", "name"), scanned(read, "f"), read);
    check(read, List.of(List.of(10L, "bob"), List.of(11L, "cid"), List.of(12L, "dan")));
    String ordered =
        "MATCH (f:Person) WITH f ORDER BY f.name DESC LIMIT 2"
            + " MATCH (f)<-[:HAS_CREATOR]-(p:Post) RETURN p.id";
    check(ordered, List.of(List.of(11L), List.of(12L)));
  }
}
