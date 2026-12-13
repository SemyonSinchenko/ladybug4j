package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The {@code FLOAT} and {@code DOUBLE} comparison, arithmetic, {@code ^}, cast and order-key
 * definitions, against the native expression fixture (raw IEEE bits) and against independent {@link
 * BigDecimal} and IEEE references at the extremes. Definitions are reached by name.
 */
class FloatingDefinitionsTest {

  private static final Map<String, String> COMPARISONS =
      Map.of(
          "EQUALS", "equals",
          "NOT_EQUALS", "notEquals",
          "LESS_THAN", "lessThan",
          "LESS_THAN_EQUALS", "lessThanEquals",
          "GREATER_THAN", "greaterThan",
          "GREATER_THAN_EQUALS", "greaterThanEquals");

  private static final Map<String, String> ARITHMETIC =
      Map.of(
          "ADD", "add",
          "SUBTRACT", "subtract",
          "MULTIPLY", "multiply",
          "DIVIDE", "divide",
          "MODULO", "modulo");

  /** Integer cast targets: native name, definition suffix, bit width, signedness. */
  private record Target(String name, String suffix, int bits, boolean signed) {}

  private static final List<Target> TARGETS =
      List.of(
          new Target("INT64", "Int64", 64, true),
          new Target("INT32", "Int32", 32, true),
          new Target("INT16", "Int16", 16, true),
          new Target("INT8", "Int8", 8, true),
          new Target("UINT64", "UInt64", 64, false),
          new Target("UINT32", "UInt32", 32, false),
          new Target("UINT16", "UInt16", 16, false),
          new Target("UINT8", "UInt8", 8, false));

  /**
   * Native results where they are IEEE, and the IEEE result where native's negated {@code <} and
   * {@code <=} make a NaN operand true (the {@code beyond-native} records).
   */
  @Test
  void comparisonsEqualTheNativeFixtureOrItsIeeeDivergence() throws Exception {
    int checked = 0;
    for (String[] record : ExpressionCases.records("float-compare")) {
      String type = record[0];
      String operator = record[1];
      if (ExpressionCases.isNull(record[2]) || ExpressionCases.isNull(record[3])) {
        assertTrue(ExpressionCases.isNull(record[4]));
        continue;
      }
      assertEquals(
          Boolean.valueOf(record[4]),
          compare(type, operator, record[2], record[3]),
          type + " " + operator + " " + record[2] + " " + record[3]);
      checked++;
    }
    assertTrue(checked > 1000);
    int diverged = 0;
    for (String[] record : ExpressionCases.records("float-compare-beyond-native")) {
      String type = record[0];
      String operator = record[1];
      String what = type + " " + operator + " " + record[2] + " " + record[3];
      assertTrue(operator.equals("LESS_THAN") || operator.equals("LESS_THAN_EQUALS"), what);
      assertTrue(isNaN(value(type, record[2])) || isNaN(value(type, record[3])), what);
      assertEquals("true", record[4], what);
      assertEquals(Boolean.valueOf(record[5]), compare(type, operator, record[2], record[3]), what);
      assertFalse(Boolean.valueOf(record[5]), what);
      diverged++;
    }
    assertTrue(diverged > 100, "beyond-native NaN records: " + diverged);
  }

  private static boolean isNaN(Object value) {
    return value instanceof Float f ? Float.isNaN(f) : Double.isNaN((Double) value);
  }

  private static Object compare(String type, String operator, String left, String right)
      throws Exception {
    return call(
        ComparisonDefinitions.class,
        COMPARISONS.get(operator) + suffix(type),
        primitive(type),
        value(type, left),
        value(type, right));
  }

