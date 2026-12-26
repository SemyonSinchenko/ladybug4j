package io.github.semyonsinchenko.ladybug4j.processor.testing;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Date;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Interval;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Timestamp;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The independent interval oracle against every interval record of the expression fixture. */
class IntervalReferenceTest {

  @Test
  void comparisonsEqualTheFixture() {
    for (String[] r : ExpressionCases.records("interval-compare")) {
      assertEquals(
          Boolean.valueOf(r[3]),
          IntervalReference.evaluate(
              ScalarImplementation.valueOf(r[0]), interval(r[1]), interval(r[2])),
          String.join(" ", r));
    }
    for (String[] r : ExpressionCases.records("interval-compare-beyond-native")) {
      assertEquals(
          Boolean.valueOf(r[4]),
          IntervalReference.evaluate(
              ScalarImplementation.valueOf(r[0]), interval(r[1]), interval(r[2])),
          String.join(" ", r));
    }
  }

  @Test
  void operatorsEqualTheFixture() {
    int checked = 0;
    for (String[] r : ExpressionCases.records("interval-op")) {
      assertEquals(value(r[5], r[6]), run(r), String.join(" ", r));
      checked++;
    }
    for (String[] r : ExpressionCases.records("interval-op-error")) {
      assertSameOutcome(
          r[5],
          assertThrows(FunctionValueException.class, () -> run(r), String.join(" ", r))
              .nativeMessage());
      checked++;
    }
    for (String[] r : ExpressionCases.records("interval-op-beyond-native")) {
      if (r[6].equals("error")) {
        assertEquals(
            r[8],
            assertThrows(FunctionValueException.class, () -> run(r), String.join(" ", r))
                .nativeMessage());
      } else {
        assertEquals(value(r[6], r[7]), run(r), String.join(" ", r));
      }
      checked++;
    }
    assertTrue(checked >= 2210, "checked " + checked);
  }

  @Test
  void elementsAndMapKeysMatchByTheNormalizedRule() {
    Interval day = new Interval(0, 1, 0);
    Interval hours = new Interval(0, 0, 86_400_000_000L);
    assertEquals(2, IntervalReference.position(java.util.Arrays.asList(null, day), hours));
    assertEquals(0, IntervalReference.position(List.of(new Interval(0, 2, 0)), hours));
    assertEquals(
        List.of(7L),
        IntervalReference.mapExtract(
            List.of(
                NestedTestValues.struct(day, 7L),
                NestedTestValues.struct(new Interval(1, 0, 0), 8L)),
            hours));
  }

  private static Object run(String[] r) {
    Object left = value(r[1], r[2]);
    Object right = value(r[3], r[4]);
    ScalarImplementation operator =
        switch (r[0]) {
          case "+" -> ScalarImplementation.ADD;
          case "-" ->
              left instanceof Date && right instanceof Date
                  ? ScalarImplementation.DATE_DIFF
                  : left instanceof Timestamp && right instanceof Timestamp
                      ? ScalarImplementation.TIMESTAMP_DIFF
                      : ScalarImplementation.SUBTRACT;
          case "*" -> ScalarImplementation.MULTIPLY;
          case "/" -> ScalarImplementation.DIVIDE;
          default -> throw new AssertionError(r[0]);
        };
    return IntervalReference.evaluate(operator, left, right);
  }

  private static Object value(String type, String text) {
    return switch (type) {
      case "INTERVAL" -> interval(text);
      case "DATE" -> new Date(Integer.parseInt(text));
      case "TIMESTAMP" -> new Timestamp(LogicalTypeId.TIMESTAMP, Long.parseLong(text));
      case "INT64" -> Long.valueOf(text);
      default -> throw new AssertionError(type);
    };
  }

  private static Interval interval(String text) {
    String[] fields = text.split(",");
    return new Interval(
        Integer.parseInt(fields[0]), Integer.parseInt(fields[1]), Long.parseLong(fields[2]));
  }
}
