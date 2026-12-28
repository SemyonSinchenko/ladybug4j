package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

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
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code size(s) = 0}, {@code size(s) <> 0} and {@code size(s) > 0} over strings bind as
 * comparisons with the empty string and keep {@code size}'s values: null for a null string, true or
 * false otherwise, multi-byte characters included, and the column keeps its {@code SIZE} name.
 */
class EmptyStringSizeQueryTest {

  @TempDir Path directory;

  private static final int PEOPLE = 200;

  /** {@code s}: null when {@code i % 7 == 0}, empty when {@code i % 5 == 0}, else non-empty. */
  private static String s(int i) {
    if (i % 7 == 0) {
      return null;
    }
    return i % 5 == 0 ? "" : (i % 3 == 0 ? "\u00e9" : "s" + i % 13);
  }

  private static InMemoryTables people() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING));
    Object[] ids = new Object[PEOPLE];
    Object[] strings = new Object[PEOPLE];
    for (int i = 0; i < PEOPLE; i++) {
      ids[i] = (long) i;
      strings[i] = s(i);
    }
    return InMemoryTables.builder(catalog)
        .column("Person", "id", ids)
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
    return Database.open(directory.resolve("empty-" + mode), options);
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
              if (batch.isNull(row, column)) {
                line.append("null");
              } else if (batch.columnType(column) == LogicalTypeId.BOOL) {
                line.append(batch.getBoolean(row, column));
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

  /** The rows of {@code RETURN test, count(*)} the definition gives. */
  private static List<String> expected(IntFunction<Boolean> test) {
    Map<String, Long> counts = new TreeMap<>();
    for (int i = 0; i < PEOPLE; i++) {
      Boolean value = test.apply(i);
      counts.merge(value == null ? "null" : value.toString(), 1L, Long::sum);
    }
    List<String> rows = new ArrayList<>();
    counts.forEach((value, count) -> rows.add(value + "|" + count));
    rows.sort(null);
    return rows;
  }

  @Test
  void sizeComparedWithZeroKeepsSizeValues() {
    IntFunction<Boolean> empty = i -> s(i) == null ? null : s(i).isEmpty();
    IntFunction<Boolean> nonEmpty = i -> s(i) == null ? null : !s(i).isEmpty();
    for (CodegenOptions.Mode mode :
        new CodegenOptions.Mode[] {CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER}) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        for (String test : List.of("size(p.s) = 0", "0 = size(p.s)")) {
          assertEquals(
              expected(empty),
              rows(connection, "MATCH (p:Person) RETURN " + test + ", count(*)"),
              test + " in " + mode);
        }
        for (String test : List.of("size(p.s) <> 0", "size(p.s) > 0", "0 < size(p.s)")) {
          assertEquals(
              expected(nonEmpty),
              rows(connection, "MATCH (p:Person) RETURN " + test + ", count(*)"),
              test + " in " + mode);
        }
        long empties = 0;
        for (int i = 0; i < PEOPLE; i++) {
          empties += "".equals(s(i)) ? 1 : 0;
        }
        assertEquals(
            List.of(String.valueOf(empties)),
            rows(connection, "MATCH (p:Person) WHERE size(p.s) = 0 RETURN count(*)"),
            mode.name());
        try (QueryResult result = connection.query("MATCH (p:Person) RETURN size(p.s) = 0")) {
          assertEquals("EQUALS(SIZE(p.s),0)", result.columnName(0), mode.name());
        }
      }
    }
  }
}
