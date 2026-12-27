package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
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
 * Native's {@code +} over strings and over lists end to end, interpreted and with eager code
 * generation: the {@code CONCAT} and {@code LIST_CONCAT} kernels under native's column name {@code
 * +(a,b)}. A null operand gives null for both, where native's string {@code +} skips it.
 */
class ConcatenationOperatorQueryTest {

  @TempDir Path directory;

  /**
   * Person {@code i} (0..3) has first name {@code "f<i>"}, and last name {@code "l<i>"} or null for
   * odd ids.
   */
  private static InMemoryTables people() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("first", LogicalTypeId.STRING),
                property("last", LogicalTypeId.STRING));
    return InMemoryTables.builder(catalog)
        .column("Person", "id", 0L, 1L, 2L, 3L)
        .column("Person", "first", "f0", "f1", "f2", "f3")
        .column("Person", "last", "l0", null, "l2", null)
        .build();
  }

  private Database open(CodegenOptions.Mode mode) {
    InMemoryStorageProvider provider = new InMemoryStorageProvider("memory", people(), true);
    DatabaseOptions options =
        TestDatabases.options(2, 1L << 30, Duration.ofSeconds(5))
            .withCodegen(
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
            .withStorageProviders(StorageProviders.builtIn().with(provider).select("memory"));
    return Database.open(directory.resolve("none-" + mode), options);
  }

  private static List<String> rows(Connection connection, String query) {
    List<String> rows = new ArrayList<>();
    try (QueryResult result = connection.query(query)) {
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          for (int row = 0; row < batch.rowCount(); row++) {
            StringBuilder line = new StringBuilder();
            for (int column = 0; column < batch.columnCount(); column++) {
              line.append(column == 0 ? "" : "|");
              LogicalTypeId type = batch.columnType(column);
              if (batch.isNull(row, column)) {
                line.append("null");
              } else if (type == LogicalTypeId.STRING) {
                line.append(batch.getString(row, column));
              } else if (type == LogicalTypeId.BOOL) {
                line.append(batch.getBoolean(row, column));
              } else if (type == LogicalTypeId.DOUBLE) {
                line.append(batch.getDouble(row, column));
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
    return rows;
  }

  private static List<String> columns(Connection connection, String query) {
    List<String> names = new ArrayList<>();
    try (QueryResult result = connection.query(query)) {
      for (int column = 0; column < result.columnCount(); column++) {
        names.add(result.columnName(column));
      }
    }
    return names;
  }

  private static String firstColumn(Connection connection, String query) {
    try (QueryResult result = connection.query(query)) {
      return result.columnName(0);
    }
  }

  @Test
  void plusConcatenatesStringsAndLists() {
    for (CodegenOptions.Mode mode :
        new CodegenOptions.Mode[] {CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER}) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        assertEquals(
            List.of("0|l0, f0|f0!", "1|null|f1!", "2|l2, f2|f2!", "3|null|f3!"),
            rows(
                connection, "MATCH (p:Person) RETURN p.id, p.last + ', ' + p.first, p.first + '!'"),
            mode.name());
        assertEquals(List.of("ab"), rows(connection, "RETURN 'a' + 'b'"), mode.name());
        assertEquals(
            "+(+(p.last,, ),p.first)",
            firstColumn(connection, "MATCH (p:Person) RETURN p.last + ', ' + p.first"),
            mode.name());
        assertEquals(
            List.of("3|1"),
            rows(
                connection,
                "MATCH (p:Person) WHERE (p.first + 'x') STARTS WITH 'f' AND p.id < 3"
                    + " RETURN count(*), min(p.id) + 1"),
            mode.name());
        assertEquals(
            List.of("3|null|1"),
            rows(connection, "RETURN size([1, 2] + [3]), size([1] + NULL), size([] + [2])"),
            mode.name());
        assertEquals(
            "+(LIST_CREATION(1,2),LIST_CREATION(3))",
            firstColumn(connection, "RETURN [1, 2] + [3]"),
            mode.name());
        RuntimeException failure =
            assertThrows(RuntimeException.class, () -> rows(connection, "RETURN [1] + ['a']"));
        assertTrue(
            failure.getMessage().contains("Cannot bind LIST_CONCAT with parameter type"),
            failure.getMessage());
      }
    }
  }
}
