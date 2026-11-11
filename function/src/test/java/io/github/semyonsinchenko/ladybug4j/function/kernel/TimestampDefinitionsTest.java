package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/**
 * The timestamp cast definitions against the native expression fixture's {@code temporal-cast}
 * records, and against {@link BigInteger} references at the {@code INT64} extremes (change 124,
 * task 3.1).
 */
class TimestampDefinitionsTest {

  private static final BigInteger INT64_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger INT64_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final BigInteger MICROS_PER_DAY = BigInteger.valueOf(86_400_000_000L);

  /** The definition kind of each fixture type name. */
  private static String unit(String type) {
    return switch (type) {
      case "DATE" -> "Date";
      case "TIMESTAMP", "TIMESTAMP_TZ" -> "Micros";
      case "TIMESTAMP_SEC" -> "Seconds";
      case "TIMESTAMP_MS" -> "Millis";
      case "TIMESTAMP_NS" -> "Nanos";
      default -> throw new AssertionError(type);
    };
  }

  /** One cast's result, or its failure. */
  private record Outcome(long value, FunctionValueException failure) {}

  private static Outcome cast(String source, String target, long value) throws Exception {
    String from = unit(source);
    String to = unit(target);
    if (from.equals(to)) {
      return new Outcome(CastDefinitions.castInt64ToInt64(value), null);
    }
    Class<?> input = from.equals("Date") ? int.class : long.class;
    Object argument = from.equals("Date") ? (Object) (int) value : (Object) value;
    String name = "cast" + from + "To" + to;
    Method fallible = find(name, input, ErrorSink.class);
    if (fallible == null) {
      Number result = (Number) find(name, input).invoke(null, argument);
      return new Outcome(result.longValue(), null);
    }
    ErrorSink errors = new ErrorSink();
    Number result = (Number) fallible.invoke(null, argument, errors);
    if (errors.takeFailure()) {
      Method failure = TimestampDefinitions.class.getMethod(name + "Failure", input);
      return new Outcome(0, (FunctionValueException) failure.invoke(null, argument));
    }
    return new Outcome(result.longValue(), null);
  }

  private static Method find(String name, Class<?>... parameters) {
    try {
      return TimestampDefinitions.class.getMethod(name, parameters);
    } catch (NoSuchMethodException missing) {
      return null;
    }
  }

  @Test
  void everyFixtureCastMatchesNative() throws Exception {
    int checked = 0;
    for (String[] record : ExpressionCases.records("temporal-cast")) {
      if (ExpressionCases.isNull(record[2])) {
        continue;
      }
      Outcome outcome = cast(record[0], record[1], Long.parseLong(record[2]));
      String label = String.join(" ", record);
      assertEquals(null, outcome.failure(), label);
      assertEquals(Long.parseLong(record[3]), outcome.value(), label);
      checked++;
    }
    for (String[] record : ExpressionCases.records("temporal-cast-beyond-native")) {
      Outcome outcome = cast(record[0], record[1], Long.parseLong(record[2]));
      String label = String.join(" ", record);
      assertTrue(outcome.failure() != null, label);
      assertEquals(record[5], outcome.failure().nativeMessage(), label);
      checked++;
    }
    assertEquals(465, checked);
  }

  @Test
  void conversionCompanionNamesNativeOperands() {
    ErrorSink errors = new ErrorSink();
    TimestampDefinitions.castMillisToMicros(Long.MAX_VALUE, errors);
    assertTrue(errors.takeFailure());
    assertEquals(
        "Overflow exception: Value 9223372036854775807 * 1000 is not within INT64 range.",
        TimestampDefinitions.castMillisToMicrosFailure(Long.MAX_VALUE).nativeMessage());
    assertEquals(
        "Overflow exception: Value 10000000000000 * 1000000 is not within INT64 range.",
        TimestampDefinitions.castSecondsToMicrosFailure(10_000_000_000_000L).nativeMessage());
    assertEquals(
        "Overflow exception: Value 200000000 * 86400000000 is not within INT64 range.",
        TimestampDefinitions.castDateToMicrosFailure(200_000_000).nativeMessage());
    // The second step fails: the message names the microsecond value.
    assertEquals(
        "Overflow exception: Value 9223372036854000000 * 1000 is not within INT64 range.",
        TimestampDefinitions.castSecondsToNanosFailure(9_223_372_036_854L).nativeMessage());
  }

