package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Int;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;

/**
 * The row oracle's {@code INT128}, {@code UINT128} and {@code DECIMAL} semantics, computed with
 * {@link BigInteger} and {@link BigDecimal}, independent of the kernel definitions: native's result
 * types come from the bound expression, results are exact and range-checked, and failures carry
 * native's messages, including those native raises from its 128-bit intermediates. Where native
 * wraps or rounds twice, the oracle returns Ladybug4j's exact result.
 */
final class ExactReference {

  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);
  private static final BigInteger INT128_MIN = BigInteger.ONE.shiftLeft(127).negate();
  private static final BigInteger INT128_MAX =
      BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);

  private ExactReference() {}

  // Arithmetic

  /** {@code + - * / %} over two {@code INT128} or two {@code UINT128} values. */
  static Object wideArithmetic(ScalarImplementation operator, Int left, Int right) {
    LogicalTypeId type = left.type();
    boolean signed = type == LogicalTypeId.INT128;
    String name = signed ? "INT128" : "UINT128";
    BigInteger l = left.value();
    BigInteger r = right.value();
    // INT128_MIN operands and results are exact; a failing operation with an
    // INT128_MIN operand keeps native's negation message, which native raises for any of them.
    boolean minimum = signed && (l.equals(INT128_MIN) || r.equals(INT128_MIN));
    BigInteger result;
    String verb;
    switch (operator) {
      case ADD -> {
        result = l.add(r);
        verb = "add";
      }
      case SUBTRACT -> {
        result = l.subtract(r);
        verb = "subtract";
      }
      case MULTIPLY -> {
        result = l.multiply(r);
        verb = "multiply";
        if (minimum && !RowReferenceEvaluator.inRange(type, result)) {
          throw negateMinimum();
        }
      }
      case DIVIDE, MODULO -> {
        boolean divide = operator == ScalarImplementation.DIVIDE;
        if (r.signum() == 0) {
          throw FunctionValueException.runtime(divide ? "Divide by zero." : "Modulo by zero.");
        }
        result = divide ? l.divide(r) : l.remainder(r);
        verb = divide ? "divide" : "modulo";
        if (minimum && !RowReferenceEvaluator.inRange(type, result)) {
          throw negateMinimum();
        }
      }
      default -> throw new AssertionError(operator);
    }
    if (!RowReferenceEvaluator.inRange(type, result)) {
      throw FunctionValueException.overflow(name + " is out of range: cannot " + verb + ".");
    }
    return new Int(type, result);
  }

  /** Negation of a decimal, or of an {@code INT128} or {@code UINT128} value. */
  static Object negate(Object operand) {
    if (operand instanceof BigDecimal decimal) {
      return decimal.negate();
    }
    Int integer = (Int) operand;
    if (integer.type() == LogicalTypeId.UINT128) {
      // Negation of a non-zero value fails as 0 - x does; native wraps.
      if (integer.value().signum() != 0) {
        throw FunctionValueException.overflow("UINT128 is out of range: cannot subtract.");
      }
      return integer;
    }
    if (integer.value().equals(INT128_MIN)) {
      throw negateMinimum();
    }
    return new Int(LogicalTypeId.INT128, integer.value().negate());
  }

  /**
   * Decimal {@code + - * / %}: the operands' exact values in the result type {@code result}, a
   * quotient rounded half away from zero to the result's scale.
   */
  static Object decimalArithmetic(
      ScalarImplementation operator, LogicalType result, BigDecimal left, BigDecimal right) {
    int precision = precision(result);
    int scale = scale(result);
    BigDecimal value;
    String failure;
    switch (operator) {
      case ADD -> {
        value = left.add(right);
        failure = "Decimal Addition result is out of range";
      }
      case SUBTRACT -> {
        value = left.subtract(right);
        failure = "Decimal Subtraction result is out of range";
      }
      case MULTIPLY -> {
        value = left.multiply(right);
        failure = "Decimal Multiplication Result is out of range";
      }
      case DIVIDE -> {
        if (right.signum() == 0) {
          throw FunctionValueException.runtime("Divide by zero.");
        }
        value = left.divide(right, scale, RoundingMode.HALF_UP);
        failure = "Overflow encountered when attempting to divide decimals";
      }
      case MODULO -> {
        if (right.signum() == 0) {
          throw FunctionValueException.runtime("Modulo by zero.");
        }
        value = left.remainder(right);
        failure = null;
      }
      default -> throw new AssertionError(operator + " over decimals");
    }
    value = value.setScale(scale, RoundingMode.UNNECESSARY);
    if (!fits(value.unscaledValue(), precision)) {
      throw FunctionValueException.overflow(failure);
    }
    return value;
  }

  // Casts

  /** A cast whose source or target is a 128-bit or decimal type. */
  static Object cast(Object operand, LogicalType source, LogicalType target) {
    if (target.id() == LogicalTypeId.DECIMAL) {
      return toDecimal(operand, source, target);
    }
    if (operand instanceof BigDecimal decimal) {
      return fromDecimal(decimal, source, target.id());
    }
    boolean wideSource = operand instanceof Int integer && wide(integer.type());
    if (wide(target.id()) || wideSource) {
      return castWide(operand, target.id());
    }
    return RowReferenceEvaluator.cast(operand, target.id());
  }

  private static Object castWide(Object operand, LogicalTypeId target) {
    if (operand instanceof Double || operand instanceof Float) {
      double value = ((Number) operand).doubleValue();
      boolean signed = target == LogicalTypeId.INT128;
      // The rounded value is range-checked.
      double rounded = Math.rint(value);
      boolean inRange =
          signed ? rounded >= -0x1p127 && rounded < 0x1p127 : rounded >= 0 && rounded < 0x1p128;
      if (!inRange) {
        throw FunctionValueException.overflow(
            "Value "
                + FloatingText.fixed(value)
                + (signed ? " is not within INT128 range." : " is not within UINT128 range"));
      }
      return new Int(
          target, new BigDecimal(value).setScale(0, RoundingMode.HALF_EVEN).toBigIntegerExact());
    }
    LogicalTypeId source = operand instanceof Int integer ? integer.type() : LogicalTypeId.INT64;
    BigInteger value = RowReferenceEvaluator.exact(operand);
    switch (target) {
      case INT128 -> {
        if (value.compareTo(INT128_MAX) > 0) {
          throw FunctionValueException.overflow("Value " + value + " is not within INT128 range.");
        }
        return new Int(target, value);
      }
      case UINT128 -> {
        if (value.signum() < 0) {
          throw FunctionValueException.overflow(
              source == LogicalTypeId.INT128
                  ? "Cannot cast negative INT128 value " + value + " to UINT128"
                  : "Cannot cast negative value to UINT128.");
        }
        return new Int(target, value);
      }
      case DOUBLE -> {
        return nativeToDouble(value, source == LogicalTypeId.UINT128);
      }
      case FLOAT -> {
        return (float) nativeToDouble(value, source == LogicalTypeId.UINT128);
      }
      default -> {
        if (RowReferenceEvaluator.inRange(target, value)) {
          return RowReferenceEvaluator.integer(target, value);
        }
        boolean negativeWord = value.signum() < 0 && value.compareTo(TWO_64.negate()) >= 0;
        if (RowReferenceEvaluator.unsignedType(target) && negativeWord) {
          throw FunctionValueException.overflow(
              "Cast failed. Cannot cast " + value + " to unsigned type.");
        }
        throw FunctionValueException.overflow(
            "Value "
                + value
                + " is not within "
                + RowReferenceEvaluator.rangeName(target)
                + " range");
      }
    }
  }

  private static BigDecimal toDecimal(Object operand, LogicalType source, LogicalType target) {
    int precision = precision(target);
    int scale = scale(target);
    boolean wideTarget = precision > 18;
    String typeName = target.toString();
    if (operand instanceof BigDecimal decimal) {
      int sourceScale = scale(source);
      BigInteger unscaled = decimal.unscaledValue();
      BigInteger result;
      if (scale >= sourceScale) {
        result = unscaled.multiply(BigInteger.TEN.pow(scale - sourceScale));
        boolean wideComputation = wideTarget || precision(source) > 18;
        if (wideComputation && !int128(result)) {
          throw FunctionValueException.overflow("INT128 is out of range: cannot multiply.");
        }
      } else {
        result = decimal.setScale(scale, RoundingMode.HALF_UP).unscaledValue();
      }
      if (!fits(result, precision)) {
        throw FunctionValueException.overflow(
            "Decimal Cast Failed: input "
                + decimal.toPlainString()
                + " is not in range of "
                + typeName);
      }
      return new BigDecimal(result, scale);
    }
    if (operand instanceof Double || operand instanceof Float) {
      double value = ((Number) operand).doubleValue();
      BigInteger power = BigInteger.TEN.pow(scale);
      double factor = wideTarget ? nativeToDouble(power, false) : power.doubleValue();
      double scaled = factor * value + (value < 0 ? -0.5 : 0.5);
      String failure =
          "To Decimal Cast Failed: "
              + FloatingText.fixed(value)
              + " is not in "
              + typeName
              + " range";
      if (Double.isNaN(scaled)) {
        throw FunctionValueException.overflow(failure);
      }
      if (wideTarget && !(scaled > -0x1p127 && scaled < 0x1p127)) {
        throw FunctionValueException.overflow("INT128 is out of range");
      }
      if (Double.isInfinite(scaled)) {
        throw FunctionValueException.overflow(failure);
      }
      BigInteger result = new BigDecimal(scaled).toBigInteger();
      if (!fits(result, precision)) {
        throw FunctionValueException.overflow(failure);
      }
      return new BigDecimal(result, scale);
    }
    LogicalTypeId sourceType =
        operand instanceof Int integer ? integer.type() : LogicalTypeId.INT64;
    BigInteger value = RowReferenceEvaluator.exact(operand);
    BigInteger result = value.multiply(BigInteger.TEN.pow(scale));
    if (sourceType == LogicalTypeId.INT128) {
      if (value.equals(INT128_MIN)) {
        throw negateMinimum();
      }
      if (!int128(result)) {
        throw FunctionValueException.overflow("INT128 is out of range: cannot multiply.");
      }
    } else if (sourceType == LogicalTypeId.UINT128 && wideTarget) {
      if (value.compareTo(INT128_MAX) > 0) {
        throw FunctionValueException.overflow("Value " + value + " is not within INT128 range.");
      }
      if (!int128(result)) {
        throw FunctionValueException.overflow("INT128 is out of range: cannot multiply.");
      }
    } else if (sourceType == LogicalTypeId.UINT128) {
      if (result.compareTo(TWO_128) >= 0) {
        throw FunctionValueException.overflow("UINT128 is out of range: cannot multiply.");
      }
    } else if (wideTarget && !int128(result)) {
      throw FunctionValueException.overflow("INT128 is out of range: cannot multiply.");
    }
    if (!fits(result, precision)) {
      throw FunctionValueException.overflow(
          "To Decimal Cast Failed: " + value + " is not in " + typeName + " range");
    }
    return new BigDecimal(result, scale);
  }

  private static Object fromDecimal(BigDecimal value, LogicalType source, LogicalTypeId target) {
    int sourcePrecision = precision(source);
    int sourceScale = scale(source);
    BigInteger unscaled = value.unscaledValue();
    BigInteger power = BigInteger.TEN.pow(sourceScale);
    boolean wideSource = sourcePrecision > 18;
    switch (target) {
      case DOUBLE -> {
        // Native divides in the target type: each operand converts on its own first.
        return wideSource
            ? nativeToDouble(unscaled, false) / nativeToDouble(power, false)
            : (double) unscaled.longValueExact() / (double) power.longValueExact();
      }
      case FLOAT -> {
        return wideSource
            ? (float) nativeToDouble(unscaled, false) / (float) nativeToDouble(power, false)
            : (float) unscaled.longValueExact() / (float) power.longValueExact();
      }
      case UINT128 -> {
        // A negative decimal fails before rounding; an INT128-backed one casts where
        // native fails.
        if (value.signum() < 0) {
          throw FunctionValueException.overflow("Cannot cast negative value to UINT128.");
        }
        return new Int(target, value.setScale(0, RoundingMode.HALF_UP).toBigIntegerExact());
      }
      default -> {
        BigInteger rounded = value.setScale(0, RoundingMode.HALF_UP).toBigIntegerExact();
        if (target == LogicalTypeId.INT128 || RowReferenceEvaluator.inRange(target, rounded)) {
          return RowReferenceEvaluator.integer(target, rounded);
        }
        throw FunctionValueException.overflow(
            "Cast Failed: "
                + value.toPlainString()
                + " is not in "
                + RowReferenceEvaluator.rangeName(target)
                + " range");
      }
    }
  }

  // Helpers

  /**
   * Native's 128-bit to {@code DOUBLE} conversion ({@code CastInt128ToFloating}): {@code high ·
   * 2^64 + low}, each step rounded; a signed high word of -1 converts {@code -(2^64 - 1 - low) -
   * 1}.
   */
  static double nativeToDouble(BigInteger value, boolean unsigned) {
    BigInteger words = value.mod(TWO_128);
    BigInteger low = words.mod(TWO_64);
    BigInteger highUnsigned = words.shiftRight(64);
    long high = highUnsigned.longValue();
    if (!unsigned && high == -1) {
      return -new BigDecimal(TWO_64.subtract(BigInteger.ONE).subtract(low)).doubleValue() - 1;
    }
    double highValue = unsigned ? new BigDecimal(highUnsigned).doubleValue() : (double) high;
    return highValue * 0x1p64 + new BigDecimal(low).doubleValue();
  }

  private static FunctionValueException negateMinimum() {
    return FunctionValueException.overflow("INT128 is out of range: cannot negate INT128_MIN");
  }

  private static boolean wide(LogicalTypeId type) {
    return type == LogicalTypeId.INT128 || type == LogicalTypeId.UINT128;
  }

  private static boolean int128(BigInteger value) {
    return value.compareTo(INT128_MIN) >= 0 && value.compareTo(INT128_MAX) <= 0;
  }

  private static boolean fits(BigInteger unscaled, int precision) {
    return unscaled.abs().compareTo(BigInteger.TEN.pow(precision)) < 0;
  }

  private static int precision(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).precision();
  }

  private static int scale(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale();
  }
}