  @Test
  void arithmeticEqualsTheNativeBits() throws Exception {
    int checked = 0;
    for (String[] record : ExpressionCases.records("float-arith")) {
      String type = record[0];
      if (ExpressionCases.isNull(record[2]) || ExpressionCases.isNull(record[3])) {
        assertTrue(ExpressionCases.isNull(record[4]));
        continue;
      }
      Object result =
          call(
              ArithmeticDefinitions.class,
              ARITHMETIC.get(record[1]) + suffix(type),
              primitive(type),
              value(type, record[2]),
              value(type, record[3]));
      assertEquals(
          record[4],
          bits(type, result),
          type + " " + record[1] + " " + record[2] + " " + record[3]);
      checked++;
    }
    for (String[] record : ExpressionCases.records("float-negate")) {
      if (ExpressionCases.isNull(record[1])) {
        continue;
      }
      Object result =
          call(
              ArithmeticDefinitions.class,
              "negate" + suffix(record[0]),
              primitive(record[0]),
              value(record[0], record[1]));
      assertEquals(record[2], bits(record[0], result), "negate " + record[1]);
      checked++;
    }
    assertTrue(checked > 600);
  }

  /**
   * {@code ^} equals glibc's {@code pow} bit for bit on every special case and NaN of the fixture.
   * Finite results come from {@code StrictMath.pow}, which differs from glibc by one ulp on exactly
   * these fixture pairs; every other pair is bit-exact.
   */
  @Test
  void powerEqualsTheNativeBits() {
    List<String> ulpDifferences = new ArrayList<>();
    for (String[] record : ExpressionCases.records("float-power")) {
      if (ExpressionCases.isNull(record[1]) || ExpressionCases.isNull(record[2])) {
        assertTrue(ExpressionCases.isNull(record[3]));
        continue;
      }
      double left = asDouble(record[0], record[1]);
      double right = asDouble(record[0], record[2]);
      double result = ArithmeticDefinitions.powerDouble(left, right);
      String got = bits("DOUBLE", result);
      if (got.equals(record[3])) {
        continue;
      }
      double expected = Double.longBitsToDouble(Long.parseUnsignedLong(record[3], 16));
      String what = left + " ^ " + right + ": native " + record[3] + ", got " + got;
      assertTrue(
          Double.isFinite(result) && Math.abs(result - expected) == Math.ulp(expected), what);
      ulpDifferences.add(left + " ^ " + right);
    }
    assertEquals(
        List.of(
            "1.401298464324817E-45 ^ -0.5",
            "1.401298464324817E-45 ^ 1.5",
            "1.401298464324817E-45 ^ -2.5",
            "0.5 ^ -0.5",
            "0.5 ^ 1.5",
            "0.5 ^ -2.5",
            "127.5999984741211 ^ -2.5",
            "127.6 ^ 127.6",
            "0.1 ^ 127.6"),
        ulpDifferences.stream().distinct().toList());
  }

