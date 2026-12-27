package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The interval definitions against every {@code interval-compare*} and {@code interval-op*} record
 * of the expression fixture, and the shape the kernel emitter requires of them.
 */
class IntervalDefinitionsTest {

  /** One operation's outcome: its words or single value, or its failure. */
  private record Outcome(long first, long second, FunctionValueException failure) {}

  private static long[] interval(String encoded) {
    String[] parts = encoded.split(",");
    return new long[] {
      IntervalMath.word0(Integer.parseInt(parts[0]), Integer.parseInt(parts[1])),
      Long.parseLong(parts[2])
    };
  }

  private static boolean compare(String operator, long[] l, long[] r) {
    return switch (operator) {
      case "EQUALS" -> IntervalDefinitions.equalsInterval(l[0], l[1], r[0], r[1]);
      case "NOT_EQUALS" -> IntervalDefinitions.notEqualsInterval(l[0], l[1], r[0], r[1]);
      case "LESS_THAN" -> IntervalDefinitions.lessThanInterval(l[0], l[1], r[0], r[1]);
      case "LESS_THAN_EQUALS" -> IntervalDefinitions.lessThanEqualsInterval(l[0], l[1], r[0], r[1]);
      case "GREATER_THAN" -> IntervalDefinitions.greaterThanInterval(l[0], l[1], r[0], r[1]);
      case "GREATER_THAN_EQUALS" ->
          IntervalDefinitions.greaterThanEqualsInterval(l[0], l[1], r[0], r[1]);
      default -> throw new IllegalArgumentException(operator);
    };
  }

  @Test
  void comparisonsEqualTheFixture() {
    int diverging = 0;
    for (String[] r : ExpressionCases.records("interval-compare")) {
      assertEquals(
          Boolean.parseBoolean(r[3]),
          compare(r[0], interval(r[1]), interval(r[2])),
          String.join(" ", r));
    }
    for (String[] r : ExpressionCases.records("interval-compare-beyond-native")) {
      assertEquals(
          Boolean.parseBoolean(r[4]),
          compare(r[0], interval(r[1]), interval(r[2])),
          String.join(" ", r));
      diverging++;
    }
    assertTrue(diverging > 0);
  }

  private static Outcome wide(long low, long high, ErrorSink sink, FunctionValueException failure) {
    return sink.takeFailure() ? new Outcome(0, 0, failure) : new Outcome(low, high, null);
  }

  private static Outcome single(long value, ErrorSink sink, FunctionValueException failure) {
    return sink.takeFailure() ? new Outcome(0, 0, failure) : new Outcome(value, 0, null);
  }

