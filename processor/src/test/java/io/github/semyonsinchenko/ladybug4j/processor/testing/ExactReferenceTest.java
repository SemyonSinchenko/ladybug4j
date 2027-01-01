package io.github.semyonsinchenko.ladybug4j.processor.testing;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Int;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The row oracle's exact numeric semantics against every {@code exact-*} arithmetic, negation and
 * cast record of the native expression fixture: values, native messages, and Ladybug4j's outcome
 * where the record is beyond native.
 */
class ExactReferenceTest {

  private static final Pattern DECIMAL = Pattern.compile("DECIMAL\\((\\d+), (\\d+)\\)");

  /** Quotients round half away from zero to the result's scale; failures carry native's text. */
  @Test
  void decimalQuotientsRoundHalfAwayFromZero() {
    LogicalType result = LogicalType.decimal(9, 6);
    assertEquals(
        new BigDecimal("0.666667"),
        ExactReference.decimalArithmetic(
            ScalarImplementation.DIVIDE, result, new BigDecimal("2.0"), new BigDecimal("3.0")));
    assertEquals(
        new BigDecimal("-0.000003"),
        ExactReference.decimalArithmetic(
            ScalarImplementation.DIVIDE, result, new BigDecimal("-0.0005"), new BigDecimal("200")));
    assertEquals(
        "Runtime exception: Divide by zero.",
        assertThrows(
                FunctionValueException.class,
                () ->
                    ExactReference.decimalArithmetic(
                        ScalarImplementation.DIVIDE, result, BigDecimal.ONE, BigDecimal.ZERO))
            .nativeMessage());
    assertEquals(
        "Overflow exception: Overflow encountered when attempting to divide decimals",
        assertThrows(
                FunctionValueException.class,
                () ->
                    ExactReference.decimalArithmetic(
                        ScalarImplementation.DIVIDE,
                        result,
                        new BigDecimal("999"),
                        new BigDecimal("0.1")))
            .nativeMessage());
  }

  @Test
  void arithmeticEqualsTheNativeFixture() {
    int checked = 0;
    for (String kind :
        List.of(
            "exact-arith",
            "exact-arith-error",
            "exact-arith-beyond-native",
            "exact-arith-error-beyond-native")) {
      for (String[] record : ExpressionCases.records(kind)) {
        if (ExpressionCases.isNull(record[3]) || ExpressionCases.isNull(record[4])) {
          continue;
        }
        ScalarImplementation operator = ScalarImplementation.valueOf(record[2]);
        LogicalType leftType = type(record[0]);
        LogicalType rightType = type(record[1]);
        String outcome;
        try {
          Object result;
          if (leftType.id() == LogicalTypeId.DECIMAL) {
            LogicalType resultType = decimalResult(operator, leftType, rightType);
            int scale = scale(resultType);
            BigDecimal left = new BigDecimal(record[3]);
            BigDecimal right = new BigDecimal(record[4]);
            if (operator != ScalarImplementation.MULTIPLY) {
              // +, - and % over operands of one type bind them cast to the result type.
              left = left.setScale(scale);
              right = right.setScale(scale);
            }
            result = ExactReference.decimalArithmetic(operator, resultType, left, right);
          } else {
            result =
                ExactReference.wideArithmetic(
                    operator,
                    new Int(leftType.id(), new BigInteger(record[3])),
                    new Int(rightType.id(), new BigInteger(record[4])));
          }
          outcome = text(result);
        } catch (FunctionValueException e) {
          outcome = kind.endsWith("beyond-native") ? "fail" : e.nativeMessage();
        }
        if (kind.equals("exact-arith-error")) {
          assertSameOutcome(record[5], outcome, String.join(" ", record));
        } else {
          String expected = kind.endsWith("beyond-native") ? record[6] : record[5];
          assertEquals(expected, outcome, String.join(" ", record));
        }
        checked++;
      }
    }
    assertTrue(checked > 1800, "checked " + checked);
  }

