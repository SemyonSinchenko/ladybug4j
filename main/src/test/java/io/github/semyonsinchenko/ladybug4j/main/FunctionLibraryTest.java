package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.BuiltInFunctions;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.testplugins.InMemoryStorageProvider;
import io.github.semyonsinchenko.ladybug4j.testplugins.MathFunctions;
import io.github.semyonsinchenko.ladybug4j.testplugins.Series;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The function-library requirements: plugin scalar functions bind by name and evaluate through
 * their definitions in projections, filters and over constants, null in null out, interpreted and
 * with eager code generation (never fused); plugin aggregates group, merge across workers, take
 * {@code DISTINCT}, skip nulls and are null over no value; a definition that throws fails the
 * query; the registry checks every plugin function and records each library in its version. Plugin
 * table functions bind in {@code CALL} beside the built-in catalog functions, reject their
 * arguments with a binder error, and may not take a function's name.
 */
class FunctionLibraryTest {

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
                property("w", LogicalTypeId.INT32));
    Object[] ids = new Object[200];
    Object[] values = new Object[200];
    Object[] widths = new Object[200];
    for (int i = 0; i < 200; i++) {
      ids[i] = (long) i;
      values[i] = i % 2 == 0 ? null : (long) i;
      widths[i] = i;
    }
    return InMemoryTables.builder(catalog)
        .column("Person", "id", ids)
        .column("Person", "n", values)
        .column("Person", "w", widths)
        .build();
  }

  private Database open(CodegenOptions.Mode mode) {
    InMemoryStorageProvider provider = new InMemoryStorageProvider("memory", people(), true);
    DatabaseOptions options =
        TestDatabases.options(2, 1L << 30, Duration.ofSeconds(5))
            .withCodegen(
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
            .withStorageProviders(StorageProviders.builtIn().with(provider).select("memory"))
            .withFunctionLibraries(
                FunctionLibraries.builtIn()
                    .with(new MathFunctions("math"))
                    .withTableFunction(new Series("series")));
    return Database.open(directory.resolve("none"), options);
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
              } else if (batch.columnType(column) == LogicalTypeId.DOUBLE
                  || batch.columnType(column) == LogicalTypeId.FLOAT) {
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
  void pluginFunctionsEvaluateInProjectionsFiltersAndOverConstants() {
    for (CodegenOptions.Mode mode :
        new CodegenOptions.Mode[] {CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER}) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        assertEquals(
            List.of("0|0", "1|1", "2|8", "3|27"),
            rows(connection, "MATCH (p:Person) WHERE p.id < 4 RETURN p.id, cube(p.id)"),
            mode.name());
        // 192^3 is the first cube above 7,000,000.
        assertEquals(
            List.of("8"),
            rows(connection, "MATCH (p:Person) WHERE CUBE(p.id) > 7000000 RETURN count(*)"));
        // Overloads: an INT64 argument takes CUBE(INT64), a DOUBLE one CUBE(DOUBLE); HYPOT casts
        // its INT64 argument to DOUBLE; HALF widens INT32 to FLOAT.
        assertEquals(
            List.of("3|8.0|5.0|1.5"),
            rows(
                connection,
                "MATCH (p:Person {id: 3}) RETURN p.id, cube(2.0), hypot(p.id, 4.0), half(p.w)"));
        // Constant arguments are evaluated at run time, not folded.
        assertEquals(
            List.of("29"), rows(connection, "MATCH (p:Person {id: 2}) RETURN CUBE(3) + p.id"));
        // Null in, null out, and the definition is not called for the null rows.
        assertEquals(
            List.of("4|null", "5|125"),
            rows(connection, "MATCH (p:Person) WHERE p.id IN [4, 5] RETURN p.id, cube(p.n)"));
        RuntimeException failure =
            assertThrows(
                RuntimeException.class,
                () -> rows(connection, "MATCH (p:Person) WHERE p.id < 3 RETURN inverse(p.id)"));
        assertTrue(
            failure.getMessage().contains("INVERSE failed: no inverse of zero"),
            failure.getMessage());
      }
    }
  }

  @Test
  void pluginAggregatesGroupMergeAndSkipNulls() {
    for (CodegenOptions.Mode mode :
        new CodegenOptions.Mode[] {CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER}) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        // Ungrouped over every person: n is null for even ids, so 1 * 3 * 5 * 7 * 9.
        assertEquals(
            List.of("945"),
            rows(connection, "MATCH (p:Person) WHERE p.id < 10 RETURN product(p.n)"),
            mode.name());
        // Grouped, with an INT32 argument: groups of id % 3 over ids 1..9.
        assertEquals(
            List.of("0|162", "1|28", "2|80"),
            rows(
                connection,
                "MATCH (p:Person) WHERE p.id > 0 AND p.id < 10 RETURN p.id % 3, product(p.w)"));
        // A group with only nulls has a null result; the DOUBLE state sums squares.
        assertEquals(
            List.of("0|null|null", "1|15|35.0"),
            rows(
                connection,
                "MATCH (p:Person) WHERE p.id < 6 RETURN p.id % 2, product(p.n),"
                    + " sumsq(CAST(p.n AS DOUBLE))"));
        // DISTINCT passes each distinct value once.
        assertEquals(
            List.of("6"),
            rows(
                connection,
                "UNWIND [1, 2, 2, 3, 3, 3] AS x RETURN product(DISTINCT CAST(x AS INT64))"));
        // All 200 people across workers: the sum of squares of the odd ids below 200.
        assertEquals(
            List.of("1333300.0"),
            rows(connection, "MATCH (p:Person) RETURN sumsq(CAST(p.n AS DOUBLE))"));
        RuntimeException failure =
            assertThrows(
                RuntimeException.class,
                () -> rows(connection, "MATCH (p:Person) RETURN product(p.n)"));
        assertTrue(failure.getMessage().contains("PRODUCT failed"), failure.getMessage());
      }
    }
  }

  @Test
  void pluginTableFunctionsBindInCallBesideTheBuiltInOnes() {
    try (Database database = open(CodegenOptions.Mode.INTERPRETED);
        Connection connection = database.connect()) {
      assertEquals(
          List.of("1|1", "2|1", "3|1"),
          rows(connection, "CALL series(1, 3) RETURN value, size(label)"));
      assertEquals(
          List.of("3", "4"),
          rows(
              connection,
              "CALL SERIES(2, 4) YIELD value AS v, label AS l WITH v WHERE v > 2 RETURN v"));
      assertEquals(List.of("49"), rows(connection, "CALL storage_version() RETURN version"));
      RuntimeException rejected =
          assertThrows(RuntimeException.class, () -> rows(connection, "CALL series(1) RETURN *"));
      assertTrue(
          rejected.getMessage().contains("series: takes two integer constants"),
          rejected.getMessage());
    }
    FunctionRegistry functions =
        FunctionLibraries.builtIn().with(new MathFunctions("m")).registry();
    for (String clash : new String[] {"show_tables", "show_functions", "cube", "sum"}) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              FunctionLibraries.builtIn()
                  .withTableFunction(new Series(clash))
                  .tableFunctions(functions),
          clash);
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            FunctionLibraries.builtIn()
                .withTableFunction(new Series("a"))
                .withTableFunction(new Series("A"))
                .tableFunctions(functions));
  }

  @Test
  void theRegistryRecordsEveryLibraryAndRefusesClashes() {
    FunctionRegistry builtIn = FunctionRegistry.builtIn();
    assertEquals(List.of(BuiltInFunctions.NAME), names(builtIn));
    assertEquals(FunctionRegistry.VERSION, builtIn.version());
    FunctionRegistry extended = builtIn.with(new MathFunctions("math"));
    assertEquals(List.of(BuiltInFunctions.NAME, "math"), names(extended));
    assertEquals(FunctionRegistry.VERSION + "+math@1", extended.version());
    assertTrue(extended.lookup("cube").isPresent());
    assertTrue(builtIn.lookup("cube").isEmpty(), "a registry is immutable");
    // The same library twice, or another library with the same functions.
    assertThrows(IllegalArgumentException.class, () -> extended.with(new MathFunctions("math")));
    assertThrows(IllegalArgumentException.class, () -> extended.with(new MathFunctions("more")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            FunctionLibraries.builtIn()
                .with(new MathFunctions("a"))
                .with(new MathFunctions("b"))
                .registry());
  }

  private static List<String> names(FunctionRegistry registry) {
    List<String> names = new ArrayList<>();
    registry.libraries().forEach(library -> names.add(library.name()));
    return names;
  }
}
