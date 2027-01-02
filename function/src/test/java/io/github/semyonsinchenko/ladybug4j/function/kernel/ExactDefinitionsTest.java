package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The {@code INT128}, {@code UINT128} and decimal definitions, against every {@code exact-*} record
 * of the native expression fixture and against independent {@link BigInteger} and {@link
 * BigDecimal} references. Definitions are reached by name, as the kernel descriptors name them; a
 * 128-bit result is read from its {@code Low} and {@code High} definitions.
 */
class ExactDefinitionsTest {

  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);
  private static final BigInteger INT128_MIN = BigInteger.ONE.shiftLeft(127).negate();
  private static final BigInteger INT128_MAX =
      BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
  private static final Pattern DECIMAL = Pattern.compile("DECIMAL\\((\\d+), (\\d+)\\)");

  private static final Map<String, String> OPERATORS =
      Map.of(
          "EQUALS", "equals",
          "NOT_EQUALS", "notEquals",
          "LESS_THAN", "lessThan",
          "LESS_THAN_EQUALS", "lessThanEquals",
          "GREATER_THAN", "greaterThan",
          "GREATER_THAN_EQUALS", "greaterThanEquals",
          "ADD", "add",
          "SUBTRACT", "subtract",
          "MULTIPLY", "multiply",
          "DIVIDE", "divide");

  private static final Map<String, Method> METHODS = new HashMap<>();

  static {
    for (Class<?> owner :
        List.of(
            Int128Definitions.class,
            DecimalDefinitions.class,
            ArithmeticDefinitions.class,
            ComparisonDefinitions.class,
            HashDefinitions.class)) {
      for (Method method : owner.getMethods()) {
        METHODS.put(owner.getSimpleName() + "." + method.getName(), method);
      }
    }
  }

  /** A typed value: the logical type text and the exact integer, scaled for decimals. */
  private record Typed(String type, BigInteger value) {}

  /** A definition's outcome: the result text, or the failure's native message. */
  private record Outcome(String text, String failure) {
    static Outcome value(String text) {
      return new Outcome(text, null);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The native fixture

  @Test
  void comparisonsEqualTheNativeFixture() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("exact-compare")) {
      String type = record[0];
      if (ExpressionCases.isNull(record[2]) || ExpressionCases.isNull(record[3])) {
        assertTrue(ExpressionCases.isNull(record[4]));
        continue;
      }
      Typed left = parse(type, record[2]);
      Typed right = parse(type, record[3]);
      String operator = OPERATORS.get(record[1]);
      Object result;
      if (bits(type) == 128) {
        boolean ordering = !operator.equals("equals") && !operator.equals("notEquals");
        String suffix = type.equals("UINT128") && ordering ? "UInt128" : "Int128";
        result = call("Int128Definitions." + operator + suffix, args(left, right));
      } else {
        result =
            call("ComparisonDefinitions." + operator + physicalSuffix(type), args(left, right));
      }
      assertEquals(Boolean.valueOf(record[4]), result, String.join(" ", record));
      checked++;
    }
    assertTrue(checked > 2500, "checked " + checked);
  }

  @Test
  void arithmeticEqualsTheNativeFixture() {
    int checked = 0;
    for (String kind : List.of("exact-arith", "exact-arith-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        if (ExpressionCases.isNull(record[3]) || ExpressionCases.isNull(record[4])) {
          assertTrue(ExpressionCases.isNull(record[5]));
          continue;
        }
        Outcome outcome = arithmetic(record[0], record[1], record[2], record[3], record[4]);
        assertOutcome(record[5], kind.endsWith("-error"), outcome, String.join(" ", record));
        checked++;
      }
    }
    for (String kind : List.of("exact-arith-beyond-native", "exact-arith-error-beyond-native")) {
      for (String[] record : ExpressionCases.records(kind)) {
        Outcome outcome = arithmetic(record[0], record[1], record[2], record[3], record[4]);
        assertBeyondNative(record[6], outcome, String.join(" ", record));
        checked++;
      }
    }
    assertTrue(checked > 1800, "checked " + checked);
    // INT128_MIN results that native rejects are answers.
    assertTrue(ExpressionCases.records("exact-arith-error-beyond-native").size() > 20);
  }

  @Test
  void negationEqualsTheNativeFixture() {
    for (String kind : List.of("exact-negate", "exact-negate-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        if (ExpressionCases.isNull(record[1])) {
          continue;
        }
        Typed operand = parse(record[0], record[1]);
        Outcome outcome =
            bits(record[0]) == 128
                ? wide(
                    "Int128Definitions.negate" + suffix128(record[0]),
                    record[0],
                    args(operand),
                    record[0].equals("INT128"))
                : narrow(
                    "ArithmeticDefinitions.negate" + arithmeticSuffix(record[0]),
                    record[0],
                    args(operand));
        assertOutcome(record[2], kind.endsWith("-error"), outcome, String.join(" ", record));
      }
    }
    // Native wraps a non-zero UINT128; Ladybug4j fails as 0 - v.
    List<String[]> beyond = ExpressionCases.records("exact-negate-beyond-native");
    assertFalse(beyond.isEmpty());
    for (String[] record : beyond) {
      Outcome outcome =
          wide(
              "Int128Definitions.negateUInt128",
              "UINT128",
              args(parse("UINT128", record[1])),
              true);
      assertEquals(record[3], outcome.failure(), String.join(" ", record));
    }
  }

  @Test
  void castsEqualTheNativeFixture() {
    int checked = 0;
    for (String kind : List.of("exact-cast", "exact-cast-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        if (ExpressionCases.isNull(record[2])) {
          assertTrue(ExpressionCases.isNull(record[3]));
          continue;
        }
        Outcome outcome = cast(record[0], record[1], record[2]);
        assertOutcome(record[3], kind.endsWith("-error"), outcome, String.join(" ", record));
        checked++;
      }
    }
    for (String kind : List.of("exact-cast-beyond-native", "exact-cast-error-beyond-native")) {
      for (String[] record : ExpressionCases.records(kind)) {
        Outcome outcome = cast(record[0], record[1], record[2]);
        assertBeyondNative(record[4], outcome, String.join(" ", record));
        checked++;
      }
    }
    assertTrue(checked > 4000, "checked " + checked);
  }

  /**
   * A product capped at precision 38 is exact below 10^38 and fails with the multiplication message
   * at or above it, past the INT128 range included, in both operand orders.
   */
  @Test
  void cappedProductsAreChecked() {
    BigInteger bound = BigInteger.TEN.pow(38);
    BigInteger[] wides = {
      BigInteger.ZERO,
      BigInteger.TEN.pow(37),
      bound.subtract(BigInteger.ONE),
      BigInteger.TEN.pow(34).add(BigInteger.valueOf(7)),
      INT128_MAX,
      INT128_MIN
    };
    long[] narrows = {0, 1, -1, 9, 10, -10, 9999, -9999, 999_999_999_999_999_999L};
    for (BigInteger wide : wides) {
      for (long narrow : narrows) {
        for (BigInteger value : new BigInteger[] {wide, wide.negate()}) {
          if (value.compareTo(INT128_MIN) < 0 || value.compareTo(INT128_MAX) > 0) {
            continue;
          }
          BigInteger exact = value.multiply(BigInteger.valueOf(narrow));
          boolean fits = exact.abs().compareTo(bound) < 0;
          for (boolean narrowLeft : new boolean[] {true, false}) {
            ErrorSink sink = new ErrorSink();
            long low;
            long high;
            if (narrowLeft) {
              low =
                  DecimalDefinitions.multiplyDecimal64By128To128CappedLow(
                      narrow, low(value), high(value), low(bound), high(bound));
              high =
                  DecimalDefinitions.multiplyDecimal64By128To128CappedHigh(
                      narrow, low(value), high(value), low(bound), high(bound), sink);
            } else {
              low =
                  DecimalDefinitions.multiplyDecimal128By64To128CappedLow(
                      low(value), high(value), narrow, low(bound), high(bound));
              high =
                  DecimalDefinitions.multiplyDecimal128By64To128CappedHigh(
                      low(value), high(value), narrow, low(bound), high(bound), sink);
            }
            String what = value + " * " + narrow;
            assertEquals(!fits, sink.takeFailure(), what);
            if (fits) {
              BigInteger words =
                  BigInteger.valueOf(high)
                      .shiftLeft(64)
                      .add(new BigInteger(Long.toUnsignedString(low)));
              assertEquals(exact, words, what);
            }
          }
        }
      }
    }
    assertEquals(
        "Overflow exception: Decimal Multiplication Result is out of range",
        DecimalDefinitions.multiplyDecimal16By128To128CappedHighFailure((short) 2, 0, 0, 0, 0)
            .nativeMessage());
  }

  @Test
  void hashesEqualTheNativeFormula() {
    for (String[] record : ExpressionCases.records("exact-hash")) {
      Typed value = parse(record[0], record[1]);
      long hash =
          bits(record[0]) == 128
              ? HashDefinitions.hashInt128(low(value.value()), high(value.value()))
              : HashDefinitions.hashInteger(value.value().longValueExact());
      assertEquals(record[2], HexFormat.of().toHexDigits(hash), String.join(" ", record));
    }
    // A DECIMAL(4, 2) key hashes as the INT16 value it stores.
    assertEquals(HashDefinitions.hashInteger(-1), HashDefinitions.hashInteger((short) -1));
  }

  // ---------------------------------------------------------------------------------------------
  // Spec scenarios and references

  /** kernel-emitter "Decimal cast companion". */
  @Test
  void decimalCastCompanion() {
    ErrorSink sink = new ErrorSink();
    DecimalDefinitions.upscaleDecimal32ToDecimal16(10000, 1, 10_000, 1, sink);
    assertTrue(sink.takeFailure());
    FunctionValueException failure =
        DecimalDefinitions.upscaleDecimal32ToDecimal16Failure(10000, 1, 10_000, 1);
    assertEquals(
        "Overflow exception: Decimal Cast Failed: input 1000.0 is not in range of DECIMAL(4, 1)",
        failure.nativeMessage());
  }

  /** kernel-emitter "Decimal definitions are scale-generic". */
  @Test
  void decimalDefinitionsAreScaleGeneric() {
    ErrorSink sink = new ErrorSink();
    // One INT64 addition serves DECIMAL(10, 2) and DECIMAL(18, 0) through its bound argument.
    assertEquals(
        99_999_999_99L, DecimalDefinitions.addDecimal64(99_999_999_98L, 1, 10_000_000_000L, sink));
    assertFalse(sink.takeFailure());
    DecimalDefinitions.addDecimal64(99_999_999_99L, 1, 10_000_000_000L, sink);
    assertTrue(sink.takeFailure());
    assertEquals(
        10_000_000_000L,
        DecimalDefinitions.addDecimal64(99_999_999_99L, 1, 1_000_000_000_000_000_000L, sink));
    assertFalse(sink.takeFailure());
    // One cast serves every scale pair through its factor: 1.25 as DECIMAL(3, 2) to scale 1 and
    // 1.2500 as DECIMAL(5, 4) to scale 3.
    assertEquals(
        13,
        DecimalDefinitions.downscaleDecimal16ToDecimal16(
            (short) 125, 10, 1000, 2, DivisorMagic.magic(10), DivisorMagic.shift(10), sink));
    assertEquals(
        1250,
        DecimalDefinitions.downscaleDecimal16ToDecimal16(
            (short) 12500, 10, 10_000, 4, DivisorMagic.magic(10), DivisorMagic.shift(10), sink));
    assertFalse(sink.takeFailure());
    for (Method method : DecimalDefinitions.class.getMethods()) {
      assertFalse(
          method.getName().matches(".*Decimal\\d+_\\d+.*|.*Scale\\d.*|.*Precision.*"),
          method.getName());
    }
  }

  /** kernel-emitter "Words agree with the reference", over seeded operands. */
  @Test
  void wordsAgreeWithTheReference() {
    SplittableRandom random = new SplittableRandom(123);
    List<BigInteger> values = new ArrayList<>();
    for (String text :
        List.of(
            "0",
            "1",
            "-1",
            "2",
            "-7",
            "18446744073709551615",
            "18446744073709551616",
            "-18446744073709551616",
            "9223372036854775807",
            "-9223372036854775808",
            "170141183460469231731687303715884105727",
            "-170141183460469231731687303715884105728",
            "99999999999999999999999999999999999999")) {
      values.add(new BigInteger(text));
    }
    for (int i = 0; i < 120; i++) {
      BigInteger value =
          new BigInteger(1 + random.nextInt(127), new java.util.Random(random.nextLong()));
      values.add(random.nextBoolean() ? value : value.negate());
    }
    for (BigInteger left : values) {
      for (BigInteger right : values) {
        for (String operator : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "MODULO")) {
          String text = operator + " " + left + " " + right;
          Outcome signed =
              arithmetic("INT128", "INT128", operator, left.toString(), right.toString());
          BigInteger expected = signedReference(operator, left, right);
          assertEquals(expected == null ? null : expected.toString(), signed.text(), text);
          BigInteger unsignedLeft = left.mod(TWO_128);
          BigInteger unsignedRight = right.mod(TWO_128);
          Outcome unsigned =
              arithmetic(
                  "UINT128",
                  "UINT128",
                  operator,
                  unsignedLeft.toString(),
                  unsignedRight.toString());
          BigInteger unsignedExpected = unsignedReference(operator, unsignedLeft, unsignedRight);
          assertEquals(
              unsignedExpected == null ? null : unsignedExpected.toString(),
              unsigned.text(),
              "unsigned " + text);
        }
      }
      for (String target :
          List.of("INT64", "INT32", "INT8", "UINT64", "UINT16", "UINT128", "DECIMAL(38, 0)")) {
        Outcome outcome = cast("INT128", target, left.toString());
        BigInteger[] range = range(target);
        boolean fits = left.compareTo(range[0]) >= 0 && left.compareTo(range[1]) <= 0;
        assertEquals(fits ? left.toString() : null, outcome.text(), left + " -> " + target);
      }
    }
  }

  @Test
  void decimalCastsRoundHalfAwayFromZero() {
    // scalar-engine "Rounding half away from zero".
    assertEquals("123.13", cast("DECIMAL(6, 3)", "DECIMAL(5, 2)", "123.125").text());
    assertEquals("-123.13", cast("DECIMAL(6, 3)", "DECIMAL(5, 2)", "-123.125").text());
    assertEquals("0.01", cast("DECIMAL(6, 3)", "DECIMAL(5, 2)", "0.005").text());
    assertEquals("3", cast("DECIMAL(3, 1)", "INT8", "2.5").text());
    assertEquals("-3", cast("DECIMAL(3, 1)", "INT8", "-2.5").text());
    // scalar-engine "Range failures".
    assertEquals(
        "Overflow exception: To Decimal Cast Failed: 1000 is not in DECIMAL(4, 1) range",
        cast("INT64", "DECIMAL(4, 1)", "1000").failure());
    assertEquals(
        "Overflow exception: Cast Failed: 200.0 is not in INT8 range",
        cast("DECIMAL(4, 1)", "INT8", "200.0").failure());
    // A 128-bit rescale fails on its multiplication, as native's int128_t does.
    assertEquals(
        "Overflow exception: INT128 is out of range: cannot multiply.",
        cast("DECIMAL(38, 0)", "DECIMAL(38, 10)", "10000000000000000000000000000000000000")
            .failure());
    // Every decimal reference against BigDecimal, over the decimal widths.
    SplittableRandom random = new SplittableRandom(7);
    String[] types = {
      "DECIMAL(4, 2)",
      "DECIMAL(9, 3)",
      "DECIMAL(18, 4)",
      "DECIMAL(38, 10)",
      "DECIMAL(3, 0)",
      "DECIMAL(20, 19)"
    };
    for (int i = 0; i < 4000; i++) {
      String source = types[random.nextInt(types.length)];
      String target = types[random.nextInt(types.length)];
      int[] sourceType = decimal(source);
      int[] targetType = decimal(target);
      BigInteger unscaled =
          new BigInteger(1 + random.nextInt(126), new java.util.Random(random.nextLong()))
              .mod(BigInteger.TEN.pow(sourceType[0]));
      BigDecimal value =
          new BigDecimal(random.nextBoolean() ? unscaled : unscaled.negate(), sourceType[1]);
      BigDecimal rounded = value.setScale(targetType[1], RoundingMode.HALF_UP);
      boolean fits = rounded.unscaledValue().abs().compareTo(BigInteger.TEN.pow(targetType[0])) < 0;
      Outcome outcome = cast(source, target, value.toPlainString());
      assertEquals(fits ? rounded.toPlainString() : null, outcome.text(), value + " -> " + target);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Dispatch by name, as the kernel descriptors do

  private static Outcome arithmetic(
      String leftType, String rightType, String operator, String leftText, String rightText) {
    Typed left = parse(leftType, leftText);
    Typed right = parse(rightType, rightText);
    String op = operator.equals("MODULO") ? "modulo" : OPERATORS.get(operator);
    if (decimal(leftType) == null) {
      String suffix = suffix128(leftType);
      return wide("Int128Definitions." + op + suffix, leftType, args(left, right), true);
    }
    int[] l = decimal(leftType);
    int[] r = decimal(rightType);
    String resultType = decimalResultType(operator, l, r);
    int[] result = decimal(resultType);
    if (operator.equals("MULTIPLY")) {
      String name =
          "DecimalDefinitions.multiply"
              + decimalSuffix(leftType)
              + "By"
              + decimalSuffix(rightType).substring(7)
              + "To"
              + decimalSuffix(resultType).substring(7);
      return bits(resultType) == 128
          ? wide(name, resultType, args(left, right), false)
          : narrow(name, resultType, args(left, right));
    }
    // +, - and % take both operands cast to the result type, which only widens their scale.
    Typed castLeft =
        new Typed(resultType, left.value().multiply(BigInteger.TEN.pow(result[1] - l[1])));
    Typed castRight =
        new Typed(resultType, right.value().multiply(BigInteger.TEN.pow(result[1] - r[1])));
    if (operator.equals("MODULO")) {
      return bits(resultType) == 128
          ? wide("Int128Definitions.moduloInt128", resultType, args(castLeft, castRight), true)
          : narrow(
              "ArithmeticDefinitions.modulo" + arithmeticSuffix(resultType),
              resultType,
              args(castLeft, castRight));
    }
    List<Object> arguments = args(castLeft, castRight);
    arguments.addAll(constant(BigInteger.TEN.pow(result[0]), bits(resultType) == 128));
    String name = "DecimalDefinitions." + op + decimalSuffix(resultType);
    return bits(resultType) == 128
        ? wide(name, resultType, arguments, true)
        : narrow(name, resultType, arguments);
  }

  private static Outcome cast(String source, String target, String text) {
    Typed value = parse(source, text);
    int[] sourceDecimal = decimal(source);
    int[] targetDecimal = decimal(target);
    boolean wideTarget = bits(target) == 128;
    List<Object> arguments = args(value);
    String name;
    if (targetDecimal != null && sourceDecimal != null) {
      boolean up = targetDecimal[1] >= sourceDecimal[1];
      int shift = Math.abs(targetDecimal[1] - sourceDecimal[1]);
      arguments.addAll(constant(BigInteger.TEN.pow(shift), bits(source) == 128 || wideTarget));
      arguments.addAll(constant(BigInteger.TEN.pow(targetDecimal[0]), wideTarget));
      arguments.add((long) sourceDecimal[1]);
      if (!up) {
        arguments.addAll(reciprocal(BigInteger.TEN.pow(shift), bits(source) == 128 || wideTarget));
      }
      name =
          "DecimalDefinitions."
              + (up ? "upscale" : "downscale")
              + decimalSuffix(source)
              + "To"
              + decimalSuffix(target);
    } else if (targetDecimal != null) {
      arguments.addAll(constant(BigInteger.TEN.pow(targetDecimal[1]), wideTarget));
      arguments.addAll(constant(BigInteger.TEN.pow(targetDecimal[0]), wideTarget));
      name = "DecimalDefinitions.cast" + typeSuffix(source) + "To" + decimalSuffix(target);
    } else if (sourceDecimal != null) {
      arguments.addAll(constant(BigInteger.TEN.pow(sourceDecimal[1]), bits(source) == 128));
      if (!target.equals("DOUBLE") && !target.equals("FLOAT")) {
        arguments.addAll(reciprocal(BigInteger.TEN.pow(sourceDecimal[1]), bits(source) == 128));
      }
      name = "DecimalDefinitions.cast" + decimalSuffix(source) + "To" + typeSuffix(target);
    } else {
      name = "Int128Definitions.cast" + typeSuffix(source) + "To" + typeSuffix(target);
    }
    return wideTarget ? wide(name, target, arguments, false) : narrow(name, target, arguments);
  }

  /** Calls a single definition, with a sink when it takes one, and renders its result. */
  private static Outcome narrow(String name, String resultType, List<Object> arguments) {
    Method method = method(name);
    ErrorSink sink = new ErrorSink();
    List<Object> all = new ArrayList<>(arguments);
    boolean fallible = method.getParameterCount() == arguments.size() + 1;
    if (fallible) {
      all.add(sink);
    }
    Object result = invoke(method, all);
    if (sink.takeFailure()) {
      return failure(name, arguments);
    }
    return Outcome.value(render(resultType, result));
  }

  /**
   * Calls a {@code Low}/{@code High} pair; the failure belongs to the high word. {@code anySink}
   * also accepts a sink on the low word's definition, which no definition takes.
   */
  private static Outcome wide(
      String name, String resultType, List<Object> arguments, boolean anySink) {
    if (METHODS.containsKey(name + "Wide")) {
      // A carrying definition: one call returns the high word and carries the low word.
      ErrorSink sink = new ErrorSink();
      List<Object> all = new ArrayList<>(arguments);
      all.add(sink);
      long high = (long) invoke(method(name + "Wide"), all);
      if (sink.takeFailure()) {
        return failure(name + "Wide", arguments);
      }
      return words(resultType, sink.carriedLow(), high);
    }
    Method lowMethod = method(name + "Low");
    assertEquals(arguments.size(), lowMethod.getParameterCount(), name + "Low takes no sink");
    long low = (long) invoke(lowMethod, arguments);
    Method highMethod = method(name + "High");
    ErrorSink sink = new ErrorSink();
    List<Object> all = new ArrayList<>(arguments);
    if (highMethod.getParameterCount() == arguments.size() + 1) {
      all.add(sink);
    }
    long high = (long) invoke(highMethod, all);
    if (sink.takeFailure()) {
      return failure(name + "High", arguments);
    }
    return words(resultType, low, high);
  }

  private static Outcome words(String resultType, long low, long high) {
    BigInteger words =
        BigInteger.valueOf(high).shiftLeft(64).add(new BigInteger(Long.toUnsignedString(low)));
    if (resultType.equals("UINT128")) {
      words = words.mod(TWO_128);
    }
    return Outcome.value(renderInteger(resultType, words));
  }

  private static Outcome failure(String name, List<Object> arguments) {
    Method failure = method(name + "Failure");
    assertNotNull(failure, name + "Failure");
    FunctionValueException exception = (FunctionValueException) invoke(failure, arguments);
    return new Outcome(null, exception.nativeMessage());
  }

  private static Object call(String name, List<Object> arguments) {
    return invoke(method(name), arguments);
  }

  private static Method method(String name) {
    Method method = METHODS.get(name);
    assertNotNull(method, "no definition " + name);
    return method;
  }

  private static Object invoke(Method method, List<Object> arguments) {
    Class<?>[] types = method.getParameterTypes();
    Object[] converted = new Object[arguments.size()];
    for (int i = 0; i < converted.length; i++) {
      converted[i] = convert(arguments.get(i), types[i]);
    }
    try {
      return method.invoke(null, converted);
    } catch (IllegalAccessException | IllegalArgumentException e) {
      throw new AssertionError(method + " " + arguments, e);
    } catch (InvocationTargetException e) {
      throw new AssertionError(method + " threw", e.getCause());
    }
  }

  private static Object convert(Object argument, Class<?> type) {
    if (!(argument instanceof Long value)) {
      return argument;
    }
    if (type == int.class) {
      return (int) (long) value;
    }
    if (type == short.class) {
      return (short) (long) value;
    }
    if (type == byte.class) {
      return (byte) (long) value;
    }
    return value;
  }

  // ---------------------------------------------------------------------------------------------
  // Values

  private static Typed parse(String type, String text) {
    int[] decimal = decimal(type);
    if (decimal != null) {
      return new Typed(type, new BigDecimal(text).setScale(decimal[1]).unscaledValue());
    }
    if (type.equals("DOUBLE") || type.equals("FLOAT")) {
      return new Typed(type, new BigInteger(text, 16));
    }
    return new Typed(type, new BigInteger(text));
  }

  /** The definition arguments of values: words for 128-bit types, else one primitive. */
  private static List<Object> args(Typed... values) {
    List<Object> arguments = new ArrayList<>();
    for (Typed value : values) {
      switch (value.type()) {
        case "DOUBLE" -> arguments.add(Double.longBitsToDouble(value.value().longValue()));
        case "FLOAT" -> arguments.add(Float.intBitsToFloat(value.value().intValue()));
        default -> {
          if (bits(value.type()) == 128) {
            arguments.add(low(value.value()));
            arguments.add(high(value.value()));
          } else {
            arguments.add(value.value().longValue());
          }
        }
      }
    }
    return arguments;
  }

  /** The reciprocal constants of a factor a definition divides by, as the descriptors add them. */
  private static List<Object> reciprocal(BigInteger factor, boolean wide) {
    return wide
        ? new ArrayList<>(
            List.of(
                DivisorMagic.int128Reciprocal(low(factor), high(factor)),
                (long) DivisorMagic.int128Shift(low(factor), high(factor))))
        : new ArrayList<>(
            List.of(
                DivisorMagic.magic(factor.longValueExact()),
                (long) DivisorMagic.shift(factor.longValueExact())));
  }

  private static List<Object> constant(BigInteger value, boolean wide) {
    return wide
        ? new ArrayList<>(List.of(low(value), high(value)))
        : new ArrayList<>(List.of(value.longValueExact()));
  }

  private static String render(String type, Object result) {
    return switch (result) {
      case Boolean b -> b.toString();
      case Double d -> HexFormat.of().toHexDigits(Double.doubleToRawLongBits(d));
      case Float f -> HexFormat.of().toHexDigits(Float.floatToRawIntBits(f));
      case Number n -> {
        long value = n.longValue();
        BigInteger integer =
            type.startsWith("UINT")
                ? BigInteger.valueOf(value)
                    .and(BigInteger.ONE.shiftLeft(bits(type)).subtract(BigInteger.ONE))
                : BigInteger.valueOf(value);
        yield renderInteger(type, integer);
      }
      default -> throw new AssertionError(result);
    };
  }

  private static String renderInteger(String type, BigInteger value) {
    int[] decimal = decimal(type);
    return decimal == null ? value.toString() : new BigDecimal(value, decimal[1]).toPlainString();
  }

  private static void assertOutcome(String expected, boolean error, Outcome outcome, String what) {
    if (error) {
      assertSameOutcome(expected, outcome.failure(), what);
    } else {
      assertEquals(null, outcome.failure(), what);
      assertEquals(expected, outcome.text(), what);
    }
  }

  private static void assertBeyondNative(String expected, Outcome outcome, String what) {
    if (expected.equals("fail")) {
      assertNotNull(outcome.failure(), what);
      assertTrue(outcome.failure().startsWith("Overflow exception: "), what);
    } else {
      assertEquals(expected, outcome.text(), what + " " + outcome.failure());
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Types

  private static int[] decimal(String type) {
    Matcher matcher = DECIMAL.matcher(type);
    return matcher.matches()
        ? new int[] {Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2))}
        : null;
  }

  private static int bits(String type) {
    int[] decimal = decimal(type);
    if (decimal != null) {
      return decimal[0] <= 4 ? 16 : decimal[0] <= 9 ? 32 : decimal[0] <= 18 ? 64 : 128;
    }
    return switch (type) {
      case "INT128", "UINT128" -> 128;
      case "INT64", "UINT64", "DOUBLE" -> 64;
      case "INT32", "UINT32", "FLOAT" -> 32;
      case "INT16", "UINT16" -> 16;
      case "INT8", "UINT8" -> 8;
      default -> throw new AssertionError(type);
    };
  }

  private static String decimalSuffix(String type) {
    return "Decimal" + bits(type);
  }

  private static String suffix128(String type) {
    return type.equals("UINT128") ? "UInt128" : "Int128";
  }

  /** The definition suffix of a non-decimal type, as {@code castInt64ToInt128} reads it. */
  private static String typeSuffix(String type) {
    return switch (type) {
      case "INT128" -> "Int128";
      case "UINT128" -> "UInt128";
      case "DOUBLE" -> "Double";
      case "FLOAT" -> "Float";
      default ->
          (type.startsWith("U") ? "UInt" : "Int") + type.substring(type.startsWith("U") ? 4 : 3);
    };
  }

  /** The integer definitions' suffix of a decimal's physical type; {@code INT64} has none. */
  private static String arithmeticSuffix(String type) {
    return switch (bits(type)) {
      case 16 -> "Int16";
      case 32 -> "Int32";
      default -> "";
    };
  }

  private static String physicalSuffix(String type) {
    return switch (bits(type)) {
      case 16 -> "Int16";
      case 32 -> "Int32";
      default -> "Int64";
    };
  }

  /** Native resultingParams (vector_arithmetic_functions.cpp), as the binder computes it. */
  private static String decimalResultType(String operator, int[] left, int[] right) {
    int p1 = left[0];
    int s1 = left[1];
    int p2 = right[0];
    int s2 = right[1];
    int precision;
    int scale;
    switch (operator) {
      case "ADD", "SUBTRACT" -> {
        precision = Math.min(38, Math.max(s1, s2) + Math.max(p1 - s1, p2 - s2) + 1);
        scale = Math.min(precision, Math.max(s1, s2));
        if (Math.max(p1 - s1, p2 - s2) < Math.min(38, precision) - scale) {
          scale = Math.min(precision, 38) - Math.max(p1 - s1, p2 - s2);
        }
      }
      case "MULTIPLY" -> {
        precision = p1 + p2 + 1;
        scale = s1 + s2;
      }
      default -> {
        precision = Math.min(38, Math.min(p1 - s1, p2 - s2) + Math.max(s1, s2));
        scale = Math.min(precision, Math.max(s1, s2));
      }
    }
    return "DECIMAL(" + precision + ", " + scale + ")";
  }

  private static BigInteger[] range(String type) {
    int[] decimal = decimal(type);
    if (decimal != null) {
      BigInteger bound = BigInteger.TEN.pow(decimal[0]).subtract(BigInteger.ONE);
      return new BigInteger[] {bound.negate(), bound};
    }
    int bits = bits(type);
    return type.startsWith("U")
        ? new BigInteger[] {
          BigInteger.ZERO, BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)
        }
        : new BigInteger[] {
          BigInteger.ONE.shiftLeft(bits - 1).negate(),
          BigInteger.ONE.shiftLeft(bits - 1).subtract(BigInteger.ONE)
        };
  }

  // ---------------------------------------------------------------------------------------------
  // References

  /**
   * INT128 arithmetic: exact, null where it fails. INT128_MIN operands and results are exact where
   * native fails.
   */
  private static BigInteger signedReference(String operator, BigInteger left, BigInteger right) {
    BigInteger result =
        switch (operator) {
          case "ADD" -> left.add(right);
          case "SUBTRACT" -> left.subtract(right);
          case "MULTIPLY" -> left.multiply(right);
          case "DIVIDE" -> right.signum() == 0 ? null : left.divide(right);
          default -> right.signum() == 0 ? null : left.remainder(right);
        };
    return result == null || result.compareTo(INT128_MIN) < 0 || result.compareTo(INT128_MAX) > 0
        ? null
        : result;
  }

  private static BigInteger unsignedReference(String operator, BigInteger left, BigInteger right) {
    BigInteger result =
        switch (operator) {
          case "ADD" -> left.add(right);
          case "SUBTRACT" -> left.subtract(right);
          case "MULTIPLY" -> left.multiply(right);
          case "DIVIDE" -> right.signum() == 0 ? null : left.divide(right);
          default -> right.signum() == 0 ? null : left.remainder(right);
        };
    return result == null || result.signum() < 0 || result.compareTo(TWO_128) >= 0 ? null : result;
  }

  private static long low(BigInteger value) {
    return value.mod(TWO_128).mod(TWO_64).longValue();
  }

  private static long high(BigInteger value) {
    return value.mod(TWO_128).shiftRight(64).longValue();
  }
}