  private static Outcome run(
      String symbol, String leftType, String left, String rightType, String right) {
    ErrorSink sink = new ErrorSink();
    return switch (symbol + " " + leftType + " " + rightType) {
      case "+ INTERVAL INTERVAL" -> {
        long[] l = interval(left);
        long[] r = interval(right);
        long low = IntervalDefinitions.addIntervalLow(l[0], l[1], r[0], r[1]);
        long high = IntervalDefinitions.addIntervalHigh(l[0], l[1], r[0], r[1], sink);
        yield wide(
            low, high, sink, IntervalDefinitions.addIntervalHighFailure(l[0], l[1], r[0], r[1]));
      }
      case "- INTERVAL INTERVAL" -> {
        long[] l = interval(left);
        long[] r = interval(right);
        long low = IntervalDefinitions.subtractIntervalLow(l[0], l[1], r[0], r[1]);
        long high = IntervalDefinitions.subtractIntervalHigh(l[0], l[1], r[0], r[1], sink);
        yield wide(
            low,
            high,
            sink,
            IntervalDefinitions.subtractIntervalHighFailure(l[0], l[1], r[0], r[1]));
      }
      case "* INTERVAL INT64" -> {
        long[] l = interval(left);
        long factor = Long.parseLong(right);
        long low = IntervalDefinitions.multiplyIntervalLow(l[0], l[1], factor);
        long high = IntervalDefinitions.multiplyIntervalHigh(l[0], l[1], factor, sink);
        yield wide(
            low, high, sink, IntervalDefinitions.multiplyIntervalHighFailure(l[0], l[1], factor));
      }
      case "* INT64 INTERVAL" -> {
        long factor = Long.parseLong(left);
        long[] r = interval(right);
        long low = IntervalDefinitions.multiplyInt64IntervalLow(factor, r[0], r[1]);
        long high = IntervalDefinitions.multiplyInt64IntervalHigh(factor, r[0], r[1], sink);
        yield wide(
            low,
            high,
            sink,
            IntervalDefinitions.multiplyInt64IntervalHighFailure(factor, r[0], r[1]));
      }
      case "/ INTERVAL INT64" -> {
        long[] l = interval(left);
        long divisor = Long.parseLong(right);
        long low = IntervalDefinitions.divideIntervalLow(l[0], l[1], divisor);
        long high = IntervalDefinitions.divideIntervalHigh(l[0], l[1], divisor, sink);
        yield wide(
            low, high, sink, IntervalDefinitions.divideIntervalHighFailure(l[0], l[1], divisor));
      }
      case "+ DATE INTERVAL" -> {
        int date = Integer.parseInt(left);
        long[] r = interval(right);
        long value = IntervalDefinitions.addDateInterval(date, r[0], r[1], sink);
        yield single(value, sink, IntervalDefinitions.addDateIntervalFailure(date, r[0], r[1]));
      }
      case "+ INTERVAL DATE" -> {
        long[] l = interval(left);
        int date = Integer.parseInt(right);
        long value = IntervalDefinitions.addIntervalDate(l[0], l[1], date, sink);
        yield single(value, sink, IntervalDefinitions.addIntervalDateFailure(l[0], l[1], date));
      }
      case "- DATE INTERVAL" -> {
        int date = Integer.parseInt(left);
        long[] r = interval(right);
        long value = IntervalDefinitions.subtractDateInterval(date, r[0], r[1], sink);
        yield single(
            value, sink, IntervalDefinitions.subtractDateIntervalFailure(date, r[0], r[1]));
      }
      case "+ TIMESTAMP INTERVAL" -> {
        long stamp = Long.parseLong(left);
        long[] r = interval(right);
        long value = IntervalDefinitions.addTimestampInterval(stamp, r[0], r[1], sink);
        yield single(
            value, sink, IntervalDefinitions.addTimestampIntervalFailure(stamp, r[0], r[1]));
      }
      case "+ INTERVAL TIMESTAMP" -> {
        long[] l = interval(left);
        long stamp = Long.parseLong(right);
        long value = IntervalDefinitions.addIntervalTimestamp(l[0], l[1], stamp, sink);
        yield single(
            value, sink, IntervalDefinitions.addIntervalTimestampFailure(l[0], l[1], stamp));
      }
      case "- TIMESTAMP INTERVAL" -> {
        long stamp = Long.parseLong(left);
        long[] r = interval(right);
        long value = IntervalDefinitions.subtractTimestampInterval(stamp, r[0], r[1], sink);
        yield single(
            value, sink, IntervalDefinitions.subtractTimestampIntervalFailure(stamp, r[0], r[1]));
      }
      case "- DATE DATE" ->
          new Outcome(
              IntervalDefinitions.subtractDates(Integer.parseInt(left), Integer.parseInt(right)),
              0,
              null);
      case "- TIMESTAMP TIMESTAMP" -> {
        long l = Long.parseLong(left);
        long r = Long.parseLong(right);
        yield new Outcome(
            IntervalDefinitions.subtractTimestampsLow(l, r),
            IntervalDefinitions.subtractTimestampsHigh(l, r),
            null);
      }
      default -> throw new IllegalArgumentException(symbol + " " + leftType + " " + rightType);
    };
  }

  private static void assertValue(String type, String raw, Outcome outcome, String context) {
    assertEquals(
        null, outcome.failure() == null ? null : outcome.failure().nativeMessage(), context);
    if (type.equals("INTERVAL")) {
      long[] expected = interval(raw);
      assertEquals(expected[0], outcome.first(), context);
      assertEquals(expected[1], outcome.second(), context);
    } else {
      assertEquals(Long.parseLong(raw), outcome.first(), context);
    }
  }

