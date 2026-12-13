package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The {@code Date::fromCString} port against every oracle {@code DATE} entry. */
class DateParserTest {

  private static final Pattern DATE_CALL =
      Pattern.compile("^RETURN DATE\\((\".*\")\\)$", Pattern.DOTALL);

  @Test
  void everyOracleDateEntryParsesOrFailsAsNative() {
    int checked = 0;
    for (BinderOracleRecords.Entry entry : BinderOracleRecords.entries()) {
      if (!entry.id().startsWith("date-valid-") && !entry.id().startsWith("date-invalid-")) {
        continue;
      }
      Matcher call = DATE_CALL.matcher(entry.query());
      assertTrue(call.matches(), entry.id());
      byte[] input = jsonString(call.group(1)).getBytes(StandardCharsets.UTF_8);
      if (entry.outcome().equals("bound")) {
        assertEquals(
            entry.rows().get(0).get(0), DateParser.format(DateParser.parse(input)), entry.id());
      } else {
        FunctionValueException failure =
            assertThrows(FunctionValueException.class, () -> DateParser.parse(input), entry.id());
        assertSameOutcome(entry.message(), failure.nativeMessage(), entry.id());
      }
      checked++;
    }
    assertEquals(37, checked);
  }

  @Test
  void dayCountsAndBoundaries() {
    assertEquals(7305, parse("1990-01-01"));
    assertEquals(0, parse("1970-01-01"));
    assertEquals(-1, parse("1969-12-31"));
    assertEquals(11016, parse("2000-02-29"));
    assertEquals("294247-12-31", DateParser.format(parse("294247-12-31")));
    assertEquals(106752346, parse("294247-12-31"));
    assertEquals(-719528, parse("0000-01-01"));
    assertEquals("0001-01-01 (BC)", DateParser.format(-719528));
    assertEquals("0001-01-01", DateParser.format(-719162));
    assertTrue(DateParser.isValid(DateParser.MIN_YEAR, 1, 1));
    assertTrue(!DateParser.isValid(DateParser.MAX_YEAR + 1, 1, 1));
    assertTrue(!DateParser.isValid(1990, 2, 29));
    assertTrue(DateParser.isValid(2000, 2, 29));
    assertThrows(FunctionValueException.class, () -> parse("2147483647-01-01"));
  }

  private static int parse(String text) {
    return DateParser.parse(text.getBytes(StandardCharsets.UTF_8));
  }

  /** Decodes the double-quoted Cypher literal the corpus writes with JSON-compatible escapes. */
  private static String jsonString(String quoted) {
    StringBuilder out = new StringBuilder();
    for (int i = 1; i < quoted.length() - 1; i++) {
      char c = quoted.charAt(i);
      if (c != '\\') {
        out.append(c);
        continue;
      }
      char escape = quoted.charAt(++i);
      out.append(
          switch (escape) {
            case 't' -> '\t';
            case 'n' -> '\n';
            default -> escape;
          });
    }
    return out.toString();
  }
}
