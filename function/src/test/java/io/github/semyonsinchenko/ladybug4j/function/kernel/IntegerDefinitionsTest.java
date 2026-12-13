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
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BinaryOperator;
import org.junit.jupiter.api.Test;

/**
 * The integer-width comparison, arithmetic and cast definitions, against the native expression
 * fixture and against an independent {@link BigInteger} reference at every width's extremes. The
 * definitions are reached by name, so the table below names each one exactly once.
 */
class IntegerDefinitionsTest {

  /** One integer width: its native name, definition suffix, Java primitive and value range. */
  private record Width(String name, String suffix, Class<?> primitive, boolean signed, int bits) {

    BigInteger min() {
      return signed ? BigInteger.ONE.shiftLeft(bits - 1).negate() : BigInteger.ZERO;
    }

    BigInteger max() {
      return signed
          ? BigInteger.ONE.shiftLeft(bits - 1).subtract(BigInteger.ONE)
          : BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE);
    }

    boolean contains(BigInteger value) {
      return value.compareTo(min()) >= 0 && value.compareTo(max()) <= 0;
    }

    /** The value in the width's primitive, unsigned values by their bit pattern. */
    Object box(BigInteger value) {
      long bits = value.longValue();
      if (primitive == long.class) {
        return bits;
      } else if (primitive == int.class) {
        return (int) bits;
      } else if (primitive == short.class) {
        return (short) bits;
      }
      return (byte) bits;
    }

    BigInteger unbox(Object value) {
      long raw = ((Number) value).longValue();
      if (signed) {
        return BigInteger.valueOf(raw);
      }
      long masked = bits == 64 ? raw : raw & ((1L << bits) - 1);
      return new BigInteger(Long.toUnsignedString(masked));
    }

