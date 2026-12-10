package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The concatenation, split and distance functions of change 156.2 end to end: constants fold
 * through the execution engine and must give native {@code v0.22.1}'s values and binder errors,
 * captured from the native library; columns run the per-row kernels over several batches with
 * nulls, in every codegen mode and with 1 and 4 workers, against hand-derived values.
 */
@Timeout(600)
class ConcatSplitDistanceQueryTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final int ROWS = 5000;

  /** {@code strings(id, a, b)}: every seventh {@code a} and every eleventh {@code b} null. */
  private static final InMemoryStorage STORAGE = storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "strings",
                "id",
                property("id", LogicalTypeId.INT64),
                property("a", LogicalTypeId.STRING),
                property("b", LogicalTypeId.STRING))
            .build();
    Object[] ids = new Object[ROWS];
    Object[] as = new Object[ROWS];
    Object[] bs = new Object[ROWS];
    for (int i = 0; i < ROWS; i++) {
      ids[i] = (long) i;
      as[i] = i % 7 == 0 ? null : a(i);
      bs[i] = i % 11 == 0 ? null : b(i);
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(catalog)
            .column("strings", "id", ids)
            .column("strings", "a", as)
            .column("strings", "b", bs)
            .build());
  }

  /** {@code x<i>,é,<i mod 3>}: three comma-separated parts, the middle one two bytes. */
  private static String a(int i) {
    return "x" + i + ",é," + (i % 3);
  }

  /** {@code y<i mod 100>}. */
  private static String b(int i) {
    return "y" + (i % 100);
  }

  private static String one(String expression) {
    String query = "RETURN " + expression;
    PhysicalPlan plan = InMemoryQueries.map(STORAGE, STATISTICS, query);
    Object value =
        InMemoryQueries.execute(STORAGE, plan, ExecutionOptions.withThreads(1))
            .getFirst()
            .getFirst();
    return String.valueOf(value);
  }

  private static String bindingError(String expression) {
    return assertThrows(BinderException.class, () -> one(expression), expression).getMessage();
  }

  private static List<List<String>> text(List<List<Object>> rows) {
    List<List<String>> out = new ArrayList<>();
    for (List<Object> row : rows) {
      List<String> values = new ArrayList<>();
      for (Object value : row) {
        values.add(value == null ? null : value.toString());
      }
      out.add(values);
    }
    return out;
  }

  private static void assertEveryMode(String query, List<List<String>> expected) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        // Twice over one statement, so the adaptive mode also runs its compiled stage.
        List<InMemoryQueries.Outcome> runs =
            InMemoryQueries.executeRepeatedly(
                STORAGE,
                STATISTICS,
                query,
                QueryParameters.empty().toParameterValues(),
                ExecutionOptions.withThreads(threads),
                CodegenOptions.defaults()
                    .withMode(mode)
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO),
                2);
        for (int run = 0; run < runs.size(); run++) {
          assertEquals(
              expected,
              text(runs.get(run).rows()),
              query + " " + mode + " threads " + threads + " run " + run);
        }
      }
    }
  }

  @Test
  void constantsMatchNative() {
    assertEquals("abc", one("concat('a', 'b', 'c')"));
    assertEquals("ac", one("concat('a', NULL, 'c')"));
    assertEquals("", one("concat(NULL)"));
    assertEquals("", one("concat(NULL, NULL)"));
    assertEquals("", one("concat()"));
    assertEquals("a", one("concat('a')"));
    assertEquals("a,b", one("concat_ws(',', 'a', NULL, 'b')"));
    assertEquals("null", one("concat_ws(NULL, 'a')"));
    assertEquals("", one("concat_ws(',', NULL, NULL)"));
    assertEquals("", one("concat_ws(',', NULL)"));
    assertEquals("a", one("concat_ws(',', 'a')"));
    assertEquals("[a, b]", one("string_split('a,,b', ',')"));
    assertEquals("[a, b, ]", one("string_split('a,b,', ',')"));
    assertEquals("[a, b, c]", one("string_split('abc', '')"));
    assertEquals("[]", one("string_split('', ',')"));
    assertEquals("1", one("size(string_split('', ','))"));
    assertEquals("[a, b]", one("str_split('a b', ' ')"));
    assertEquals("[x, y]", one("string_to_array('x-y', '-')"));
    assertEquals("3", one("levenshtein('kitten', 'sitting')"));
    assertEquals("3", one("levenshtein('', 'abc')"));
    assertEquals("2", one("levenshtein('é', 'e')"));
    assertEquals("null", one("levenshtein(NULL, 'a')"));
    assertEquals("null", one("string_split(NULL, ',')"));
  }

  @Test
  void concatWsArgumentsFailAsNative() {
    assertEquals(
        "Binder exception: concat_ws expects at least two parameters. Got: 1.",
        bindingError("concat_ws(',')"));
    assertEquals(
        "Binder exception: concat_ws expects all string parameters. Got: INT64.",
        bindingError("concat_ws(',', 1)"));
  }

  @Test
  void columnsRunTheKernelsPerRow() {
    List<List<String>> expected = new ArrayList<>();
    for (int i = 0; i < ROWS; i++) {
      String a = i % 7 == 0 ? null : a(i);
      String b = i % 11 == 0 ? null : b(i);
      expected.add(
          Arrays.asList(
              Long.toString(i),
              (a == null ? "" : a) + "-" + (b == null ? "" : b),
              b == null ? null : String.join(b, nonNull(a, "!")),
              a == null ? null : "[x" + i + ", é, " + (i % 3) + "]",
              a == null || b == null ? null : Long.toString(distance(a, b))));
    }
    assertEveryMode(
        "MATCH (n:strings) RETURN n.id, concat(n.a, '-', n.b), concat_ws(n.b, n.a, '!'),"
            + " string_split(n.a, ','), levenshtein(n.a, n.b) ORDER BY n.id",
        expected);
  }

  private static List<String> nonNull(String... values) {
    List<String> out = new ArrayList<>();
    for (String value : values) {
      if (value != null) {
        out.add(value);
      }
    }
    return out;
  }

  /** The byte-wise edit distance, computed independently of the kernel. */
  private static long distance(String left, String right) {
    byte[] a = left.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    byte[] b = right.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    int[][] d = new int[a.length + 1][b.length + 1];
    for (int i = 0; i <= a.length; i++) {
      d[i][0] = i;
    }
    for (int j = 0; j <= b.length; j++) {
      d[0][j] = j;
    }
    for (int i = 1; i <= a.length; i++) {
      for (int j = 1; j <= b.length; j++) {
        int substitution = d[i - 1][j - 1] + (a[i - 1] == b[j - 1] ? 0 : 1);
        d[i][j] = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), substitution);
      }
    }
    return d[a.length][b.length];
  }
}