  @Test
  void negationEqualsTheNativeFixture() {
    for (String kind : List.of("exact-negate", "exact-negate-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        if (ExpressionCases.isNull(record[1])) {
          continue;
        }
        String outcome;
        try {
          outcome = text(ExactReference.negate(value(type(record[0]), record[1])));
        } catch (FunctionValueException e) {
          outcome = e.nativeMessage();
        }
        if (kind.equals("exact-negate-error")) {
          assertSameOutcome(record[2], outcome, String.join(" ", record));
        } else {
          assertEquals(record[2], outcome, String.join(" ", record));
        }
      }
    }
    // Native wraps a non-zero UINT128; Ladybug4j fails as 0 - x.
    for (String[] record : ExpressionCases.records("exact-negate-beyond-native")) {
      FunctionValueException failure =
          assertThrows(
              FunctionValueException.class,
              () -> ExactReference.negate(value(type(record[0]), record[1])));
      assertEquals(record[3], failure.nativeMessage(), String.join(" ", record));
    }
  }

  @Test
  void castsEqualTheNativeFixture() {
    int checked = 0;
    for (String kind :
        List.of(
            "exact-cast",
            "exact-cast-error",
            "exact-cast-beyond-native",
            "exact-cast-error-beyond-native")) {
      for (String[] record : ExpressionCases.records(kind)) {
        if (ExpressionCases.isNull(record[2])) {
          continue;
        }
        LogicalType source = type(record[0]);
        LogicalType target = type(record[1]);
        String outcome;
        try {
          outcome = text(ExactReference.cast(value(source, record[2]), source, target));
        } catch (FunctionValueException e) {
          outcome = kind.endsWith("beyond-native") ? "fail" : e.nativeMessage();
        }
        if (kind.equals("exact-cast-error")) {
          assertSameOutcome(record[3], outcome, String.join(" ", record));
        } else {
          String expected = kind.endsWith("beyond-native") ? record[4] : record[3];
          assertEquals(expected, outcome, String.join(" ", record));
        }
        checked++;
      }
    }
    assertTrue(checked > 4000, "checked " + checked);
  }

  private static LogicalType type(String text) {
    Matcher matcher = DECIMAL.matcher(text);
    return matcher.matches()
        ? LogicalType.decimal(
            Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)))
        : LogicalType.of(LogicalTypeId.valueOf(text));
  }

  private static int scale(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale();
  }

  private static Object value(LogicalType type, String text) {
    return switch (type.id()) {
      case DECIMAL -> new BigDecimal(text).setScale(scale(type));
      case DOUBLE -> Double.longBitsToDouble(Long.parseUnsignedLong(text, 16));
      case FLOAT -> Float.intBitsToFloat(Integer.parseUnsignedInt(text, 16));
      case INT64 -> Long.parseLong(text);
      default -> new Int(type.id(), new BigInteger(text));
    };
  }

  private static String text(Object value) {
    return switch (value) {
      case BigDecimal decimal -> decimal.toPlainString();
      case Int integer -> integer.value().toString();
      case Long integer -> integer.toString();
      case Double d -> HexFormat.of().toHexDigits(Double.doubleToRawLongBits(d));
      case Float f -> HexFormat.of().toHexDigits(Float.floatToRawIntBits(f));
      default -> throw new AssertionError(value);
    };
  }

  /** Native resultingParams of the decimal overloads, as the binder computes them. */
  private static LogicalType decimalResult(
      ScalarImplementation operator, LogicalType left, LogicalType right) {
    LogicalType.DecimalTypeInfo l = (LogicalType.DecimalTypeInfo) left.extraTypeInfo();
    LogicalType.DecimalTypeInfo r = (LogicalType.DecimalTypeInfo) right.extraTypeInfo();
    int p1 = l.precision();
    int s1 = l.scale();
    int p2 = r.precision();
    int s2 = r.scale();
    return switch (operator) {
      case ADD, SUBTRACT -> {
        int precision = Math.min(38, Math.max(s1, s2) + Math.max(p1 - s1, p2 - s2) + 1);
        int scale = Math.min(precision, Math.max(s1, s2));
        if (Math.max(p1 - s1, p2 - s2) < Math.min(38, precision) - scale) {
          scale = Math.min(precision, 38) - Math.max(p1 - s1, p2 - s2);
        }
        yield LogicalType.decimal(precision, scale);
      }
      case MULTIPLY -> LogicalType.decimal(p1 + p2 + 1, s1 + s2);
      default -> {
        int precision = Math.min(38, Math.min(p1 - s1, p2 - s2) + Math.max(s1, s2));
        yield LogicalType.decimal(precision, Math.min(precision, Math.max(s1, s2)));
      }
    };
  }
}
