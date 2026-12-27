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
 * The numeric scalar functions and the bitwise operators end to end: over column values (run time,
 * interpreted and with eager code generation) and over constants (folded by the binder), with the
 * same values either way, null in null out, and a deterministic failure where native wraps.
 */
class NumericFunctionsQueryTest {

  @TempDir Path directory;

  /** Person {@code i} has id {@code i}, and {@code n} = {@code i} except null for even ids. */
  private static InMemoryTables people() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("n", LogicalTypeId.INT64),
                property("x", LogicalTypeId.DOUBLE));
    Object[] ids = new Object[50];
    Object[] values = new Object[50];
    Object[] doubles = new Object[50];
    for (int i = 0; i < 50; i++) {
      ids[i] = (long) i;
      values[i] = i % 2 == 0 ? null : (long) i;
      doubles[i] = i / 2.0;
    }
    return InMemoryTables.builder(catalog)
        .column("Person", "id", ids)
        .column("Person", "n", values)
        .column("Person", "x", doubles)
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
              } else if (type == LogicalTypeId.DOUBLE || type == LogicalTypeId.FLOAT) {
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

  @Test
  void numericFunctionsAgreeOverColumnsAndConstants() {
    for (CodegenOptions.Mode mode :
        new CodegenOptions.Mode[] {CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER}) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        // Rounding: x = id / 2; ROUND halves away from zero, FLOOR and CEIL keep DOUBLE.
        assertEquals(
            List.of("3|3|-1|1.0|2.0|2.0|-2.0", "4|4|0|2.0|2.0|2.0|-2.0"),
            rows(
                connection,
                "MATCH (p:Person) WHERE p.id IN [3, 4] RETURN p.id, abs(-p.id), sign(p.id - 4),"
                    + " floor(p.x), ceil(p.x), round(p.x, 0), round(-p.x, 0)"),
            mode.name());
        assertEquals(
            List.of("3|3|-1|1.0|2.0|2.0|-2.0"),
            rows(
                connection,
                "MATCH (p:Person {id: 3}) RETURN p.id, abs(-3), sign(-1), floor(1.5), ceil(1.5),"
                    + " round(1.5, 0), round(-1.5, 0)"),
            mode.name());
        // Transcendental functions over exact cases; LOG2 is exact for powers of two.
        assertEquals(
            List.of("2.0|2.0|0.0|2.0|3.0|0.0|1.0"),
            rows(
                connection,
                "MATCH (p:Person {id: 4}) RETURN sqrt(p.id), log2(p.id), ln(p.id - 3),"
                    + " cbrt(p.id * 2), log10(p.id * 250), sin(p.id - 4), cos(p.id - 4)"),
            mode.name());
        assertEquals(
            List.of("2.0|2.0|0.0|2.0|3.0|0.0|1.0"),
            rows(
                connection,
                "MATCH (p:Person {id: 4}) RETURN sqrt(4), log2(4), ln(1), cbrt(8), log10(1000),"
                    + " sin(0), cos(0)"),
            mode.name());
        // Native's operation order: x * 180 / pi and x * pi / 180.
        double degrees = Math.PI * 4 / 4 * 180.0 / Math.PI;
        double radians = 180.0 * 4 / 4 * Math.PI / 180.0;
        assertEquals(
            List.of(Math.PI + "|" + degrees + "|" + radians),
            rows(
                connection,
                "MATCH (p:Person {id: 4}) RETURN pi(), degrees(pi() * p.id / 4),"
                    + " radians(180.0 * p.id / 4)"),
            mode.name());
        // Bitwise operators and functions over INT64.
        assertEquals(
            List.of("4|13|20|2|4|120|1"),
            rows(
                connection,
                "MATCH (p:Person {id: 5}) RETURN p.id & 6, p.id | 8, p.id << 2, p.id >> 1,"
                    + " bitwise_xor(p.id, 1), factorial(p.id), factorial(p.id - 7)"),
            mode.name());
        assertEquals(
            List.of("4|13|20|2|4|120|1"),
            rows(
                connection,
                "MATCH (p:Person {id: 5}) RETURN 5 & 6, 5 | 8, 5 << 2, 5 >> 1, bitwise_xor(5, 1),"
                    + " factorial(5), factorial(-2)"),
            mode.name());
        // Null in, null out.
        assertEquals(
            List.of("3|3|1|1.0", "4|null|null|null"),
            rows(
                connection,
                "MATCH (p:Person) WHERE p.id IN [3, 4] RETURN p.id, abs(p.n), p.n & 1,"
                    + " sqrt(p.n * p.n / 9)"),
            mode.name());
        // XOR is true when exactly one side is.
        assertEquals(
            List.of("1", "2"),
            rows(
                connection,
                "MATCH (p:Person) WHERE p.id < 4 AND (p.id > 1 XOR p.id % 2 = 1) RETURN p.id"),
            mode.name());
        // Native wraps a factorial above 20; it fails here.
        RuntimeException failure =
            assertThrows(
                RuntimeException.class,
                () -> rows(connection, "MATCH (p:Person {id: 21}) RETURN factorial(p.id)"));
        assertTrue(
            failure.getMessage().contains("FACTORIAL of 21 is out of the INT64 range."),
            failure.getMessage());
      }
    }
  }
}
