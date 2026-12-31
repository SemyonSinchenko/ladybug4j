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
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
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
 * The string functions end to end: constants fold through the execution engine and must give native
 * {@code v0.22.1}'s values and errors from {@code string.test} and {@code string_utf8.test}; a
 * column runs the per-row kernels over several batches with nulls, in every codegen mode and with 1
 * and 4 workers, against hand-derived values.
 */
@Timeout(600)
class StringFunctionsQueryTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final int ROWS = 5000;

  /** {@code strings(id INT64 PRIMARY KEY, value STRING)}; every seventh value is null. */
  private static final InMemoryStorage STORAGE = strings();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage strings() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "strings",
                "id",
                property("id", LogicalTypeId.INT64),
                property("value", LogicalTypeId.STRING))
            .build();
    Object[] ids = new Object[ROWS];
    Object[] values = new Object[ROWS];
    for (int i = 0; i < ROWS; i++) {
      ids[i] = (long) i;
      values[i] = i % 7 == 0 ? null : value(i);
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(catalog)
            .column("strings", "id", ids)
            .column("strings", "value", values)
            .build());
  }

  /** Two leading and one trailing space, ASCII and a two-byte {@code ó}. */
  private static String value(int i) {
    return "  Ab" + i + "ó ";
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
    assertEquals("true", one("starts_with('成績評価の甘い授業が高く評価', '成績')"));
    assertEquals("true", one("prefix('😃🧘🏻‍♂️🌍🌦️🍞🚗', '😃🧘🏻‍')"));
    assertEquals("true", one("suffix('成績評価の甘い授業が高く評価', '高く評価')"));
    assertEquals("true", one("ends_with('bbbb', 'b')"));
    assertEquals("false", one("ends_with('b', 'bb')"));
    assertEquals("true", one("'abc' STARTS WITH 'ab'"));
    assertEquals("false", one("'abc' ENDS WITH 'ab'"));
    assertEquals("null", one("NULL STARTS WITH 'a'"));
    assertEquals("sóló cón tu párejâ", one("lower('Sóló cón tu párejâ')"));
    assertEquals("SÓLÓ CÓN TU PÁREJÂ", one("upper('Sóló cón tu párejâ')"));
    assertEquals("abfsuni", one("toLower('ABFsUni')"));
    assertEquals("STRAẞE", one("upper('straße')"));
    assertEquals("ABFSUNI", one("ucase('ABFsUni')"));
    assertEquals("Hello world", one("initcap('hELLO WORLD')"));
    assertEquals("Ólé", one("initcap('óLÉ')"));
    assertEquals("😃🧘🏻‍♂️🌍🌦️🍞🚗", one("ltrim('    😃🧘🏻‍♂️🌍🌦️🍞🚗')"));
    assertEquals("成 績      評価", one("trim('        成 績      評価  ')"));
    assertEquals("", one("rtrim('   ')"));
    assertEquals("  a", one("rtrim('  a \t\n')"));
    assertEquals("😃🍞😃🍞😃🍞", one("repeat('😃🍞', 3)"));
    assertEquals("", one("repeat('ab', -9223372036854775808)"));
    assertEquals("", one("repeat('', 9223372036854775807)"));
    assertEquals("hello ladybug", one("replace('hello world', 'world', 'ladybug')"));
    assertEquals("bb", one("replace('aaaa', 'aa', 'b')"));
    assertEquals("abc", one("replace('abc', 'd', 'x')"));
    assertEquals("hello", one("replace('hello', '', 'x')"));
    assertEquals("<<<<<<成績評価", one("lpad('成績評価', 10, '<')"));
    assertEquals("😃🌍♂<<", one("rpad('😃🌍♂', 5, '<')"));
    assertEquals("😃🌍♂🌦🍞🚗<", one("rpad('😃🌍♂🌦🍞🚗', 7, '<')"));
    assertEquals("âóâóâóâRoma", one("lpad('Roma', 11, 'âó')"));
    assertEquals("Bo", one("rpad('Bob', 2, '<')"));
    assertEquals("", one("lpad('hi', -9223372036854775808, 'x')"));
    assertEquals("hi", one("lpad('hi', 4294967296, '')"));
    assertEquals("he", one("lpad('hello', 2, '')"));
    assertEquals("成", one("rpad('成績', 1, '')"));
    assertEquals("null", one("lower(NULL)"));
    assertEquals("null", one("lpad('a', NULL, 'b')"));
  }

  @Test
  void graphemeFunctionsMatchNative() {
    assertEquals("3", one("size('abc')"));
    assertEquals("14", one("size('成績評価の甘い授業が高く評価')"));
    assertEquals("17", one("size('The 😂😃🧘🏻‍♂️🌍🌦️🍞🚗 movie')"));
    assertEquals("価評く高が業授い甘の価評績成", one("reverse('成績評価の甘い授業が高く評価')"));
    assertEquals(
        "eivom 🚗🍞🌦️🌍🧘🏻‍♂️😃😂 ehT", one("reverse('The 😂😃🧘🏻‍♂️🌍🌦️🍞🚗 movie')"));
    assertEquals("âjeráp ut nóc ólóS", one("reverse('Sóló cón tu párejâ')"));
    assertEquals("cba", one("reverse('abc')"));
    assertEquals("🌦️🍞🚗", one("right('😃🧘🏻‍♂️🌍🌦️🍞🚗', 3)"));
    assertEquals("😃🌍🌦️", one("substring('😃🌍🌦️🍞🚗', 1, 3)"));
    assertEquals("成績評", one("substring('成績評価の甘い授業が高く評価', 1, 3)"));
    assertEquals("成績評", one("substr('成績評価の甘い授業が高く評価', 1, 3)"));
    assertEquals("", one("substr('abcd', -99999, 1)"));
    assertEquals("", one("substr('abcd', 0, 1)"));
    assertEquals("a", one("substr('abcd', 1, 1)"));
    assertEquals("d", one("substr('abcd', 4, 1)"));
    assertEquals("", one("substr('abcd', 5, 1)"));
    assertEquals("", one("substr('abcd', 10000000, 1)"));
    assertEquals("", one("substring('成績評価の甘い授業が高く評価', 2, -2)"));
    assertEquals("", one("substring('成績評価の甘い授業が高く評価', 20, 2)"));
    assertEquals("", one("substring('成績評価の甘い授業が高く評価', 42, 1)"));
    assertEquals("価", one("substring('成績評価の甘い授業が高く評価', 14, 5)"));
    assertEquals("ello", one("substring('hello', 2, 9223372036854775807)"));
    assertEquals("", one("substring('hello', -9223372036854775808, 2)"));
    assertEquals("", one("substring('hello', 9223372036854775807, 2)"));
    assertEquals("評", one("list_element('成績評価の甘い授業が高く評価', 3)"));
    assertEquals("価", one("list_extract('成績評価の甘い授業が高く評価', 4)"));
    assertEquals("価", one("array_extract('成績評価の甘い授業が高く評価', 4)"));
    assertEquals("", one("list_extract('ab', 3)"));
    assertEquals("The 😂😃", one("left('The 😂😃🧘🏻‍♂️🌍🌦️🍞🚗 movie', 6)"));
    assertEquals("Sóló c", one("left('Sóló cón tu párejâ', 6)"));
    assertEquals(" 😂😃🧘🏻‍♂️🌍🌦️🍞🚗 movie", one("right('The 😂😃🧘🏻‍♂️🌍🌦️🍞🚗 movie', -3)"));
    assertEquals("😃", one("array_extract('The 😂😃🧘🏻‍♂️🌍🌦️🍞🚗 movie', 6)"));
    assertEquals("m", one("array_extract('The 😂😃🧘🏻‍♂️🌍🌦️🍞🚗 movie', -5)"));
    assertEquals("á", one("array_extract('Sóló cón tu párejâ', -5)"));
    assertEquals("", one("array_extract('Roma', 0)"));
    // Native reads the byte before an empty string here; this returns the empty string.
    assertEquals("", one("array_extract('', 1)"));
    assertEquals("ab", one("left('abc', -1)"));
    assertEquals("abc", one("right('abc', 9)"));
  }

  /**
   * Beyond native: one character unit, the grapheme cluster, whether or not the string has a
   * non-ASCII byte, so CR LF is one character (upstream #1444); extraction past either end is empty
   * instead of the last or first character (upstream #1441).
   */
  @Test
  void graphemeFunctionsCountOneUnitAndExtractWithoutClamping() {
    assertEquals("3", one("size('\\r\\nab')"));
    assertEquals("4", one("size('\\r\\nab成')"));
    assertEquals("11", one("size('abcdefgh\\r\\nxy')"));
    assertEquals("ba\r\n", one("reverse('\\r\\nab')"));
    assertEquals("成ba\r\n", one("reverse('\\r\\nab成')"));
    assertEquals("a", one("substring('\\r\\nab', 2, 1)"));
    assertEquals("a", one("substring('\\r\\nab成', 2, 1)"));
    assertEquals("\r\na", one("left('\\r\\nab', 2)"));
    assertEquals("\r\n", one("right('x\\r\\n', 1)"));
    assertEquals("\r\n", one("array_extract('\\r\\nab', 1)"));
    assertEquals("b", one("'\\r\\nab'[3]"));
    assertEquals("", one("array_extract('abc', 9)"));
    assertEquals("", one("array_extract('abc', -9)"));
    assertEquals("", one("'hello'[-9]"));
    assertEquals("", one("array_extract('hello', 9)"));
    assertEquals("", one("'成績'[3]"));
    assertEquals("h", one("'hello'[-5]"));
    assertEquals("o", one("'hello'[5]"));
    assertEquals("績", one("'成績'[-1]"));
  }

  /** Native's split drops empty parts except the last; an empty separator splits by byte. */
  @Test
  void splitPartMatchesNative() {
    assertEquals("e", one("split_part('Alice', '', 5)"));
    assertEquals("", one("split_part('Bob', '', 5)"));
    assertEquals("AB", one("split_part('ABFsUni', 'F', 1)"));
    assertEquals("b", one("split_part('a,b,c', ',', 2)"));
    assertEquals("b", one("split_part('a,,b', ',', 2)"));
    assertEquals("", one("split_part('a,', ',', 2)"));
    assertEquals("a", one("split_part(',a', ',', 1)"));
    assertEquals("", one("split_part('a,b', ',', 0)"));
    assertEquals("", one("split_part('a,b', ',', 3)"));
    assertEquals("c", one("split_part('a::b::c', '::', 3)"));
    assertEquals("null", one("split_part('a,b', NULL, 1)"));
  }

  @Test
  void oversizedResultsFailAsNative() {
    String repeat =
        "Runtime exception: repeat(): the result would exceed the maximum string size of 4294967295"
            + " bytes.";
    String pad =
        "Runtime exception: lpad()/rpad(): the result would exceed the maximum string size of"
            + " 4294967295 bytes.";
    for (String query :
        new String[] {
          "repeat('ab', 9223372036854775807)",
          "repeat('ab', 2147483648)",
          "repeat('abcd', 4611686018427387904)"
        }) {
      assertEquals(
          repeat, assertThrows(BinderException.class, () -> one(query), query).getMessage());
    }
    for (String query :
        new String[] {
          "rpad('hi', 4294967296, 'x')",
          "lpad('hi', 9223372036854775807, 'x')",
          "lpad('hi', 2000000000, '成')",
          "lpad('hi', 4611686018427387904, 'x')"
        }) {
      assertEquals(pad, assertThrows(BinderException.class, () -> one(query), query).getMessage());
    }
  }

  @Test
  void columnsRunTheKernelsPerRow() {
    List<List<String>> expected = new ArrayList<>();
    for (int i = 0; i < ROWS; i++) {
      if (i % 7 == 0) {
        expected.add(Arrays.asList(String.valueOf(i), null, null, null, null, null, null));
        continue;
      }
      String v = value(i);
      expected.add(
          Arrays.asList(
              String.valueOf(i),
              "  ab" + i + "ó ",
              "  AB" + i + "Ó ",
              "Ab" + i + "ó",
              "Ab" + i + "ó ",
              "  Ab" + i + "ó",
              "true"));
      assertEquals(v.strip(), expected.getLast().get(3));
    }
    assertEveryMode(
        "MATCH (n:strings) RETURN n.id, lower(n.value), upper(n.value), trim(n.value),"
            + " ltrim(n.value), rtrim(n.value), starts_with(n.value, '  A') AND ends_with(n.value,"
            + " 'ó ') ORDER BY n.id",
        expected);
    List<List<String>> computed = new ArrayList<>();
    for (int i = 0; i < ROWS; i++) {
      if (i % 7 == 0) {
        computed.add(Arrays.asList(String.valueOf(i), null, null, null, null, null));
        continue;
      }
      String trimmed = "Ab" + i + "ó";
      int codePoints = trimmed.codePointCount(0, trimmed.length());
      computed.add(
          Arrays.asList(
              String.valueOf(i),
              "Ab" + i + "ó",
              value(i).repeat(2),
              "  Axy" + i + "ó ",
              "  Ab",
              trimmed + "é".repeat(12 - codePoints)));
    }
    assertEveryMode(
        "MATCH (n:strings) RETURN n.id, initcap(trim(n.value)), repeat(n.value, 2),"
            + " replace(n.value, 'b', 'xy'), lpad(n.value, 4, '*'), rpad(trim(n.value), 12,"
            + " 'é') ORDER BY n.id",
        computed);
    assertEveryMode(
        "MATCH (n:strings) WHERE n.id < 20 AND n.value STARTS WITH '  Ab1' AND n.value ENDS WITH"
            + " ' ' RETURN n.id ORDER BY n.id",
        List.of(
            List.of("1"),
            List.of("10"),
            List.of("11"),
            List.of("12"),
            List.of("13"),
            List.of("15"),
            List.of("16"),
            List.of("17"),
            List.of("18"),
            List.of("19")));
    List<List<String>> graphemes = new ArrayList<>();
    for (int i = 0; i < ROWS; i++) {
      if (i % 7 == 0) {
        graphemes.add(Arrays.asList(String.valueOf(i), null, null, null, null, null));
        continue;
      }
      String digits = String.valueOf(i);
      graphemes.add(
          Arrays.asList(
              String.valueOf(i),
              String.valueOf(digits.length() + 6),
              " \u00f3" + new StringBuilder(digits).reverse() + "bA  ",
              "Ab",
              "  Ab" + i + "\u00f3",
              "A"));
    }
    assertEveryMode(
        "MATCH (n:strings) RETURN n.id, size(n.value), reverse(n.value), substring(n.value, 3, 2),"
            + " left(n.value, -1), array_extract(n.value, 3) ORDER BY n.id",
        graphemes);
    // A per-row count: the row's id modulo 3 copies.
    assertEveryMode(
        "MATCH (n:strings) WHERE n.id < 20 AND n.value IS NOT NULL"
            + " RETURN n.id, repeat('x', n.id % 3) ORDER BY n.id",
        idsBelow20(i -> "x".repeat(i % 3)));
  }

  private static List<List<String>> idsBelow20(java.util.function.IntFunction<String> value) {
    List<List<String>> out = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      if (i % 7 != 0) {
        out.add(List.of(String.valueOf(i), value.apply(i)));
      }
    }
    return out;
  }
}
