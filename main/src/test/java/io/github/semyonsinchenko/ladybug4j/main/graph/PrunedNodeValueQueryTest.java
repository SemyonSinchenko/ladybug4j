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
 * Values and properties of an unlabeled node or relationship that label pruning narrows: the
 * value's type keeps the tables it bound before pruning, as native's does, so a property only the
 * pruned tables store reads as null in the scan (native {@code INVALID_COLUMN_ID}). Expected rows
 * are native {@code v0.22.1}'s over the same graph.
 *
 * <p>Graph: Person 0..5 named f..a, City 100 and 101, Tag 200; only Person stores {@code name},
 * only KNOWS stores {@code since}. Person {@code i} lives in city {@code i % 2}, likes the tag when
 * {@code i} is even, and knows {@code i + 1} for {@code i < 5}.
 */
class PrunedNodeValueQueryTest {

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
  void valuesOfAPrunedNodeReadPropertiesItsTablesLackAsNull() {
    for (CodegenOptions.Mode mode : MODES) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        assertEquals(
            List.of("City|6", "Tag|3"),
            rows(
                connection,
                "MATCH p = (a:Person)-[:LIKES|:LIVES_IN]->(b)"
                    + " RETURN label(nodes(p)[2]), count(*)"),
            mode.name());
        assertEquals(
            List.of("false|9"),
            rows(
                connection,
                "MATCH p = (a:Person)-[:LIKES|:LIVES_IN]->(b)"
                    + " RETURN id(nodes(p)[2]) IS NULL, count(*)"),
            mode.name());
        assertEquals(
            List.of("100|d|null", "200|d|null"),
            rows(
                connection,
                "MATCH p = (a:Person {id: 2})-[:LIKES|:LIVES_IN]->(b) RETURN b.id,"
                    + " properties(nodes(p), 'name')[1], properties(nodes(p), 'name')[2]"),
            mode.name());
        assertEquals(
            List.of("200|null"),
            rows(connection, "MATCH (a:Person {id: 2})-[:LIKES]->(m) RETURN m.id, m.name"),
            mode.name());
        assertEquals(
            List.of("9"),
            rows(
                connection,
                "MATCH (a:Person)-[:LIKES|:LIVES_IN]->(m) WHERE m IS NOT NULL RETURN count(*)"),
            mode.name());
        // A relationship value keeps the relationship tables pruning removed too: KNOWS.since.
        assertEquals(
            List.of("LIVES_IN|false|null"),
            rows(
                connection,
                "MATCH p = (a:Person {id: 2})-[r]->(c:City)"
                    + " RETURN label(r), r IS NULL, properties(rels(p), 'since')[1]"),
            mode.name());
        assertEquals(
            List.of("6"),
            rows(connection, "MATCH (a:Person)-[r]->(c:City) WHERE r IS NOT NULL RETURN count(*)"),
            mode.name());
        // A grouped node value ordered by its property after the aggregation.
        assertEquals(
            List.of("100|3", "101|3", "200|3"),
            rows(
                connection,
                "MATCH (a:Person)-[:LIVES_IN|:LIKES]->(m) WITH m, count(*) AS c"
                    + " ORDER BY c DESC, m.id DESC LIMIT 10 RETURN m.id, c"),
            mode.name());
      }
    }
  }
}
