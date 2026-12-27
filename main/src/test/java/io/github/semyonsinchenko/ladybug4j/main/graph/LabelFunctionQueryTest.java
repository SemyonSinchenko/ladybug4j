package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * The user functions {@code label()} and {@code labels()} (native's alias) end to end, as native's
 * {@code LabelFunction::rewriteFunc} binds them: a pattern of one table gives its name as a literal
 * (named by it); a pattern of several tables gives {@code LABEL(_ID, [labels by table ID])} over
 * the tables it bound before label pruning (named by that call); a null stays null; any other node
 * or relationship value reads its {@code _LABEL} field.
 *
 * <p>Graph: Person 0..5, City 100 and 101, Tag 200. Person {@code i} lives in city {@code i % 2},
 * likes the tag when {@code i} is even, and knows {@code i + 1} for {@code i < 5}.
 */
class LabelFunctionQueryTest {

  @TempDir Path directory;

  private static InMemoryTables graph() {
    TestCatalog catalog =
        new TestCatalog()
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .node("City", "id", property("id", LogicalTypeId.INT64))
            .node("Tag", "id", property("id", LogicalTypeId.INT64))
            .rel("KNOWS", "Person", "Person")
            .rel("LIVES_IN", "Person", "City")
            .rel("LIKES", "Person", "Tag");
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    builder.column("Person", "id", 0L, 1L, 2L, 3L, 4L, 5L);
    builder.column("City", "id", 100L, 101L);
    builder.column("Tag", "id", 200L);
    for (int i = 0; i < 6; i++) {
      builder.edge("LIVES_IN", i, i % 2);
      if (i % 2 == 0) {
        builder.edge("LIKES", i, 0);
      }
      if (i < 5) {
        builder.edge("KNOWS", i, i + 1);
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

  /** The column names, then the rows as {@code a|b|...}, sorted. */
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
    rows.sort(null);
    List<String> out = new ArrayList<>();
    out.add(String.join(",", names));
    out.addAll(rows);
    return out;
  }

  @Test
  void labelOfPatternsValuesAndNull() {
    try (Database database = open();
        Connection connection = database.connect()) {
      // One table: a literal, named by it; labels() is the same function.
      assertEquals(
          List.of("Person,Person", "Person|Person"),
          run(connection, "MATCH (p:Person {id: 0}) RETURN label(p), labels(p)"));
      // Unlabeled: the tables bound before pruning, in the column name too. (The relationship
      // column's name lists every relationship table by ID, which depends on the test catalog.)
      String unlabeled = "LABEL(m._ID,[Person,City,Tag])";
      List<String> labels =
          run(connection, "MATCH (a:Person {id: 0})-[e]->(m) RETURN label(e), label(m)");
      assertTrue(labels.getFirst().endsWith("," + unlabeled), labels.getFirst());
      assertEquals(
          List.of("KNOWS|Person", "LIKES|Tag", "LIVES_IN|City"), labels.subList(1, labels.size()));
      assertEquals(
          List.of(unlabeled, "Person"),
          run(connection, "MATCH (a:Person {id: 0})-[:KNOWS]->(m) RETURN labels(m)"));
      // In a predicate, after WITH, and grouped.
      assertEquals(
          List.of("COUNT_STAR()", "3"),
          run(connection, "MATCH (a:Person)-[]->(m) WHERE label(m) = 'Tag' RETURN count(*)"));
      assertEquals(
          List.of("l,COUNT_STAR()", "City|6", "Person|5", "Tag|3"),
          run(connection, "MATCH (a:Person)-[]->(m) WITH m RETURN label(m) AS l, count(*)"));
      // A node value that is not a pattern variable reads its _LABEL field.
      assertEquals(
          List.of("STRUCT_EXTRACT(LIST_EXTRACT(NODES(p),2),_LABEL)", "City", "City", "City"),
          run(
              connection,
              "MATCH p = (a:Person)-[:LIVES_IN]->(c:City {id: 100}) RETURN label(nodes(p)[2])"));
      assertEquals(List.of("", "null"), run(connection, "RETURN label(NULL)"));
      RuntimeException failure =
          assertThrows(RuntimeException.class, () -> run(connection, "RETURN label(1)"));
      assertTrue(
          failure
              .getMessage()
              .contains(
                  "Function LABEL did not receive correct arguments:\nActual:   (INT64)\n"
                      + "Expected: (NODE)\n          (REL)\n          (STRUCT)"),
          failure.getMessage());
    }
  }
}