    /** Native's decimal rendering of a value of this width. */
    String text(BigInteger value) {
      return value.toString();
    }
  }

  private static final List<Width> WIDTHS =
      List.of(
          new Width("INT64", "Int64", long.class, true, 64),
          new Width("INT32", "Int32", int.class, true, 32),
          new Width("INT16", "Int16", short.class, true, 16),
          new Width("INT8", "Int8", byte.class, true, 8),
          new Width("UINT64", "UInt64", long.class, false, 64),
          new Width("UINT32", "UInt32", int.class, false, 32),
          new Width("UINT16", "UInt16", short.class, false, 16),
          new Width("UINT8", "UInt8", byte.class, false, 8));

  private static Width width(String name) {
    // SERIAL operands are cast to SERIAL, whose overloads are the INT64 definitions.
    String physical = name.equals("SERIAL") ? "INT64" : name;
    return WIDTHS.stream().filter(w -> w.name().equals(physical)).findFirst().orElseThrow();
  }

  /** The arithmetic definition name: the INT64 overloads are unsuffixed. */
  private static String arithmeticName(String operation, Width width) {
    return width.name().equals("INT64") ? operation : operation + width.suffix();
  }

  private record Outcome(BigInteger value, FunctionValueException failure) {}

  private static Outcome call(
      Class<?> owner, String name, Width result, Width input, Object... args) {
    Class<?>[] parameters = new Class<?>[args.length];
    for (int i = 0; i < args.length; i++) {
      parameters[i] = input.primitive();
    }
    Method definition = method(owner, name, parameters, true);
    boolean fallible = definition.getParameterCount() == args.length + 1;
    ErrorSink sink = new ErrorSink();
    Object[] callArgs = args;
    if (fallible) {
      callArgs = java.util.Arrays.copyOf(args, args.length + 1);
      callArgs[args.length] = sink;
    }
    Object value = invoke(definition, callArgs);
    if (fallible && sink.takeFailure()) {
      Method failure = method(owner, name + "Failure", parameters, false);
      return new Outcome(null, (FunctionValueException) invoke(failure, args));
    }
    if (result.primitive() == boolean.class) {
      return new Outcome((Boolean) value ? BigInteger.ONE : BigInteger.ZERO, null);
    }
    return new Outcome(result.unbox(value), null);
  }

  private static Method method(
      Class<?> owner, String name, Class<?>[] parameters, boolean allowSink) {
    try {
      return owner.getMethod(name, parameters);
    } catch (NoSuchMethodException withoutSink) {
      if (!allowSink) {
        throw new AssertionError(owner.getSimpleName() + "." + name, withoutSink);
      }
      Class<?>[] withSink = java.util.Arrays.copyOf(parameters, parameters.length + 1);
      withSink[parameters.length] = ErrorSink.class;
      try {
        return owner.getMethod(name, withSink);
      } catch (NoSuchMethodException missing) {
        throw new AssertionError(owner.getSimpleName() + "." + name, missing);
      }
    }
  }

  private static Object invoke(Method method, Object[] args) {
    try {
      return method.invoke(null, args);
    } catch (IllegalAccessException | InvocationTargetException e) {
      throw new AssertionError(method.getName(), e);
    }
  }

  private static final Width BOOL = new Width("BOOL", "", boolean.class, false, 1);

  private static BigInteger operand(String rendered) {
    return new BigInteger(rendered);
  }

  // Native fixture

  @Test
  void comparisonsEqualTheNativeFixture() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("int-compare")) {
      if (record[2].equals(ExpressionCases.NULL) || record[3].equals(ExpressionCases.NULL)) {
        continue;
      }
      Width width = width(record[0]);
      String name = comparisonName(record[1]) + width.suffix();
      Outcome outcome =
          call(
              ComparisonDefinitions.class,
              name,
              BOOL,
              width,
              width.box(operand(record[2])),
              width.box(operand(record[3])));
      assertEquals(
          Boolean.parseBoolean(record[4]), outcome.value().signum() != 0, String.join(" ", record));
      checked++;
    }
    assertTrue(checked > 900, "checked " + checked);
  }

  @Test
  void arithmeticEqualsTheNativeFixture() {
    int checked = 0;
    for (String kind : List.of("int-arith", "int-arith-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        if (record[2].equals(ExpressionCases.NULL) || record[3].equals(ExpressionCases.NULL)) {
          continue;
        }
        Width width = width(record[0]);
        Outcome outcome =
            call(
                ArithmeticDefinitions.class,
                arithmeticName(operationName(record[1]), width),
                width,
                width,
                width.box(operand(record[2])),
                width.box(operand(record[3])));
        if (kind.equals("int-arith")) {
          assertEquals(operand(record[4]), outcome.value(), String.join(" ", record));
        } else {
          assertNotNull(outcome.failure(), String.join(" ", record));
          assertSameOutcome(record[4], outcome.failure().nativeMessage(), String.join(" ", record));
        }
        checked++;
      }
    }
    for (String kind : List.of("int-negate", "int-negate-error", "int-negate-beyond-native")) {
      for (String[] record : ExpressionCases.records(kind)) {
        if (record[1].equals(ExpressionCases.NULL)) {
          continue;
        }
        Width width = width(record[0]);
        Outcome outcome =
            call(
                ArithmeticDefinitions.class,
                arithmeticName("negate", width),
                width,
                width,
                width.box(operand(record[1])));
        if (kind.equals("int-negate")) {
          assertEquals(operand(record[2]), outcome.value(), String.join(" ", record));
        } else {
          // A beyond-native record: native wraps (record[2]), Ladybug4j fails.
          assertNotNull(outcome.failure(), String.join(" ", record));
          String actual = outcome.failure().nativeMessage();
          if (kind.equals("int-negate-error")) {
            assertSameOutcome(record[2], actual, String.join(" ", record));
          } else {
            assertEquals(record[3], actual, String.join(" ", record));
          }
        }
        checked++;
      }
    }
    assertTrue(checked > 1300, "checked " + checked);
  }

  @Test
  void castsEqualTheNativeFixture() {
    int checked = 0;
    for (String kind : List.of("int-cast", "int-cast-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        Width source = width(record[0]);
        Width target = width(record[1]);
        if (record[2].equals(ExpressionCases.NULL) || source.equals(target)) {
          continue;
        }
        Outcome outcome =
            call(
                CastDefinitions.class,
                "cast" + source.suffix() + "To" + target.suffix(),
                target,
                source,
                source.box(operand(record[2])));
        if (kind.equals("int-cast")) {
          assertEquals(operand(record[3]), outcome.value(), String.join(" ", record));
        } else {
          assertSameOutcome(record[3], outcome.failure().nativeMessage(), String.join(" ", record));
        }
        checked++;
      }
    }
    assertTrue(checked > 800, "checked " + checked);
  }

  // BigInteger reference at the extremes

  private static List<BigInteger> extremes(Width width) {
    List<BigInteger> values = new ArrayList<>();
    BigInteger half = BigInteger.ONE.shiftLeft(width.bits() - 1);
    for (BigInteger value :
        List.of(
            width.min(),
            width.min().add(BigInteger.ONE),
            width.max(),
            width.max().subtract(BigInteger.ONE),
            BigInteger.ZERO,
            BigInteger.ONE,
            BigInteger.TWO,
            BigInteger.valueOf(3),
            BigInteger.valueOf(-1),
            BigInteger.valueOf(-2),
            half,
            half.subtract(BigInteger.ONE),
            half.add(BigInteger.ONE),
            half.shiftRight(width.bits() / 2))) {
      if (width.contains(value) && !values.contains(value)) {
        values.add(value);
      }
    }
    return values;
  }

  private static final Map<String, BinaryOperator<BigInteger>> REFERENCE =
      Map.of(
          "add", BigInteger::add,
          "subtract", BigInteger::subtract,
          "multiply", BigInteger::multiply,
          // BigInteger division truncates toward zero and the remainder takes the dividend's sign.
          "divide", BigInteger::divide,
          "modulo", BigInteger::remainder);

  @Test
  void arithmeticEqualsTheBigIntegerReferenceAtEveryExtreme() {
    for (Width width : WIDTHS) {
      for (BigInteger left : extremes(width)) {
        for (BigInteger right : extremes(width)) {
          for (var operation : REFERENCE.entrySet()) {
            String name = arithmeticName(operation.getKey(), width);
            Outcome outcome =
                call(
                    ArithmeticDefinitions.class,
                    name,
                    width,
                    width,
                    width.box(left),
                    width.box(right));
            String label = width.name() + " " + left + " " + operation.getKey() + " " + right;
            boolean zeroDivisor =
                right.signum() == 0
                    && (operation.getKey().equals("divide") || operation.getKey().equals("modulo"));
            if (zeroDivisor) {
              assertEquals(FunctionValueException.Kind.RUNTIME, outcome.failure().kind(), label);
              continue;
            }
            BigInteger expected = operation.getValue().apply(left, right);
            // Native reports a signed minimum modulo -1 as overflow, like the division.
            boolean minimumOverMinusOne =
                width.signed()
                    && operation.getKey().equals("modulo")
                    && left.equals(width.min())
                    && right.equals(BigInteger.valueOf(-1));
            if (width.contains(expected) && !minimumOverMinusOne) {
              assertEquals(expected, outcome.value(), label);
            } else {
              assertNotNull(outcome.failure(), label);
              // Native's UINT64 multiplication prints the smaller operand first.
              boolean swap =
                  width.name().equals("UINT64")
                      && operation.getKey().equals("multiply")
                      && left.compareTo(right) > 0;
              assertEquals(
                  "Overflow exception: Value "
                      + width.text(swap ? right : left)
                      + " "
                      + symbol(operation.getKey())
                      + " "
                      + width.text(swap ? left : right)
                      + " is not within "
                      + width.name()
                      + " range.",
                  outcome.failure().nativeMessage(),
                  label);
            }
          }
        }
        Outcome negated =
            call(
                ArithmeticDefinitions.class,
                arithmeticName("negate", width),
                width,
                width,
                width.box(left));
        BigInteger expected = left.negate();
        if (width.contains(expected)) {
          assertEquals(expected, negated.value(), width.name() + " -" + left);
        } else if (!width.signed()) {
          // Unsigned negation fails as 0 - x does.
          assertEquals(
              "Overflow exception: Value 0 - "
                  + width.text(left)
                  + " is not within "
                  + width.name()
                  + " range.",
              negated.failure().nativeMessage());
        } else {
          assertEquals(
              "Overflow exception: Value "
                  + left
                  + " cannot be negated within "
                  + width.name()
                  + " range.",
              negated.failure().nativeMessage());
        }
      }
    }
  }

  @Test
  void comparisonsEqualTheBigIntegerReferenceAtEveryExtreme() {
    for (Width width : WIDTHS) {
      for (BigInteger left : extremes(width)) {
        for (BigInteger right : extremes(width)) {
          int order = left.compareTo(right);
          for (String operator :
              List.of(
                  "EQUALS",
                  "NOT_EQUALS",
                  "LESS_THAN",
                  "LESS_THAN_EQUALS",
                  "GREATER_THAN",
                  "GREATER_THAN_EQUALS")) {
            boolean expected =
                switch (operator) {
                  case "EQUALS" -> order == 0;
                  case "NOT_EQUALS" -> order != 0;
                  case "LESS_THAN" -> order < 0;
                  case "LESS_THAN_EQUALS" -> order <= 0;
                  case "GREATER_THAN" -> order > 0;
                  default -> order >= 0;
                };
            Outcome outcome =
                call(
                    ComparisonDefinitions.class,
                    comparisonName(operator) + width.suffix(),
                    BOOL,
                    width,
                    width.box(left),
                    width.box(right));
            assertEquals(
                expected,
                outcome.value().signum() != 0,
                width.name() + " " + left + " " + operator + " " + right);
          }
        }
      }
    }
  }

  @Test
  void castsEqualTheBigIntegerReferenceAtEveryExtreme() {
    for (Width source : WIDTHS) {
      for (Width target : WIDTHS) {
        if (source.equals(target)) {
          continue;
        }
        for (BigInteger value : extremes(source)) {
          Outcome outcome =
              call(
                  CastDefinitions.class,
                  "cast" + source.suffix() + "To" + target.suffix(),
                  target,
                  source,
                  source.box(value));
          String label = source.name() + " " + value + " -> " + target.name();
          if (target.contains(value)) {
            assertEquals(value, outcome.value(), label);
          } else {
            assertEquals(
                "Overflow exception: Value " + value + " is not within " + target.name() + " range",
                outcome.failure().nativeMessage(),
                label);
          }
        }
      }
    }
  }

  // Scenarios

  @Test
  void companionChoosesTheMessage() {
    assertEquals(
        "Runtime exception: Divide by zero.",
        ArithmeticDefinitions.divideInt8Failure((byte) 7, (byte) 0).nativeMessage());
    assertEquals(
        "Overflow exception: Value -128 / -1 is not within INT8 range.",
        ArithmeticDefinitions.divideInt8Failure(Byte.MIN_VALUE, (byte) -1).nativeMessage());
    assertEquals(
        "Runtime exception: Modulo by zero.",
        ArithmeticDefinitions.moduloUInt64Failure(-1L, 0L).nativeMessage());
  }

  @Test
  void unsignedDefinitionsUseUnsignedSemanticsAboveTheSignBit() {
    long twoTo63 = Long.MIN_VALUE;
    ErrorSink sink = new ErrorSink();
    assertEquals(-1L, ArithmeticDefinitions.addUInt64(twoTo63, Long.MAX_VALUE, sink));
    assertFalse(sink.takeFailure());
    ArithmeticDefinitions.addUInt64(twoTo63, twoTo63, sink);
    assertTrue(sink.takeFailure());
    ArithmeticDefinitions.multiplyUInt64(twoTo63, 2L, sink);
    assertTrue(sink.takeFailure());
    assertEquals(1L << 62, ArithmeticDefinitions.divideUInt64(twoTo63, 2L, sink));
    assertFalse(sink.takeFailure());
    assertTrue(ComparisonDefinitions.greaterThanUInt64(-1L, 1L));
    assertTrue(ComparisonDefinitions.greaterThanUInt8((byte) 200, (byte) 100));
    assertEquals(
        "Overflow exception: Value 18446744073709551615 + 1 is not within UINT64 range.",
        ArithmeticDefinitions.addUInt64Failure(-1L, 1L).nativeMessage());
    assertEquals((byte) 0, ArithmeticDefinitions.negateUInt8((byte) 0, sink));
    assertFalse(sink.takeFailure());
    ArithmeticDefinitions.negateUInt8((byte) 24, sink);
    assertTrue(sink.takeFailure());
    assertEquals(
        "Overflow exception: Value 0 - 24 is not within UINT8 range.",
        ArithmeticDefinitions.negateUInt8Failure((byte) 24).nativeMessage());
    ArithmeticDefinitions.negateUInt64(twoTo63, sink);
    assertTrue(sink.takeFailure());
    assertEquals(
        "Overflow exception: Value 0 - 9223372036854775808 is not within UINT64 range.",
        ArithmeticDefinitions.negateUInt64Failure(twoTo63).nativeMessage());
    assertEquals(
        ArithmeticDefinitions.subtractUInt32Failure(0, -1).nativeMessage(),
        ArithmeticDefinitions.negateUInt32Failure(-1).nativeMessage());
    assertEquals(
        ArithmeticDefinitions.subtractUInt16Failure((short) 0, (short) -1).nativeMessage(),
        ArithmeticDefinitions.negateUInt16Failure((short) -1).nativeMessage());
  }

  @Test
  void orderKeyNormalizationOrdersEveryWidthAsUnsignedBytes() {
    assertTrue(
        Byte.toUnsignedInt(OrderKeyDefinitions.normalizeInt8((byte) -1, 0))
            < Byte.toUnsignedInt(OrderKeyDefinitions.normalizeInt8((byte) 0, 0)));
    assertTrue(
        Short.toUnsignedInt(OrderKeyDefinitions.normalizeInt16(Short.MIN_VALUE, 0))
            < Short.toUnsignedInt(OrderKeyDefinitions.normalizeInt16(Short.MAX_VALUE, 0)));
    assertEquals((byte) 200, OrderKeyDefinitions.normalizeUInt8((byte) 200, 0));
    assertEquals((byte) ~200, OrderKeyDefinitions.normalizeUInt8((byte) 200, -1));
    assertEquals(-1L, OrderKeyDefinitions.normalizeUInt64(-1L, 0L));
    assertEquals(0, OrderKeyDefinitions.normalizeUInt32(-1, -1));
    assertEquals((short) 0x7FFF, OrderKeyDefinitions.normalizeUInt16((short) 0x8000, -1));
  }

  @Test
  void everyIntegerDefinitionBodyIsExtractedWithItsShape() {
    for (Width width : WIDTHS) {
      String primitive = width.primitive().getName();
      for (String operation : List.of("add", "subtract", "multiply", "divide", "modulo")) {
        KernelBody body =
            KernelBodies.body("ArithmeticDefinitions", arithmeticName(operation, width));
        assertTrue(body.fallible(), width.name() + " " + operation);
        assertEquals(List.of(primitive, primitive, "ErrorSink"), body.parameterTypes());
        assertEquals(primitive, body.returnType());
      }
      // Every negation is fallible; unsigned negation is checked.
      assertTrue(
          KernelBodies.body("ArithmeticDefinitions", arithmeticName("negate", width)).fallible());
      assertEquals(
          List.of(primitive, primitive),
          KernelBodies.body("ComparisonDefinitions", "lessThan" + width.suffix()).parameterTypes());
      KernelBody normalization =
          KernelBodies.body("OrderKeyDefinitions", "normalize" + width.suffix());
      assertEquals(primitive, normalization.returnType());
      for (Width target : WIDTHS) {
        if (target.equals(width)) {
          continue;
        }
        KernelBody cast =
            KernelBodies.body("CastDefinitions", "cast" + width.suffix() + "To" + target.suffix());
        boolean narrowing =
            width.min().compareTo(target.min()) < 0 || width.max().compareTo(target.max()) > 0;
        assertEquals(narrowing, cast.fallible(), cast.method());
        assertEquals(target.primitive().getName(), cast.returnType(), cast.method());
      }
    }
  }

  private static String comparisonName(String operator) {
    return switch (operator) {
      case "EQUALS" -> "equals";
      case "NOT_EQUALS" -> "notEquals";
      case "LESS_THAN" -> "lessThan";
      case "LESS_THAN_EQUALS" -> "lessThanEquals";
      case "GREATER_THAN" -> "greaterThan";
      case "GREATER_THAN_EQUALS" -> "greaterThanEquals";
      default -> throw new AssertionError(operator);
    };
  }

  private static String operationName(String operator) {
    return switch (operator) {
      case "ADD" -> "add";
      case "SUBTRACT" -> "subtract";
      case "MULTIPLY" -> "multiply";
      case "DIVIDE" -> "divide";
      case "MODULO" -> "modulo";
      default -> throw new AssertionError(operator);
    };
  }

  private static String symbol(String operation) {
    return switch (operation) {
      case "add" -> "+";
      case "subtract" -> "-";
      case "multiply" -> "*";
      case "divide" -> "/";
      default -> "%";
    };
  }
}