  @Test
  void operatorsEqualTheFixture() {
    for (String[] r : ExpressionCases.records("interval-op")) {
      assertValue(r[5], r[6], run(r[0], r[1], r[2], r[3], r[4]), String.join(" ", r));
    }
    for (String[] r : ExpressionCases.records("interval-op-error")) {
      Outcome outcome = run(r[0], r[1], r[2], r[3], r[4]);
      assertNotNull(outcome.failure(), String.join(" ", r));
      assertSameOutcome(r[5], outcome.failure().nativeMessage(), String.join(" ", r));
    }
    int failing = 0;
    for (String[] r : ExpressionCases.records("interval-op-beyond-native")) {
      Outcome outcome = run(r[0], r[1], r[2], r[3], r[4]);
      if (r[6].equals("error")) {
        failing++;
        assertNotNull(outcome.failure(), String.join(" ", r));
        assertEquals(r[8], outcome.failure().nativeMessage(), String.join(" ", r));
      } else {
        assertValue(r[6], r[7], outcome, String.join(" ", r));
      }
    }
    assertTrue(failing > 0);
  }

  @Test
  void aFailureOnlyInMonthsIsReportedByTheHighBody() {
    long left = IntervalMath.word0(Integer.MAX_VALUE, 0);
    long right = IntervalMath.word0(1, 0);
    ErrorSink sink = new ErrorSink();
    assertEquals(0, IntervalDefinitions.addIntervalHigh(left, 0, right, 0, sink));
    assertTrue(sink.takeFailure());
    assertEquals(
        "Overflow exception: Value "
            + IntervalText.format(Integer.MAX_VALUE, 0, 0)
            + " + 1 month is not within INTERVAL range.",
        IntervalDefinitions.addIntervalHighFailure(left, 0, right, 0).nativeMessage());
  }

  @Test
  void theSpecifiedOverflowMessage() {
    long left = IntervalMath.word0(0, Integer.MAX_VALUE);
    long right = IntervalMath.word0(0, 1);
    assertEquals(
        "Overflow exception: Value 2147483647 days + 1 day is not within INTERVAL range.",
        IntervalDefinitions.addIntervalHighFailure(left, 0, right, 0).nativeMessage());
  }

  @Test
  void aZeroDivisorIsNotThrown() {
    ErrorSink sink = new ErrorSink();
    long word0 = IntervalMath.word0(3, 4);
    IntervalDefinitions.divideIntervalLow(word0, 5, 0);
    IntervalDefinitions.divideIntervalHigh(word0, 5, 0, sink);
    assertTrue(sink.takeFailure());
    assertEquals(
        "Runtime exception: Divide by zero.",
        IntervalDefinitions.divideIntervalHighFailure(word0, 5, 0).nativeMessage());
  }

  @Test
  void pairsHaveTheShapeTheEmitterRequires() {
    List<String> wide = new ArrayList<>();
    for (String name :
        List.of(
            "addInterval",
            "subtractInterval",
            "multiplyInterval",
            "multiplyInt64Interval",
            "divideInterval")) {
      KernelBody low = KernelBodies.body("IntervalDefinitions", name + "Low");
      KernelBody high = KernelBodies.body("IntervalDefinitions", name + "High");
      assertNotNull(low, name);
      assertNotNull(high, name);
      assertFalse(low.fallible(), name);
      assertTrue(high.fallible(), name);
      assertEquals(low.parameterTypes().size() + 1, high.parameterTypes().size(), name);
      assertEquals(
          low.parameterTypes(), high.parameterTypes().subList(0, low.parameterTypes().size()));
      wide.add(name);
    }
    assertEquals(5, wide.size());
    KernelBody difference = KernelBodies.body("IntervalDefinitions", "subtractTimestampsHigh");
    assertFalse(difference.fallible());
  }

  @Test
  void equalSpellingsHashAlikeAndNormalizeTheOrderKey() {
    long expected = StringKernels.murmurHash64(30) ^ StringKernels.murmurHash64(0);
    long[][] spellings = {
      {IntervalMath.word0(1, 0), 0},
      {IntervalMath.word0(0, 30), 0},
      {0, 720 * 3_600_000_000L},
      {IntervalMath.word0(0, 29), 86_400_000_000L}
    };
    for (long[] value : spellings) {
      assertEquals(expected, IntervalDefinitions.hashInterval(value[0], value[1]));
      assertEquals(30 ^ Long.MIN_VALUE, IntervalDefinitions.orderKeyDays(value[0], value[1], 0));
      assertEquals(0, IntervalDefinitions.orderKeyMicro(value[1], 0));
    }
    assertEquals(-1L ^ 5, IntervalDefinitions.orderKeyMicro(5, -1));
  }
}
