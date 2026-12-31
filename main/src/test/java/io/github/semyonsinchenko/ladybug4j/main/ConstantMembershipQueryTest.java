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
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Constant-list membership and constant divisors end to end, interpreted and with eager code
 * generation: {@code x IN [constants]} keeps {@code LIST_CONTAINS}'s values, nulls and column names
 * whether the binder rewrites it into comparisons, a generated stage lowers it, or the list kernel
 * runs it; an {@code AND} over a remainder by a safe constant gives the same rows, and a zero
 * divisor still fails only where the left operand leaves the row undecided.
 */
class ConstantMembershipQueryTest {

  @TempDir Path directory;

  private static final int PEOPLE = 300;

  /** {@code n}: null when {@code i % 5 == 0}, else {@code i % 40}. */
  private static Long n(int i) {
    return i % 5 == 0 ? null : (long) (i % 40);
  }

  /** {@code s}: null when {@code i % 7 == 0}, else {@code "s" + i % 13}. */
  private static String s(int i) {
    return i % 7 == 0 ? null : "s" + i % 13;
  }

  private static InMemoryTables people() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("n", LogicalTypeId.INT64),
                property("small", LogicalTypeId.INT32),
                property("s", LogicalTypeId.STRING));
    Object[] ids = new Object[PEOPLE];
    Object[] ns = new Object[PEOPLE];
    Object[] smalls = new Object[PEOPLE];
    Object[] strings = new Object[PEOPLE];
    for (int i = 0; i < PEOPLE; i++) {
      ids[i] = (long) i;
      ns[i] = n(i);
      smalls[i] = i % 11;
      strings[i] = s(i);
    }
    return InMemoryTables.builder(catalog)
        .column("Person", "id", ids)
        .column("Person", "n", ns)
        .column("Person", "small", smalls)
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
    return Database.open(directory.resolve("membership-" + mode), options);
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

  private static String columnName(Connection connection, String query) {
    try (QueryResult result = connection.query(query)) {
      return result.columnName(0);
    }
  }

  /** The rows of {@code RETURN membership, count(*)} the definition gives. */
  private static List<String> expected(IntFunction<Boolean> membership) {
    Map<String, Long> counts = new TreeMap<>();
    for (int i = 0; i < PEOPLE; i++) {
      Boolean value = membership.apply(i);
      counts.merge(value == null ? "null" : value.toString(), 1L, Long::sum);
    }
    List<String> rows = new ArrayList<>();
    counts.forEach((value, count) -> rows.add(value + "|" + count));
    rows.sort(null);
    return rows;
  }

  private static Boolean among(Object value, List<?> constants) {
    return value == null ? null : constants.contains(value);
  }

  private static final CodegenOptions.Mode[] MODES = {
    CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER
  };

  @Test
  void shortLongAndNullElementListsKeepListContainsValues() {
    List<Long> three = List.of(1L, 2L, 3L);
    List<Long> twelve = new ArrayList<>();
    List<Long> twenty = new ArrayList<>();
    for (long v = 0; v < 20; v++) {
      (v < 12 ? twelve : twenty).add(3 * v);
      if (v < 12) {
        twenty.add(3 * v);
      }
    }
    List<Integer> smalls = List.of(1, 4, 9);
    List<String> strings = List.of("s1", "s2", "s12");
    for (CodegenOptions.Mode mode : MODES) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        assertEquals(
            expected(i -> among(n(i), three)),
            rows(connection, "MATCH (p:Person) RETURN p.n IN [1, 2, 3], count(*)"),
            mode.name());
        assertEquals(
            expected(i -> among(n(i), twelve)),
            rows(connection, "MATCH (p:Person) RETURN p.n IN " + twelve + ", count(*)"),
            mode.name());
        assertEquals(
            expected(i -> among(n(i), twenty)),
            rows(connection, "MATCH (p:Person) RETURN p.n IN " + twenty + ", count(*)"),
            mode.name());
        assertEquals(
            expected(i -> among(i % 11, smalls)),
            rows(connection, "MATCH (p:Person) RETURN p.small IN [1, 4, 9], count(*)"),
            mode.name());
        assertEquals(
            expected(i -> among(s(i), strings)),
            rows(connection, "MATCH (p:Person) RETURN p.s IN ['s1', 's2', 's12'], count(*)"),
            mode.name());
        assertEquals(
            expected(i -> n(i) == null ? null : !three.contains(n(i))),
            rows(connection, "MATCH (p:Person) RETURN NOT p.n IN [1, 2, 3], count(*)"),
            mode.name());
        // Three-valued membership: no match over a list with a null element is null.
        assertEquals(
            expected(i -> n(i) != null && n(i) == 1L ? Boolean.TRUE : null),
            rows(connection, "MATCH (p:Person) RETURN p.n IN [1, NULL], count(*)"),
            mode.name());
        assertEquals(
            List.of(String.valueOf(PEOPLE - PEOPLE / 5 - countOf(i -> among(n(i), three)))),
            rows(connection, "MATCH (p:Person) WHERE NOT p.n IN [1, 2, 3] RETURN count(*)"),
            mode.name());
        assertEquals(
            "LIST_CONTAINS(LIST_CREATION(1,2),CAST(p.small, INT64))",
            columnName(connection, "MATCH (p:Person) RETURN p.small IN [1, 2]"),
            mode.name());
      }
    }
  }

  private static long countOf(IntFunction<Boolean> predicate) {
    long count = 0;
    for (int i = 0; i < PEOPLE; i++) {
      count += Boolean.TRUE.equals(predicate.apply(i)) ? 1 : 0;
    }
    return count;
  }

  @Test
  void remaindersByConstantsKeepRowsAndErrors() {
    for (CodegenOptions.Mode mode : MODES) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        assertEquals(
            List.of(String.valueOf(countOf(i -> i > 100 && i % 3 == 0 || i % 7 == 2))),
            rows(
                connection,
                "MATCH (p:Person) WHERE (p.id > 100 AND p.id % 3 = 0) OR p.id % 7 = 2"
                    + " RETURN count(*)"),
            mode.name());
        assertEquals(
            List.of(String.valueOf(countOf(i -> i > 100 && -i < -150))),
            rows(
                connection,
                "MATCH (p:Person) WHERE p.id > 100 AND p.id / -1 < -150 RETURN count(*)"),
            mode.name());
        // The left operand decides every row, so the zero divisor never runs.
        assertEquals(
            List.of("0"),
            rows(connection, "MATCH (p:Person) WHERE p.id < 0 AND p.id % 0 = 1 RETURN count(*)"),
            mode.name());
        RuntimeException thrown =
            assertThrows(
                RuntimeException.class,
                () ->
                    rows(
                        connection,
                        "MATCH (p:Person) WHERE p.id > 5 AND p.id % 0 = 1 RETURN count(*)"));
        assertTrue(thrown.getMessage().contains("Modulo by zero"), thrown.getMessage());
      }
    }
  }
}
