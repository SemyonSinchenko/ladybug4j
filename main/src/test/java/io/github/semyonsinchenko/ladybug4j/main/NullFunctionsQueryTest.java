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
 * {@code COALESCE}, {@code IFNULL} and {@code NULLIF} end to end, interpreted and with eager code
 * generation: over column values and constants, with native's column names, the arguments' common
 * type, use in a predicate, and the short-circuit the CASE they bind to gives: an argument after a
 * non-null one is not evaluated at that row, so its errors do not surface there.
 */
class NullFunctionsQueryTest {

  @TempDir Path directory;

  /**
   * Person {@code i} (0..9) has id {@code i}; {@code n} = {@code i} except null for even ids;
   * {@code d} = 0 where {@code n} is set and 1 where it is null; {@code s} = {@code "s<i>"} except
   * null for ids divisible by 3.
   */
  private static InMemoryTables people() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("n", LogicalTypeId.INT64),
                property("d", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING));
    Object[] ids = new Object[10];
    Object[] values = new Object[10];
    Object[] divisors = new Object[10];
    Object[] strings = new Object[10];
    for (int i = 0; i < 10; i++) {
      ids[i] = (long) i;
      values[i] = i % 2 == 0 ? null : (long) i;
      divisors[i] = i % 2 == 0 ? 1L : 0L;
      strings[i] = i % 3 == 0 ? null : "s" + i;
    }
    return InMemoryTables.builder(catalog)
        .column("Person", "id", ids)
        .column("Person", "n", values)
        .column("Person", "d", divisors)
        .column("Person", "s", strings)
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

  @Test
  void coalesceIfNullAndNullIfAgreeOverColumnsAndConstants() {
    for (CodegenOptions.Mode mode :
        new CodegenOptions.Mode[] {CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER}) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        assertEquals(
            List.of(
                "0|-1|-1|0|null",
                "1|1|1|1|s1",
                "2|-1|-1|2|s2",
                "3|3|3|3|null",
                "4|-1|-1|4|s4",
                "5|5|5|null|s5"),
            rows(
                connection,
                "MATCH (p:Person) WHERE p.id < 6 RETURN p.id, coalesce(p.n, -1),"
                    + " ifnull(p.n, -1), nullif(p.id, 5), nullif(p.s, 's3')"),
            mode.name());
        // Three arguments: the first non-null one; all null gives null.
        assertEquals(
            List.of("0|7|none", "1|1|s1", "2|7|s2", "3|3|none", "6|7|none", "9|9|none"),
            rows(
                connection,
                "MATCH (p:Person) WHERE p.id IN [0, 1, 2, 3, 6, 9] RETURN p.id,"
                    + " coalesce(p.n, nullif(p.d, 1), 7), coalesce(p.s, nullif('a', 'a'), 'none')"),
            mode.name());
        assertEquals(
            List.of("0|null"),
            rows(connection, "MATCH (p:Person {id: 0}) RETURN p.id, coalesce(p.n, p.n + 1)"),
            mode.name());
        // In a predicate: the five rows whose n is null count as n = 4, plus n = 1 and 3.
        assertEquals(
            List.of("7"),
            rows(connection, "MATCH (p:Person) WHERE coalesce(p.n, 4) < 5 RETURN count(*)"),
            mode.name());
        // Null comparisons count as true: five even ids, then 3, 5, 7 and 9.
        assertEquals(
            List.of("9"),
            rows(connection, "MATCH (p:Person) WHERE coalesce(p.n > 2, true) RETURN count(*)"),
            mode.name());
        // Short-circuit: 10 / d divides by zero exactly where n is set, and is not evaluated
        // there.
        assertEquals(
            List.of("0|10", "1|1", "2|10", "3|3"),
            rows(
                connection, "MATCH (p:Person) WHERE p.id < 4 RETURN p.id, coalesce(p.n, 10 / p.d)"),
            mode.name());
        // Constants fold to the same values; the common type widens (INT64 and DOUBLE).
        assertEquals(
            List.of("3|1.0|x|1|null"),
            rows(
                connection,
                "RETURN coalesce(NULL, 3), coalesce(1, 2.5), ifnull(NULL, 'x'), nullif(1, 2),"
                    + " nullif(2, 2)"),
            mode.name());
        assertEquals(
            List.of(
                "COALESCE(,3)",
                "COALESCE(CAST(1, DOUBLE),2.500000)",
                "IFNULL(,x)",
                "CASE WHEN EQUALS(1,2) THEN  ELSE 1",
                "COALESCE(p.n,p.d)"),
            columns(
                connection,
                "MATCH (p:Person {id: 1}) RETURN coalesce(NULL, 3), coalesce(1, 2.5),"
                    + " ifnull(NULL, 'x'), nullif(1, 2), coalesce(p.n, p.d)"),
            mode.name());
        assertEquals(
            List.of("null|null"),
            rows(connection, "RETURN coalesce(NULL), coalesce(NULL, NULL)"),
            mode.name());
        // Native's binder errors.
        for (String[] failure :
            new String[][] {
              {"RETURN coalesce()", "COALESCE requires at least one argument"},
              {"RETURN ifnull(1, 2, 3)", "Function IFNULL did not receive correct arguments"},
              {"RETURN nullif(1)", "Function NULLIF did not receive correct arguments"},
              {"RETURN coalesce(1, 'a')", "Expression a has data type STRING but expected INT64"}
            }) {
          RuntimeException thrown =
              assertThrows(RuntimeException.class, () -> rows(connection, failure[0]));
          assertTrue(thrown.getMessage().contains(failure[1]), thrown.getMessage());
        }
      }
    }
  }
}
