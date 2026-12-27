package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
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
 * Undirected relationship values and path values: the extend writes each edge's direction (native
 * {@code DirectionInfo::needFlip}) and the value swaps {@code _SRC}/{@code _DST} where the edge is
 * stored against the pattern; a recursive pattern orients each hop from the relationship's stored
 * source. Expected rows are native {@code v0.22.1}'s over the same graph, in the interpreted and
 * the eager generated backends.
 *
 * <p>Graph: Person 0..5 (internal offsets 0..5) named f..a, City 100 and 101, Tag 200. Person
 * {@code i} lives in city {@code i % 2}, likes the tag when {@code i} is even, and knows {@code i +
 * 1} for {@code i < 5} since {@code 2000 + (7i mod 5)}. Table IDs: Person 0, City 1, Tag 2.
 */
class UndirectedValueQueryTest {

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

  private Database open(CodegenOptions.Mode mode) {
    InMemoryStorageProvider provider = new InMemoryStorageProvider("memory", graph(), true);
    DatabaseOptions options =
        TestDatabases.options(2, 1L << 30, Duration.ofSeconds(5))
            .withCodegen(
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
            .withStorageProviders(StorageProviders.builtIn().with(provider).select("memory"));
    return Database.open(directory.resolve("none-" + mode), options);
  }

  /** The rows as {@code a|b|...}, internal IDs as {@code table:offset}, sorted. */
  private static List<String> rows(Connection connection, String query) {
    List<String> rows = new ArrayList<>();
    try (QueryResult result = connection.query(query)) {
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          for (int row = 0; row < batch.rowCount(); row++) {
            StringBuilder line = new StringBuilder();
            for (int column = 0; column < batch.columnCount(); column++) {
              line.append(column == 0 ? "" : "|");
              if (batch.isNull(row, column)) {
                line.append("null");
                continue;
              }
              switch (batch.columnType(column)) {
                case INTERNAL_ID -> {
                  InternalId id = batch.getInternalId(row, column);
                  line.append(id.tableId()).append(':').append(id.offset());
                }
                case BOOL -> line.append(batch.getBoolean(row, column));
                case STRING -> line.append(batch.getString(row, column));
                default -> line.append(batch.getLong(row, column));
              }
            }
            rows.add(line.toString());
          }
        }
      }
    }
    rows.sort(null);
    return rows;
  }

  private static final CodegenOptions.Mode[] MODES = {
    CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER
  };

  @Test
  void relationshipValuesOfUndirectedPatterns() {
    for (CodegenOptions.Mode mode : MODES) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        assertEquals(
            List.of("1|false|2002", "3|false|2004"),
            rows(
                connection,
                "MATCH (a:Person {id: 2})-[r:KNOWS]-(b:Person) RETURN b.id, r IS NULL, r.since"),
            mode.name());
        assertEquals(
            List.of("true"),
            rows(
                connection,
                "MATCH (a:Person {id: 0}) OPTIONAL MATCH (a)-[r:KNOWS]-(b:Person {id: 3})"
                    + " RETURN r IS NULL"),
            mode.name());
        assertEquals(
            List.of("0|false", "2|false"),
            rows(
                connection,
                "MATCH (a:Person {id: 1}) OPTIONAL MATCH (a)-[r:KNOWS]-(b:Person)"
                    + " RETURN b.id, r IS NULL"),
            mode.name());
        // Carried through WITH, with and without grouping.
        assertEquals(
            List.of("1|101|false|2002", "3|101|false|2004"),
            rows(
                connection,
                "MATCH (a:Person {id: 2})-[r:KNOWS]-(b:Person) WITH r, b"
                    + " MATCH (b)-[:LIVES_IN]->(c:City) RETURN b.id, c.id, r IS NULL, r.since"),
            mode.name());
        assertEquals(
            List.of("1|1|2002", "3|1|2004"),
            rows(
                connection,
                "MATCH (a:Person {id: 2})-[r:KNOWS]-(b:Person) WITH r, b, count(*) AS n"
                    + " RETURN b.id, n, r.since"),
            mode.name());
        assertEquals(
            List.of("10"),
            rows(
                connection,
                "MATCH (a:Person)-[r:KNOWS]-(b:Person) WHERE r IS NOT NULL RETURN count(*)"),
            mode.name());
      }
    }
  }

  @Test
  void pathValuesKeepTheStoredEndpoints() {
    for (CodegenOptions.Mode mode : MODES) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        String endpoints = " properties(rels(p), '_SRC')[1], properties(rels(p), '_DST')[1]";
        // Either endpoint bound: the edge 1->2 is read backward from 2, 2->3 forward.
        assertEquals(
            List.of("1|0:1|0:2|2002", "3|0:2|0:3|2004"),
            rows(
                connection,
                "MATCH p = (a:Person {id: 2})-[r:KNOWS]-(b:Person) RETURN b.id,"
                    + endpoints
                    + ", properties(rels(p), 'since')[1]"),
            mode.name());
        assertEquals(
            List.of("1|0:1|0:2", "3|0:2|0:3"),
            rows(
                connection,
                "MATCH p = (b:Person)-[r:KNOWS]-(a:Person {id: 2}) RETURN b.id," + endpoints),
            mode.name());
        // Several relationship tables, one scan per table and direction.
        assertEquals(
            List.of(
                "100|0:2|1:0|LIVES_IN", "1|0:1|0:2|KNOWS", "200|0:2|2:0|LIKES", "3|0:2|0:3|KNOWS"),
            rows(
                connection,
                "MATCH p = (a:Person {id: 2})-[r]-(b) RETURN b.id," + endpoints + ", label(r)"),
            mode.name());
      }
    }
  }

  @Test
  void recursivePathValuesOrientEachHop() {
    for (CodegenOptions.Mode mode : MODES) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        assertEquals(
            List.of(
                "0|2|0:1|0:2|0:0|0:1|2000",
                "1|1|0:1|0:2|0:1|0:2|2002",
                "2|2|0:1|0:2|0:1|0:2|2002",
                "2|2|0:2|0:3|0:2|0:3|2004",
                "3|1|0:2|0:3|0:2|0:3|2004",
                "4|2|0:2|0:3|0:3|0:4|2001"),
            rows(
                connection,
                "MATCH p = (a:Person {id: 2})-[r:KNOWS*1..2]-(b:Person) RETURN b.id, length(r),"
                    + " properties(rels(p), '_SRC')[1], properties(rels(p), '_DST')[1],"
                    + " properties(rels(p), '_SRC')[length(r)],"
                    + " properties(rels(p), '_DST')[length(r)],"
                    + " properties(rels(p), 'since')[length(r)]"),
            mode.name());
        // SNB Interactive ic13's shape: a shortest undirected path's null test and length.
        assertEquals(
            List.of("3|0:4|0:5|0:2|0:3"),
            rows(
                connection,
                "MATCH (a:Person {id: 5})-[r:KNOWS* SHORTEST 1..3]-(b:Person {id: 2})"
                    + " RETURN CASE r IS NULL WHEN true THEN -1 ELSE length(r) END,"
                    + " properties(rels(r), '_SRC')[1], properties(rels(r), '_DST')[1],"
                    + " properties(rels(r), '_SRC')[3], properties(rels(r), '_DST')[3]"),
            mode.name());
        // Several relationship tables and no relationship property; the one shortest path.
        assertEquals(
            List.of("200|2|0:4|0:5|0:4|2:0"),
            rows(
                connection,
                "MATCH (a:Person {id: 5})-[r* SHORTEST 1..3]-(b:Tag) RETURN b.id, length(r),"
                    + " properties(rels(r), '_SRC')[1], properties(rels(r), '_DST')[1],"
                    + " properties(rels(r), '_SRC')[length(r)],"
                    + " properties(rels(r), '_DST')[length(r)]"),
            mode.name());
      }
    }
  }
}
