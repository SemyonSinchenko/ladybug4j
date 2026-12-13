package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link IntervalText} against the {@code interval-*} text records of the expression fixture. */
class IntervalTextTest {

  private static long[] fields(String encoded) {
    String[] parts = encoded.split(",");
    return new long[] {
      Long.parseLong(parts[0]), Long.parseLong(parts[1]), Long.parseLong(parts[2])
    };
  }

  private static String format(String encoded) {
    long[] value = fields(encoded);
    return IntervalText.format((int) value[0], (int) value[1], value[2]);
  }

  private static IntervalText.Parsed parse(String text) {
    return IntervalText.parse(text.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void formatEqualsNativeText() {
    List<String[]> records = ExpressionCases.records("interval-value");
    assertTrue(records.size() >= 30);
    for (String[] record : records) {
      assertEquals(record[1], format(record[0]), record[0]);
    }
  }

  @Test
  void formatIsDefinedAtTheMicrosMinimum() {
    List<String[]> records = ExpressionCases.records("interval-text-beyond-native");
    assertEquals(2, records.size());
    for (String[] record : records) {
      assertEquals(record[1], format(record[0]), record[0]);
    }
    assertEquals("-2562047788:00:54.775808", IntervalText.format(0, 0, Long.MIN_VALUE));
  }

  @Test
  void parseEqualsNativeFieldsAndText() {
    List<String[]> records = ExpressionCases.records("interval-parse");
    assertTrue(records.size() >= 40);
    for (String[] record : records) {
      long[] expected = fields(record[1]);
      IntervalText.Parsed parsed = IntervalText.parse(ExpressionCases.bytes(record[0]));
      String input = ExpressionCases.text(record[0]);
      assertEquals(expected[0], parsed.months(), input);
      assertEquals(expected[1], parsed.days(), input);
      assertEquals(expected[2], parsed.micros(), input);
      assertEquals(
          record[2], IntervalText.format(parsed.months(), parsed.days(), parsed.micros()), input);
    }
  }

  @Test
  void parseErrorsEqualNativeMessages() {
    List<String[]> records = ExpressionCases.records("interval-parse-error");
    assertTrue(records.size() >= 10);
    for (String[] record : records) {
      byte[] input = ExpressionCases.bytes(record[0]);
      FunctionValueException failure =
          assertThrows(FunctionValueException.class, () -> IntervalText.parse(input));
      assertSameOutcome(record[1], failure.nativeMessage(), ExpressionCases.text(record[0]));
    }
  }

  @Test
  void specifiedSpellings() {
    assertEquals(
        new IntervalText.Parsed(14, 3, 14_706_500_000L), parse("1 year 2 mons 3 days 04:05:06.5"));
    assertEquals(new IntervalText.Parsed(0, 1, 7_200_000_000L), parse("1 day 2 hours"));
    assertEquals("1 year 2 months 3 days 04:05:06.5", IntervalText.format(14, 3, 14_706_500_000L));
    assertEquals("1 day 02:00:00", IntervalText.format(0, 1, 7_200_000_000L));
    assertEquals("1 month -1 days", IntervalText.format(1, -1, 0));
    assertEquals("00:00:00", IntervalText.format(0, 0, 0));
  }

  @Test
  void aDayOfWeekUnitKeepsItsSpellingInTheError() {
    FunctionValueException failure =
        assertThrows(FunctionValueException.class, () -> parse("1 DoW"));
    assertEquals(
        "Conversion exception: Unrecognized interval specifier string: DoW.",
        failure.nativeMessage());
  }
}