  @Test
  void definitionsAgreeWithBigIntegerReferencesAtTheExtremes() throws Exception {
    SplittableRandom random = new SplittableRandom(1240);
    long[] edges = {
      Long.MIN_VALUE,
      Long.MIN_VALUE + 1,
      -9_223_372_036_855L,
      -9_223_372_036_854_776L,
      -1001,
      -1000,
      -999,
      -1,
      0,
      1,
      999,
      1000,
      9_223_372_036_854L,
      9_223_372_036_854_775L,
      Long.MAX_VALUE - 1,
      Long.MAX_VALUE
    };
    List<String> types =
        List.of("TIMESTAMP", "TIMESTAMP_SEC", "TIMESTAMP_MS", "TIMESTAMP_NS", "DATE");
    for (int i = 0; i < 4000; i++) {
      long value = i < edges.length ? edges[i] : random.nextLong();
      for (String source : types) {
        long input = source.equals("DATE") ? (int) value : value;
        for (String target : types) {
          if (source.equals(target)) {
            continue;
          }
          Outcome outcome = cast(source, target, input);
          BigInteger expected = reference(source, target, BigInteger.valueOf(input));
          String label = source + " " + input + " -> " + target;
          if (expected == null) {
            assertTrue(outcome.failure() != null, label);
          } else {
            assertFalse(outcome.failure() != null, label);
            assertEquals(expected.longValueExact(), outcome.value(), label);
          }
        }
      }
    }
  }

  @Test
  void noTimestampSpecificComparisonHashOrOrderKeyDefinition() {
    for (Method method : TimestampDefinitions.class.getDeclaredMethods()) {
      if (Modifier.isPublic(method.getModifiers())) {
        String name = method.getName().toLowerCase(java.util.Locale.ROOT);
        assertFalse(
            name.contains("equal")
                || name.contains("less")
                || name.contains("greater")
                || name.contains("hash")
                || name.contains("order"),
            method.getName());
      }
    }
  }

  /** The exact result through µs, or {@code null} when a multiplication leaves INT64. */
  private static BigInteger reference(String source, String target, BigInteger value) {
    BigInteger micros =
        switch (unit(source)) {
          case "Date" -> value.multiply(MICROS_PER_DAY);
          case "Seconds" -> value.multiply(BigInteger.valueOf(1_000_000));
          case "Millis" -> value.multiply(BigInteger.valueOf(1000));
          case "Nanos" -> value.divide(BigInteger.valueOf(1000));
          default -> value;
        };
    if (outside(micros)) {
      return null;
    }
    BigInteger result =
        switch (unit(target)) {
          case "Date" -> floorDivide(micros, MICROS_PER_DAY);
          case "Seconds" -> micros.divide(BigInteger.valueOf(1_000_000));
          case "Millis" -> micros.divide(BigInteger.valueOf(1000));
          case "Nanos" -> micros.multiply(BigInteger.valueOf(1000));
          default -> micros;
        };
    return outside(result) ? null : result;
  }

  private static BigInteger floorDivide(BigInteger value, BigInteger divisor) {
    BigInteger[] parts = value.divideAndRemainder(divisor);
    return parts[1].signum() < 0 ? parts[0].subtract(BigInteger.ONE) : parts[0];
  }

  private static boolean outside(BigInteger value) {
    return value.compareTo(INT64_MIN) < 0 || value.compareTo(INT64_MAX) > 0;
  }
}