  @Test
  void castsEqualTheNativeFixture() throws Exception {
    int checked = 0;
    for (String kind :
        List.of(
            "float-cast",
            "float-cast-error",
            "float-cast-beyond-native",
            "float-cast-error-beyond-native")) {
      for (String[] record : ExpressionCases.records(kind)) {
        String source = record[0];
        String target = record[1];
        if (ExpressionCases.isNull(record[2])) {
          continue;
        }
        Object input = value(source, record[2]);
        if (target.equals("FLOAT") || target.equals("DOUBLE")) {
          Object result =
              call(
                  CastDefinitions.class,
                  "cast" + suffix(source) + "To" + suffix(target),
                  primitive(source),
                  input);
          assertEquals(record[3], bits(target, result), source + " " + record[2] + " -> " + target);
        } else {
          Target width = target(target);
          ErrorSink sink = new ErrorSink();
          Method method =
              CastDefinitions.class.getMethod(
                  "cast" + suffix(source) + "To" + width.suffix(),
                  primitive(source),
                  ErrorSink.class);
          Object result = method.invoke(null, input, sink);
          String what = source + " " + record[2] + " -> " + target;
          if (kind.equals("float-cast")) {
            assertFalse(sink.takeFailure(), what);
            assertEquals(new BigInteger(record[3]), unsigned(width, result), what);
          } else if (kind.equals("float-cast-error-beyond-native")) {
            // Native fails before rounding; the rounded value fits.
            assertFalse(sink.takeFailure(), what);
            assertEquals(new BigInteger(record[4]), unsigned(width, result), what);
          } else {
            // A beyond-native value fails with the message native gives a value out of range.
            assertTrue(sink.takeFailure(), what);
            FunctionValueException failure =
                (FunctionValueException)
                    CastDefinitions.class
                        .getMethod(
                            "cast" + suffix(source) + "To" + width.suffix() + "Failure",
                            primitive(source))
                        .invoke(null, input);
            if (kind.equals("float-cast-error")) {
              assertSameOutcome(record[3], failure.nativeMessage(), what);
            } else {
              String expected =
                  "Overflow exception: Value "
                      + FloatingText.fixed(asDouble(source, record[2]))
                      + " is not within "
                      + (target.equals("SERIAL") ? "INT64" : target)
                      + " range";
              assertEquals(expected, failure.nativeMessage(), what);
            }
          }
        }
        checked++;
      }
    }
    for (String[] record : ExpressionCases.records("int-to-float-cast")) {
      if (ExpressionCases.isNull(record[2])) {
        continue;
      }
      Target width = target(record[0]);
      Object input =
          width.signed()
              ? box(width, new BigInteger(record[2]))
              : box(width, new BigInteger(record[2]));
      Object result =
          call(
              CastDefinitions.class,
              "cast" + width.suffix() + "To" + suffix(record[1]),
              primitive(width),
              input);
      assertEquals(record[3], bits(record[1], result), record[0] + " " + record[2]);
      checked++;
    }
    assertTrue(checked > 1000);
  }

  /**
   * Half-even rounding, then the range check of the rounded value (native checks the unrounded
   * value first).
   */
  @Test
  void floatingToIntegerCastsMatchABigDecimalReference() throws Exception {
    double[] values = {
      0.5,
      1.5,
      2.5,
      -2.5,
      -0.5,
      -0.4,
      127.4,
      127.5,
      127.6,
      -128.4,
      -128.5,
      -128.6,
      -0.6,
      -32768.5,
      -32768.6,
      -2147483648.5,
      -2147483648.6,
      255.5,
      65535.5,
      2147483647.5,
      4294967295.5,
      9.223372036854775E18,
      9.223372036854776E18,
      1.8446744073709550E19,
      1.8446744073709552E19,
      -9.223372036854775808E18,
      Double.MIN_VALUE,
      -0.0,
      Double.NaN,
      Double.POSITIVE_INFINITY,
      Double.NEGATIVE_INFINITY,
      Double.MAX_VALUE
    };
    for (Target width : TARGETS) {
      BigDecimal min =
          width.signed()
              ? new BigDecimal(BigInteger.ONE.shiftLeft(width.bits() - 1).negate())
              : BigDecimal.ZERO;
      BigDecimal max =
          new BigDecimal(
              BigInteger.ONE.shiftLeft(width.signed() ? width.bits() - 1 : width.bits()));
      for (double value : values) {
        boolean finite = Double.isFinite(value);
        BigDecimal exact = finite ? new BigDecimal(value) : null;
        BigDecimal rounded = finite ? exact.setScale(0, RoundingMode.HALF_EVEN) : null;
        boolean fails = !finite || rounded.compareTo(min) < 0 || rounded.compareTo(max) >= 0;
        ErrorSink sink = new ErrorSink();
        Object result =
            CastDefinitions.class
                .getMethod("castDoubleTo" + width.suffix(), double.class, ErrorSink.class)
                .invoke(null, value, sink);
        String what = value + " -> " + width.name();
        assertEquals(fails, sink.takeFailure(), what);
        if (!fails) {
          assertEquals(rounded.toBigIntegerExact(), unsigned(width, result), what);
        }
      }
    }
  }

