package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Struct fields and list elements of a flat fixed-width type take the struct and list writers'
 * direct value copy instead of the shared nested copy: every width (1, 2, 4 and 8 bytes, and a
 * 16-byte {@code INT128}), with nulls, beside a string field that keeps the nested copy, under
 * selections that leave placeholder rows, interpreted and generated, on one and several workers.
 * Each field and element read back equals the column it was built from.
 */
@Timeout(300)
class FixedWidthNestedValuesTest {

  private static final int ROWS = 5_000;

  private static InMemoryTables tables;
  private static InMemoryStorage storage;
  private static PlannerStatistics statistics;

  @BeforeAll
  static void openTables() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "X",
                "id",
                property("id", LogicalTypeId.INT64),
                property("b", LogicalTypeId.INT8),
                property("s", LogicalTypeId.INT16),
                property("i", LogicalTypeId.INT32),
                property("v", LogicalTypeId.INT64),
                property("d", LogicalTypeId.DOUBLE),
                property("name", LogicalTypeId.STRING));
    Object[] ids = new Object[ROWS];
    Object[] bs = new Object[ROWS];
    Object[] ss = new Object[ROWS];
    Object[] is = new Object[ROWS];
    Object[] vs = new Object[ROWS];
    Object[] ds = new Object[ROWS];
    Object[] names = new Object[ROWS];
    for (int i = 0; i < ROWS; i++) {
      ids[i] = (long) i;
      bs[i] = i % 11 == 0 ? null : (long) (i % 256 - 128);
      ss[i] = i % 13 == 0 ? null : (long) (i * 7 % 65_536 - 32_768);
      is[i] = i % 17 == 0 ? null : (long) i * 104_729 - 200_000_000L;
      vs[i] = i % 19 == 0 ? null : (long) i * 1_000_000_007L;
      ds[i] = i % 23 == 0 ? null : i / 8.0;
      names[i] = i % 29 == 0 ? null : "n" + i;
    }
    tables =
        InMemoryTables.builder(catalog)
            .column("X", "id", ids)
            .column("X", "b", bs)
            .column("X", "s", ss)
            .column("X", "i", is)
            .column("X", "v", vs)
            .column("X", "d", ds)
            .column("X", "name", names)
            .build();
    storage = InMemoryStorage.of(tables);
    statistics = InMemoryStatistics.of(storage);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static List<String> rows(String query, ExecutionOptions options, CodegenOptions codegen) {
    InMemoryQueries.Outcome outcome =
        InMemoryQueries.execute(
            storage, statistics, query, options, codegen, PassSequence.nativeOrder());
    List<String> rendered = new ArrayList<>();
    for (List<Object> row : outcome.rows()) {
      rendered.add(row.toString());
    }
    rendered.sort(null);
    return rendered;
  }

  private static void assertSameRows(String nested, String direct) {
    for (ExecutionOptions options :
        List.of(
            ExecutionOptions.withThreads(1),
            ExecutionOptions.withThreads(4).withRowsPerWorker(1))) {
      for (CodegenOptions.Mode mode :
          List.of(CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER)) {
        CodegenOptions codegen = CodegenOptions.defaults().withMode(mode);
        List<String> expected = rows(direct, options, codegen);
        assertFalse(expected.isEmpty(), direct);
        assertEquals(expected, rows(nested, options, codegen), nested + " " + options + " " + mode);
      }
    }
  }

  @Test
  void structFieldsOfEveryWidthKeepTheirValuesAndNulls() {
    String fields = "{b: x.b, s: x.s, i: x.i, v: x.v, d: x.d, w: CAST(x.v AS INT128), n: x.name}";
    for (String filter : List.of("", " WHERE x.id % 3 <> 1")) {
      assertSameRows(
          "MATCH (x:X)"
              + filter
              + " WITH x.id AS id, "
              + fields
              + " AS t RETURN id, t.b, t.s, t.i, t.v, t.d, t.w, t.n",
          "MATCH (x:X)"
              + filter
              + " RETURN x.id, x.b, x.s, x.i, x.v, x.d, CAST(x.v AS INT128), x.name");
    }
  }

  @Test
  void listElementsOfEveryWidthKeepTheirValuesAndNulls() {
    for (String filter : List.of("", " WHERE x.id % 4 = 0")) {
      assertSameRows(
          "MATCH (x:X)"
              + filter
              + " WITH x.id AS id, [x.b, x.b] AS b, [x.s] AS s, [x.i, x.i] AS i, [x.v] AS v,"
              + " [x.d, x.d] AS d, [CAST(x.v AS INT128)] AS w"
              + " RETURN id, b[1], b[2], s[1], i[1], i[2], v[1], d[2], w[1], size(i)",
          "MATCH (x:X)"
              + filter
              + " RETURN x.id, x.b, x.b, x.s, x.i, x.i, x.v, x.d, CAST(x.v AS INT128), 2");
    }
  }
}
