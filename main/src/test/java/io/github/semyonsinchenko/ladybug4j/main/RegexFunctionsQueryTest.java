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
 * The regex functions end to end. Constants fold through the execution engine and must give native
 * {@code v0.22.1}'s values and errors from {@code string.test} and {@code string_param_cast.test},
 * and from the native library for the rewrite, empty-match and invalid-pattern rules; patterns are
 * unescaped once, beyond native (upstream #1248). Columns of values and of patterns run the per-row
 * kernels in every codegen mode with 1 and 4 workers.
 */
@Timeout(600)
class RegexFunctionsQueryTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final int ROWS = 5000;

  /** Native's per-row pattern rows of {@code RegexpPatternChangesPerRow}. */
  private static final String[][] PATTERN_ROWS = {
    {"hello_world", "([a-z]+)_"},
    {"abc123", "([0-9]+)"},
    {"abc456", "([0-9]+)"},
    {"hello_there", "([a-z]+)_"},
    {"777", "([0-9]+)"},
  };

  /**
   * {@code strings(id, value)} with {@code ROWS} rows, every seventh value null, and {@code
   * patterns(id, s, p)} with native's pattern rows.
   */
  private static final InMemoryStorage STORAGE = storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "strings",
                "id",
                property("id", LogicalTypeId.INT64),
                property("value", LogicalTypeId.STRING))
            .node(
                "patterns",
                "id",
                property("id", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING),
                property("p", LogicalTypeId.STRING))
            .build();
    Object[] ids = new Object[ROWS];
    Object[] values = new Object[ROWS];
    for (int i = 0; i < ROWS; i++) {
      ids[i] = (long) i;
      values[i] = i % 7 == 0 ? null : value(i);
    }
    Object[] patternIds = new Object[PATTERN_ROWS.length];
    Object[] subjects = new Object[PATTERN_ROWS.length];
    Object[] patterns = new Object[PATTERN_ROWS.length];
    for (int i = 0; i < PATTERN_ROWS.length; i++) {
      patternIds[i] = (long) i + 1;
      subjects[i] = PATTERN_ROWS[i][0];
      patterns[i] = PATTERN_ROWS[i][1];
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(catalog)
            .column("strings", "id", ids)
            .column("strings", "value", values)
            .column("patterns", "id", patternIds)
            .column("patterns", "s", subjects)
            .column("patterns", "p", patterns)
            .build());
  }

  /** {@code a<i>b é<i mod 10>}: ASCII digits, a space and a two-byte {@code é}. */
  private static String value(int i) {
    return "a" + i + "b é" + (i % 10);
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
    String query = "RETURN " + expression;
    return assertThrows(BinderException.class, () -> one(expression), query).getMessage();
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
    assertEquals("true", one("REGEXP_FULL_MATCH(\"peter_n@example.com\", \".*\\\\.com\")"));
    assertEquals("true", one("REGEXP_FULL_MATCH(\"Alice.*^Alice\", \".*\\\\.\\\\*.*\")"));
    assertEquals("false", one("REGEXP_FULL_MATCH(\"peter_n@examplecom\", \".*\\\\.com\")"));
    assertEquals("true", one("REGEXP_MATCHES('anabanana', '(an)*')"));
    assertEquals("true", one("'abc' =~ 'a.c'"));
    assertEquals("he-lo", one("REGEXP_REPLACE('hello', '[lo]', '-')"));
    assertEquals("he---", one("REGEXP_REPLACE('hello', '[lo]', '-', 'g')"));
    assertEquals("th*?? *?? a team", one("REGEXP_REPLACE('this is a team', 'is', '*??', 'g')"));
    assertEquals(
        "65landystreetwaterlooontariocanada",
        one("REGEXP_REPLACE('65 landy street waterloo ontario canada', '\\\\s', '', 'g')"));
    assertEquals("hello_", one("regexp_extract('hello_world', '([a-z ]+)_?')"));
    assertEquals("hello", one("regexp_extract('hello_world', '([a-z ]+)_?', 1)"));
    assertEquals(
        "hellolongstringtest",
        one("regexp_extract('hellolongstringtest_worldlongstringtest', '([a-z ]+)_?', 1)"));
    assertEquals("[hello_, world]", one("regexp_extract_all('hello_world', '([a-z ]+)_?')"));
    assertEquals("[hello, world]", one("regexp_extract_all('hello_world', '([a-z ]+)_?', 1)"));
    assertEquals("[, , , , , ]", one("regexp_extract_all('hello', '()', 1)"));
    assertEquals("[hello, world]", one("regexp_split_to_array('hello world', ' ')"));
    assertEquals(
        "[hello, world, this, is, a, very, long, string, I, want, to, split, it, based, on,"
            + " commas, and, space]",
        one(
            "regexp_split_to_array('hello world, this is a very long string, I want to split it"
                + " based on commas and space', ',? ')"));
    assertEquals("[hell,  w, rld! 42?]", one("regexp_split_to_array('hello world! 42?', 'o')"));
    assertEquals(
        "[hello,  world,  42]", one("regexp_split_to_array(\"hello? world? 42?\", \"\\\\?\")"));
    assertEquals("null", one("regexp_matches(NULL, 'a')"));
    assertEquals("null", one("regexp_replace('a1', CAST(NULL AS STRING), 'b')"));
  }

  @Test
  void nativeEdgeRulesMatch() {
    // RE2's GlobalReplace skips an empty match at the end of the previous match.
    assertEquals("-b-n-n-", one("regexp_replace('banana', 'a*', '-', 'g')"));
    assertEquals("a<b>c", one("regexp_replace('abc', '(b)', '<\\\\1>')"));
    // A group above the pattern's groups leaves the value unchanged.
    assertEquals("abc", one("regexp_replace('abc', 'b', '\\\\1')"));
    // An invalid rewrite escape ends that match's replacement text in the global form.
    assertEquals("axc", one("regexp_replace('abc', 'b', 'x\\\\q', 'g')"));
    assertEquals("[]", one("regexp_split_to_array('abc', '')"));
    assertEquals("[, , , , , ]", one("regexp_extract_all('héllo', '')"));
    assertEquals("[]", one("regexp_split_to_array('', 'a')"));
    assertEquals("", one("regexp_extract('abc', 'x')"));
    assertEquals("", one("regexp_extract('abc', '(x)?b', 1)"));
    // A pattern RE2 rejects never matches.
    assertEquals("false", one("regexp_matches('abc', '(')"));
    assertEquals("false", one("regexp_full_match('abc', '(')"));
    assertEquals("abc", one("regexp_replace('abc', '(', 'x')"));
    assertEquals("[abc]", one("regexp_split_to_array('abc', '(')"));
  }

  /**
   * Beyond native (upstream #1248): a pattern is unescaped once, by the string-literal rule for a
   * literal and not at all for a row value, so both forms of one pattern match alike. Native halves
   * backslash pairs once more for a literal pattern, and for every row pattern but a replace one.
   */
  @Test
  void literalAndRowPatternsUnescapeOnce() {
    // The literal 'a\\b' is a\b; the literal '\\\\' is the pattern \\, one backslash.
    assertEquals("aXb", one("regexp_replace('a\\\\b', '\\\\\\\\', 'X')"));
    assertEquals("true", one("'a\\\\b' =~ 'a\\\\\\\\b'"));
    assertEquals("X\\b", one("regexp_replace('a\\\\b', 'a\\\\b', 'X')"));
    assertEveryMode(
        "UNWIND ['\\\\\\\\'] AS p RETURN regexp_replace('a\\\\b', p, 'X'),"
            + " regexp_matches('a\\\\b', p), 'a\\\\b' =~ ('a' + p + 'b')",
        List.of(row("aXb", "true", "true")));
  }

  /** Patterns follow java.util.regex where its dialect differs from native's RE2. */
  @Test
  void patternsUseJavaSyntax() {
    // (?U) is UNICODE_CHARACTER_CLASS, not RE2's ungreedy flag.
    assertEquals("aaa", one("regexp_extract('aaa', '(?U)a+')"));
    // RE2 rejects the Is-prefixed script name, so native never matches.
    assertEquals("true", one("'x' =~ '\\\\p{IsLatin}'"));
    // [[:alpha:]] is a nested class of the characters ':alph', not a POSIX class.
    assertEquals("false", one("regexp_matches('b', '^[[:alpha:]]$')"));
    assertEquals("true", one("regexp_matches('a\\nb', '(?m)^b')"));
    // '.' does not match the line terminator \r.
    assertEquals("false", one("'ab\\r' =~ 'ab.*'"));
  }

  @Test
  void errorsMatchNative() {
    String group = "Runtime exception: Regex match group index is out of range";
    assertEquals(group, bindingError("regexp_extract('abc', 'b', -1)"));
    assertEquals(group, bindingError("regexp_extract_all('abc', 'b', -1)"));
    assertEquals(group, bindingError("regexp_extract('abc', 'b', 1)"));
    assertEquals(group, bindingError("regexp_extract_all('aaa', 'a', 2)"));
    assertEquals(group, bindingError("regexp_extract('abc', '(')"));
    assertEquals(group, bindingError("regexp_extract_all('abc', '(')"));
    assertEquals(
        "Binder exception: regex_replace can only support global replace option: g.",
        bindingError("REGEXP_REPLACE('this is a team', 'is', '*??', 'l')"));
    assertEquals(
        "Binder exception: regex_replace can only support global replace option: g.",
        bindingError("regexp_replace('abc', 'b', 'x', 'G')"));
    assertEquals(
        "Binder exception: 5 has data type INT64 but STRING was expected.",
        bindingError("REGEXP_REPLACE('this is a team', 'is', '*??', 5)"));
  }

  @Test
  void nonLiteralOptionFailsAsNative() {
    String query = "MATCH (p:patterns) RETURN REGEXP_REPLACE('this is a team', 'is', '*??', p.s)";
    BinderException failure =
        assertThrows(BinderException.class, () -> InMemoryQueries.map(STORAGE, STATISTICS, query));
    assertEquals(
        "Binder exception: p.s has type PROPERTY but LITERAL was expected.", failure.getMessage());
  }

  @Test
  void patternColumnsChangePerRow() {
    assertEveryMode(
        "MATCH (x:patterns) RETURN x.id, regexp_matches(x.s, x.p), regexp_extract(x.s, x.p),"
            + " regexp_extract(x.s, x.p, 1), regexp_extract_all(x.s, x.p),"
            + " regexp_split_to_array(x.s, x.p), x.s =~ x.p, regexp_replace(x.s, x.p, '#')"
            + " ORDER BY x.id",
        List.of(
            row("1", "true", "hello_", "hello", "[hello_]", "[world]", "false", "#world"),
            row("2", "true", "123", "123", "[123]", "[abc]", "false", "abc#"),
            row("3", "true", "456", "456", "[456]", "[abc]", "false", "abc#"),
            row("4", "true", "hello_", "hello", "[hello_]", "[there]", "false", "#there"),
            row("5", "true", "777", "777", "[777]", "[]", "true", "#")));
  }

  @Test
  void valueColumnsRunTheKernelsPerRow() {
    List<List<String>> expected = new ArrayList<>();
    for (int i = 0; i < ROWS; i++) {
      if (i % 7 == 0) {
        expected.add(Arrays.asList(Long.toString(i), null, null, null, null, null, null));
        continue;
      }
      String digits = Integer.toString(i);
      expected.add(
          row(
              Long.toString(i),
              Boolean.toString(digits.contains("7")),
              "a" + digits.replace('3', '#') + "b é" + (i % 10 == 3 ? "#" : i % 10),
              digits,
              digitList(digits),
              "[a" + digits + "b, é" + (i % 10) + "]",
              Boolean.toString(i % 10 == 5)));
    }
    assertEveryMode(
        "MATCH (n:strings) RETURN n.id, regexp_matches(n.value, '7'),"
            + " regexp_replace(n.value, '3', '#', 'g'), regexp_extract(n.value, '([0-9]+)b', 1),"
            + " regexp_extract_all(n.value, '[0-9]'), regexp_split_to_array(n.value, ' '),"
            + " n.value =~ '.*é5' ORDER BY n.id",
        expected);
  }

  /** The digits of {@code a<digits>b é<last>} as native's list text: each digit, then the last. */
  private static String digitList(String digits) {
    StringBuilder out = new StringBuilder("[");
    for (int i = 0; i < digits.length(); i++) {
      out.append(digits.charAt(i)).append(", ");
    }
    return out.append(digits.charAt(digits.length() - 1)).append(']').toString();
  }

  private static List<String> row(String... values) {
    return Arrays.asList(values);
  }
}