  @Test
  void specialValuesFollowIeee() {
    // IEEE, not native's negated < and <=.
    assertFalse(ComparisonDefinitions.lessThanDouble(Double.NaN, 1.0));
    assertFalse(ComparisonDefinitions.lessThanDouble(1.0, Double.NaN));
    assertFalse(ComparisonDefinitions.lessThanEqualsDouble(Double.NaN, Double.NaN));
    assertFalse(ComparisonDefinitions.lessThanFloat(1.0f, Float.NaN));
    assertFalse(ComparisonDefinitions.lessThanEqualsFloat(Float.NaN, 1.0f));
    assertFalse(ComparisonDefinitions.equalsFloat(Float.NaN, Float.NaN));
    assertTrue(ComparisonDefinitions.notEqualsFloat(Float.NaN, 1.0f));
    assertTrue(ComparisonDefinitions.notEqualsDouble(Double.NaN, Double.NaN));
    assertTrue(ComparisonDefinitions.lessThanEqualsDouble(-0.0, 0.0));
    assertFalse(ComparisonDefinitions.greaterThanEqualsDouble(Double.NaN, 1.0));
    assertTrue(ComparisonDefinitions.equalsDouble(-0.0, 0.0));
    assertFalse(ComparisonDefinitions.lessThanDouble(-0.0, 0.0));
    assertEquals(
        Double.POSITIVE_INFINITY, ArithmeticDefinitions.multiplyDouble(Double.MAX_VALUE, 2.0));
    assertEquals(
        Float.POSITIVE_INFINITY, ArithmeticDefinitions.addFloat(Float.MAX_VALUE, Float.MAX_VALUE));
    assertEquals(
        Double.doubleToRawLongBits(-0.0),
        Double.doubleToRawLongBits(ArithmeticDefinitions.negateDouble(0.0)));
    assertTrue(Double.isNaN(ArithmeticDefinitions.moduloDouble(5.5, 0.0)));
    assertEquals(16777216.0f, CastDefinitions.castInt64ToFloat(16777217L));
    assertEquals(1.8446744073709552E19, CastDefinitions.castUInt64ToDouble(-1L));
    assertEquals(9007199254740992.0, CastDefinitions.castInt64ToDouble(9007199254740993L));
    assertEquals(Float.POSITIVE_INFINITY, CastDefinitions.castDoubleToFloat(1e300));
  }

  /**
   * The order key sorts in the total order of {@link Double#compare} ({@code beyond-native}): -inf,
   * negatives, -0.0, 0.0, positives, +inf, then every NaN as one value. Native's key put -0.0 first
   * and -NaN among the negatives.
   */
  @Test
  void orderKeysSortInTheTotalOrder() {
    double[] ascending = {
      Double.NEGATIVE_INFINITY,
      -Double.MAX_VALUE,
      -1.5,
      -Double.MIN_VALUE,
      -0.0,
      0.0,
      Double.MIN_VALUE,
      1.5,
      Double.MAX_VALUE,
      Double.POSITIVE_INFINITY,
      Double.longBitsToDouble(0x7ff8000000000000L)
    };
    for (int i = 1; i < ascending.length; i++) {
      long previous = OrderKeyDefinitions.normalizeDouble(ascending[i - 1], 0);
      long current = OrderKeyDefinitions.normalizeDouble(ascending[i], 0);
      assertTrue(
          Long.compareUnsigned(previous, current) < 0, ascending[i - 1] + " < " + ascending[i]);
      assertTrue(
          Long.compareUnsigned(
                  OrderKeyDefinitions.normalizeDouble(ascending[i - 1], -1L),
                  OrderKeyDefinitions.normalizeDouble(ascending[i], -1L))
              > 0);
    }
    long nan = OrderKeyDefinitions.normalizeDouble(Double.NaN, 0);
    for (long bits : new long[] {0xfff8000000000000L, 0x7ff0000000000001L, 0xffffffffffffffffL}) {
      assertEquals(nan, OrderKeyDefinitions.normalizeDouble(Double.longBitsToDouble(bits), 0));
    }
    float[] floats = {
      Float.NEGATIVE_INFINITY,
      -Float.MAX_VALUE,
      -1.5f,
      -Float.MIN_VALUE,
      -0.0f,
      0.0f,
      Float.MIN_VALUE,
      1.5f,
      Float.MAX_VALUE,
      Float.POSITIVE_INFINITY,
      Float.intBitsToFloat(0x7fc00000)
    };
    for (int i = 1; i < floats.length; i++) {
      assertTrue(
          Integer.compareUnsigned(
                  OrderKeyDefinitions.normalizeFloat(floats[i - 1], 0),
                  OrderKeyDefinitions.normalizeFloat(floats[i], 0))
              < 0,
          floats[i - 1] + " < " + floats[i]);
    }
    int floatNaN = OrderKeyDefinitions.normalizeFloat(Float.NaN, 0);
    for (int bits : new int[] {0xffc00000, 0x7f800001, 0xffffffff}) {
      assertEquals(floatNaN, OrderKeyDefinitions.normalizeFloat(Float.intBitsToFloat(bits), 0));
    }
    assertEquals(0x000fffffffffffffL, OrderKeyDefinitions.normalizeDouble(-1.0 / 0.0, 0));
  }

