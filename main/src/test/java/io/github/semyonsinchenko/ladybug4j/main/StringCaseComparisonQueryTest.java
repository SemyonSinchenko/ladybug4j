package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A comparison of a {@code STRING} {@code CASE}, {@code COALESCE} or {@code NULLIF} with a literal
 * or a parameter binds as the {@code CASE} of the comparisons of its results: the values and nulls
 * equal the definition in every mode, the column keeps the comparison's name, and the region of a
 * filter over it compiles, where a string {@code CASE} result stays scalar.
 */
class StringCaseComparisonQueryTest {

  @TempDir Path directory;

  private static final int PEOPLE = 300;

  /** {@code a}: null when {@code i % 4 == 0}, else one of five strings. */
  private static String a(int i) {
    return i % 4 == 0 ? null : "v" + i % 5;
  }

  /** {@code b}: null when {@code i % 6 == 0}, else one of three strings. */
  private static String b(int i) {
    return i % 6 == 0 ? null : "w" + i % 3;
  }

  private static InMemoryTables people() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("a", LogicalTypeId.STRING),
                property("b", LogicalTypeId.STRING));
    Object[] ids = new Object[PEOPLE];
    Object[] as = new Object[PEOPLE];
    Object[] bs = new Object[PEOPLE];
    for (int i = 0; i < PEOPLE; i++) {
      ids[i] = (long) i;
      as[i] = a(i);
      bs[i] = b(i);
    }
    return InMemoryTables.builder(catalog)
        .column("Person", "id", ids)
        .column("Person", "a", as)
        .column("Person", "b", bs)
        .build();
  }

  private Database open(CodegenOptions.Mode mode) {
    InMemoryStorageProvider provider = new InMemoryStorageProvider("memory", people(), true);
    DatabaseOptions options =
        TestDatabases.options(2, 1L << 30, Duration.ofSeconds(5))
            .withCodegen(
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
            .withStorageProviders(StorageProviders.builtIn().with(provider).select("memory"));
    return Database.open(directory.resolve("case-" + mode), options);
  }

  private static List<String> rows(Connection connection, String query, QueryParameters params) {
    List<String> rows = new ArrayList<>();
    try (QueryResult result = connection.execute(connection.prepare(query, params), params)) {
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
  private static List<String> grouped(IntFunction<Boolean> test) {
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

  /** The row of {@code WHERE test RETURN count(*)}. */
  private static List<String> kept(IntFunction<Boolean> test) {
    long count = 0;
    for (int i = 0; i < PEOPLE; i++) {
      count += Boolean.TRUE.equals(test.apply(i)) ? 1 : 0;
    }
    return List.of(String.valueOf(count));
  }

  private static String coalesce(int i) {
    return a(i) != null ? a(i) : b(i);
  }

  /** {@code CASE WHEN id % 3 = 0 THEN a WHEN id % 3 = 1 THEN 'v1' END}: null otherwise. */
  private static String threeWay(int i) {
    return i % 3 == 0 ? a(i) : i % 3 == 1 ? "v1" : null;
  }

  private static Boolean compare(String value, String literal, int sign) {
    if (value == null) {
      return null;
    }
    int order = Integer.signum(value.compareTo(literal));
    return sign == 2 ? order != 0 : order == sign;
  }

  private static final String THREE_WAY =
      "CASE WHEN p.id % 3 = 0 THEN p.a WHEN p.id % 3 = 1 THEN 'v1' END";

  @Test
  void aComparedStringCaseKeepsItsValuesInEveryMode() {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        assertEquals(
            grouped(i -> compare(coalesce(i), "v2", 2)),
            rows(
                connection,
                "MATCH (p:Person) RETURN coalesce(p.a, p.b) <> 'v2', count(*)",
                QueryParameters.empty()),
            mode.name());
        assertEquals(
            grouped(i -> compare(coalesce(i), "w1", 0)),
            rows(connection, "MATCH (p:Person) RETURN $v = coalesce(p.a, p.b), count(*)", param()),
            mode.name());
        assertEquals(
            grouped(i -> compare(threeWay(i), "v1", -1)),
            rows(
                connection,
                "MATCH (p:Person) RETURN " + THREE_WAY + " < 'v1', count(*)",
                QueryParameters.empty()),
            mode.name());
        assertEquals(
            grouped(i -> compare("v3".equals(a(i)) ? null : a(i), "v2", 1)),
            rows(
                connection,
                "MATCH (p:Person) RETURN nullif(p.a, 'v3') > 'v2', count(*)",
                QueryParameters.empty()),
            mode.name());
        assertEquals(
            kept(i -> compare(coalesce(i), "v2", 2)),
            rows(
                connection,
                "MATCH (p:Person) WHERE coalesce(p.a, p.b) <> 'v2' RETURN count(*)",
                QueryParameters.empty()),
            mode.name());
        try (QueryResult result =
            connection.query("MATCH (p:Person) RETURN coalesce(p.a, p.b) <> 'v2'")) {
          assertEquals("NOT_EQUALS(COALESCE(p.a,p.b),v2)", result.columnName(0), mode.name());
        }
      }
    }
  }

  private static QueryParameters param() {
    return QueryParameters.empty().withString("v", "w1");
  }

  @Test
  void aFilterOverAComparedStringCoalesceCompiles() {
    try (Database database = open(CodegenOptions.Mode.EAGER);
        Connection connection = database.connect()) {
      String explain =
          connection
              .prepare(
                  "MATCH (p:Person) WHERE coalesce(p.a, p.b) <> 'v2' AND p.id > 3 RETURN count(*)")
              .explainCodegen();
      assertFalse(explain.contains("not fixed-width"), explain);
      assertTrue(explain.contains("status GENERATED"), explain);
    }
  }
}
