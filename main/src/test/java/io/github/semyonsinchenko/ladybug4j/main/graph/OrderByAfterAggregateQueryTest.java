package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.StorageProviders;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.testplugins.InMemoryStorageProvider;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A property of a node or relationship that an aggregating or {@code DISTINCT} projection keeps,
 * read in that projection's {@code ORDER BY}: native binds it as {@code STRUCT_EXTRACT} over the
 * projected value. Expected rows and errors are native {@code v0.22.1}'s over the same graph.
 *
 * <p>Graph: Person 0..5 named f..a, City 100 and 101, Tag 200. Person {@code i} lives in city
 * {@code i % 2}, likes the tag when {@code i} is even, and knows {@code i + 1} for {@code i < 5}
 * since {@code 2000 + (7i mod 5)}.
 */
class OrderByAfterAggregateQueryTest {

  @TempDir Path directory;

  private static InMemoryTables graph() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .node("City", "id", property("id", LogicalTypeId.INT64))
            .node("Tag", "id", property("id", LogicalTypeId.INT64))
            .rel("KNOWS", "Person", "Person", property("since", LogicalTypeId.INT64))
            .rel("LIVES_IN", "Person", "City")
            .rel("LIKES", "Person", "Tag");
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    builder.column("Person", "id", 0L, 1L, 2L, 3L, 4L, 5L);
    builder.column("Person", "name", "f", "e", "d", "c", "b", "a");
    builder.column("City", "id", 100L, 101L);
    builder.column("Tag", "id", 200L);
    for (int i = 0; i < 6; i++) {
      builder.edge("LIVES_IN", i, i % 2);
      if (i % 2 == 0) {
        builder.edge("LIKES", i, 0);
      }
      if (i < 5) {
        builder.edge("KNOWS", i, i + 1, 2000L + (i * 7) % 5);
      }
    }
    return builder.build();
  }

  private Database open() {
    InMemoryStorageProvider provider = new InMemoryStorageProvider("memory", graph(), true);
    DatabaseOptions options =
        TestDatabases.options(2, 1L << 30, Duration.ofSeconds(5))
            .withStorageProviders(StorageProviders.builtIn().with(provider).select("memory"));
    return Database.open(directory.resolve("none"), options);
  }

  /** The column names, then the rows as {@code a|b|...}, in result order. */
  private static List<String> run(Connection connection, String query) {
    List<String> names = new ArrayList<>();
    List<String> rows = new ArrayList<>();
    try (QueryResult result = connection.query(query)) {
      for (int column = 0; column < result.columnCount(); column++) {
        names.add(result.columnName(column));
      }
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          for (int row = 0; row < batch.rowCount(); row++) {
            StringBuilder line = new StringBuilder();
            for (int column = 0; column < batch.columnCount(); column++) {
              line.append(column == 0 ? "" : "|");
              if (batch.isNull(row, column)) {
                line.append("null");
              } else if (batch.columnType(column) == LogicalTypeId.STRING) {
                line.append(batch.getString(row, column));
              } else {
                line.append(batch.getLong(row, column));
              }
            }
            rows.add(line.toString());
          }
        }
      }
    }
    List<String> out = new ArrayList<>();
    out.add(String.join(",", names));
    out.addAll(rows);
    return out;
  }

  @Test
  void ordersByAPropertyOfAGroupedNode() {
    try (Database database = open();
        Connection connection = database.connect()) {
      assertEquals(
          List.of("m.id,c", "5|1", "4|1", "3|1"),
          run(
              connection,
              "MATCH (a:Person)-[:KNOWS]->(m:Person) WITH m, count(*) AS c"
                  + " ORDER BY c, m.id DESC LIMIT 3 RETURN m.id, c"));
      assertEquals(
          List.of("m.id", "1", "2"),
          run(
              connection,
              "MATCH (a:Person)-[:KNOWS]->(m:Person) WITH DISTINCT m"
                  + " ORDER BY m.name DESC LIMIT 2 RETURN m.id"));
      assertEquals(
          List.of("c,m.id", "1|1", "1|2", "1|3"),
          run(
              connection,
              "MATCH (a:Person)-[:KNOWS]->(m:Person) WITH count(*) AS c, m"
                  + " ORDER BY label(m), m.name DESC LIMIT 3 RETURN c, m.id"));
      assertEquals(
          List.of("a.id,c", "4|1", "3|1"),
          run(
              connection,
              "MATCH (a:Person)-[e:KNOWS]->(m:Person) WITH a, count(*) AS c"
                  + " ORDER BY a.name LIMIT 2 RETURN a.id, c"));
    }
  }

  @Test
  void ordersByAPropertyOfAGroupedRelationship() {
    try (Database database = open();
        Connection connection = database.connect()) {
      assertEquals(
          List.of("a.id,c", "2|1", "4|1", "1|1"),
          run(
              connection,
              "MATCH (a:Person)-[e:KNOWS]->(m:Person) WITH a, e, count(*) AS c"
                  + " ORDER BY e.since DESC, a.id DESC LIMIT 3 RETURN a.id, c"));
    }
  }

  @Test
  void failsLikeNative() {
    try (Database database = open();
        Connection connection = database.connect()) {
      String[][] cases = {
        {
          "MATCH (a:Person)-[:KNOWS]->(m:Person) RETURN count(*) AS c, m ORDER BY m.nope",
          "Binder exception: Invalid struct field name: nope."
        },
        {
          "MATCH (a:Person)-[e:KNOWS]->(m:Person) RETURN count(*) AS c, e ORDER BY e.nope",
          "Binder exception: Invalid struct field name: nope."
        },
        {
          "MATCH (a:Person)-[:KNOWS]->(m:Person) RETURN count(*) AS c, m ORDER BY m._ID",
          "Binder exception: Cannot order by STRUCT_EXTRACT(m,_ID)."
              + " Order by INTERNAL_ID is not supported."
        },
        {
          "MATCH (a:Person)-[:LIVES_IN|:LIKES]->(m) RETURN count(*) AS c, m.id ORDER BY m.nope",
          "Binder exception: Variable m is not in scope."
        },
      };
      for (String[] each : cases) {
        RuntimeException failure =
            assertThrows(RuntimeException.class, () -> run(connection, each[0]), each[0]);
        assertEquals(each[1], failure.getMessage(), each[0]);
      }
    }
  }
}