  @Test
  void nativeFixedText() {
    assertEquals("1.500000", FloatingText.fixed(1.5));
    assertEquals("-0.000000", FloatingText.fixed(-0.0));
    assertEquals("-0.000000", FloatingText.fixed(-1e-9));
    assertEquals("-nan", FloatingText.fixed(Double.longBitsToDouble(0xfff8000000000000L)));
    assertEquals("inf", FloatingText.fixed(Double.POSITIVE_INFINITY));
    assertEquals("0.000000", FloatingText.fixed(5e-7));
    assertEquals("127.600000", FloatingText.fixed(127.6));
  }

  private static Object call(Class<?> owner, String name, Class<?> type, Object... arguments)
      throws Exception {
    Class<?>[] parameters = new Class<?>[arguments.length];
    java.util.Arrays.fill(parameters, type);
    try {
      return owner.getMethod(name, parameters).invoke(null, arguments);
    } catch (InvocationTargetException e) {
      throw new AssertionError(name, e.getCause());
    }
  }

  private static String suffix(String type) {
    return type.equals("DOUBLE") ? "Double" : "Float";
  }

  private static Class<?> primitive(String type) {
    return type.equals("DOUBLE") ? double.class : float.class;
  }

  private static Class<?> primitive(Target width) {
    return switch (width.bits()) {
      case 64 -> long.class;
      case 32 -> int.class;
      case 16 -> short.class;
      default -> byte.class;
    };
  }

  private static Object value(String type, String bits) {
    long raw = Long.parseUnsignedLong(bits, 16);
    return type.equals("DOUBLE")
        ? Double.longBitsToDouble(raw)
        : (Object) Float.intBitsToFloat((int) raw);
  }

  private static double asDouble(String type, String bits) {
    return ((Number) value(type, bits)).doubleValue();
  }

  private static String bits(String type, Object value) {
    return type.equals("DOUBLE")
        ? String.format("%016x", Double.doubleToRawLongBits((Double) value))
        : String.format("%08x", Float.floatToRawIntBits((Float) value));
  }

  private static Target target(String name) {
    String physical = name.equals("SERIAL") ? "INT64" : name;
    for (Target target : TARGETS) {
      if (target.name().equals(physical)) {
        return target;
      }
    }
    throw new AssertionError(name);
  }

  private static Object box(Target width, BigInteger value) {
    long raw = value.longValue();
    return switch (width.bits()) {
      case 64 -> raw;
      case 32 -> (int) raw;
      case 16 -> (short) raw;
      default -> (byte) raw;
    };
  }

  private static BigInteger unsigned(Target width, Object value) {
    long raw = ((Number) value).longValue();
    if (width.signed()) {
      return BigInteger.valueOf(raw);
    }
    long masked = width.bits() == 64 ? raw : raw & ((1L << width.bits()) - 1);
    return new BigInteger(Long.toUnsignedString(masked));
  }
}
