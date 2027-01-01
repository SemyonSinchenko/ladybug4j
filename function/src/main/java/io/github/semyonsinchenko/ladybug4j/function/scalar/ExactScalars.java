package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.function.IntegerRanges;
import io.github.semyonsinchenko.ladybug4j.function.kernel.DecimalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.DivisorMagic;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.Int128Definitions;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;

/**
 * Per-value {@code INT128}, {@code UINT128} and decimal operations for constant folding, through
 * the kernel definitions. A value is its type and two words: an integer up to 64 bits sign- or
 * zero-extended, a 128-bit value, or a decimal's scaled integer. Each operation calls the widest
 * definition whose result and message equal those of the operand's own width: a narrower operand
 * only widens, so no value reaches the wider definition's extra failure branches.
 *
 * @throws FunctionValueException from every operation, with native's message, when the value has no
 *     result
 */
public final class ExactScalars {

  /** A typed exact value. */
  public record Value(LogicalType type, long low, long high) {

    /** An integer up to 64 bits, as {@code IntegerValue} holds it. */
    public static Value ofInteger(LogicalTypeId type, long value) {
      return new Value(LogicalType.of(type), value, IntegerRanges.unsigned(type) ? 0 : value >> 63);
    }
  }

  private ExactScalars() {}

  /** Whether {@code type} is {@code INT128}, {@code UINT128} or a decimal. */
  public static boolean isExact(LogicalTypeId type) {
    return type == LogicalTypeId.INT128
        || type == LogicalTypeId.UINT128
        || type == LogicalTypeId.DECIMAL;
  }

  /** A cast to an integer, 128-bit or decimal {@code target}. */
  public static Value cast(Value source, LogicalType target) {
    ErrorSink errors = new ErrorSink();
    LogicalTypeId from = source.type().id();
    long low = source.low();
    long high = source.high();
    if (target.id() == LogicalTypeId.DECIMAL) {
      return toDecimal(source, target, errors);
    }
    if (target.id() == LogicalTypeId.INT128 || target.id() == LogicalTypeId.UINT128) {
      boolean signed = target.id() == LogicalTypeId.INT128;
      long resultLow;
      long resultHigh;
      if (from == LogicalTypeId.DECIMAL) {
        long factorLow = Int128Math.pow10Low(scale(source.type()));
        long factorHigh = Int128Math.pow10High(scale(source.type()));
        if (signed) {
          resultLow =
              DecimalDefinitions.castDecimal128ToInt128Low(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
          resultHigh =
              DecimalDefinitions.castDecimal128ToInt128High(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
        } else if (precision(source.type()) > 18) {
          resultLow =
              DecimalDefinitions.castDecimal128ToUInt128Low(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
          resultHigh =
              DecimalDefinitions.castDecimal128ToUInt128High(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh),
                  errors);
          if (errors.takeFailure()) {
            throw DecimalDefinitions.castDecimal128ToUInt128HighFailure(
                low,
                high,
                factorLow,
                factorHigh,
                DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                DivisorMagic.int128Shift(factorLow, factorHigh));
          }
        } else {
          resultLow =
              DecimalDefinitions.castDecimal64ToUInt128Low(
                  low, factorLow, DivisorMagic.magic(factorLow), DivisorMagic.shift(factorLow));
          resultHigh =
              DecimalDefinitions.castDecimal64ToUInt128High(
                  low,
                  factorLow,
                  DivisorMagic.magic(factorLow),
                  DivisorMagic.shift(factorLow),
                  errors);
          if (errors.takeFailure()) {
            throw DecimalDefinitions.castDecimal64ToUInt128HighFailure(
                low, factorLow, DivisorMagic.magic(factorLow), DivisorMagic.shift(factorLow));
          }
        }
      } else if (from == LogicalTypeId.INT128) {
        resultLow = low;
        resultHigh = signed ? high : Int128Definitions.castInt128ToUInt128High(low, high, errors);
        if (errors.takeFailure()) {
          throw Int128Definitions.castInt128ToUInt128HighFailure(low, high);
        }
      } else if (from == LogicalTypeId.UINT128) {
        resultLow = low;
        resultHigh = signed ? Int128Definitions.castUInt128ToInt128High(low, high, errors) : high;
        if (errors.takeFailure()) {
          throw Int128Definitions.castUInt128ToInt128HighFailure(low, high);
        }
      } else if (IntegerRanges.unsigned(from)) {
        resultLow = low;
        resultHigh = 0;
      } else if (signed) {
        resultLow = Int128Definitions.castInt64ToInt128Low(low);
        resultHigh = Int128Definitions.castInt64ToInt128High(low);
      } else {
        resultLow = Int128Definitions.castInt64ToUInt128Low(low);
        resultHigh = Int128Definitions.castInt64ToUInt128High(low, errors);
        if (errors.takeFailure()) {
          throw Int128Definitions.castInt64ToUInt128HighFailure(low);
        }
      }
      return new Value(target, resultLow, resultHigh);
    }
    return Value.ofInteger(target.id(), toInteger(source, target.id(), errors));
  }

  /** A cast from {@code DOUBLE} or {@code FLOAT} to a 128-bit or decimal {@code target}. */
  public static Value castFloating(double value, boolean isFloat, LogicalType target) {
    ErrorSink errors = new ErrorSink();
    if (target.id() == LogicalTypeId.DECIMAL) {
      int precision = precision(target);
      int scale = scale(target);
      if (precision <= 18) {
        long factor = Int128Math.pow10Low(scale);
        long bound = Int128Math.pow10Low(precision);
        long result =
            isFloat
                ? DecimalDefinitions.castFloatToDecimal64((float) value, factor, bound, errors)
                : DecimalDefinitions.castDoubleToDecimal64(value, factor, bound, errors);
        if (errors.takeFailure()) {
          throw isFloat
              ? DecimalDefinitions.castFloatToDecimal64Failure((float) value, factor, bound)
              : DecimalDefinitions.castDoubleToDecimal64Failure(value, factor, bound);
        }
        return new Value(target, result, result >> 63);
      }
      long factorLow = Int128Math.pow10Low(scale);
      long factorHigh = Int128Math.pow10High(scale);
      long boundLow = Int128Math.pow10Low(precision);
      long boundHigh = Int128Math.pow10High(precision);
      // A FLOAT widens exactly; the DOUBLE definition then computes as the FLOAT one does.
      long low =
          DecimalDefinitions.castDoubleToDecimal128Low(
              value, factorLow, factorHigh, boundLow, boundHigh);
      long high =
          DecimalDefinitions.castDoubleToDecimal128High(
              value, factorLow, factorHigh, boundLow, boundHigh, errors);
      if (errors.takeFailure()) {
        throw DecimalDefinitions.castDoubleToDecimal128HighFailure(
            value, factorLow, factorHigh, boundLow, boundHigh);
      }
      return new Value(target, low, high);
    }
    boolean signed = target.id() == LogicalTypeId.INT128;
    long low =
        signed
            ? Int128Definitions.castDoubleToInt128Low(value)
            : Int128Definitions.castDoubleToUInt128Low(value);
    long high =
        signed
            ? Int128Definitions.castDoubleToInt128High(value, errors)
            : Int128Definitions.castDoubleToUInt128High(value, errors);
    if (errors.takeFailure()) {
      throw signed
          ? Int128Definitions.castDoubleToInt128HighFailure(value)
          : Int128Definitions.castDoubleToUInt128HighFailure(value);
    }
    return new Value(target, low, high);
  }

  /** A 128-bit or decimal value as {@code DOUBLE}, with native's conversion. */
  public static double toDouble(Value source) {
    if (source.type().id() == LogicalTypeId.INT128) {
      return Int128Definitions.castInt128ToDouble(source.low(), source.high());
    }
    if (source.type().id() == LogicalTypeId.UINT128) {
      return Int128Definitions.castUInt128ToDouble(source.low(), source.high());
    }
    return precision(source.type()) <= 18
        ? DecimalDefinitions.castDecimal64ToDouble(
            source.low(), Int128Math.pow10Low(scale(source.type())))
        : DecimalDefinitions.castDecimal128ToDouble(
            source.low(),
            source.high(),
            Int128Math.pow10Low(scale(source.type())),
            Int128Math.pow10High(scale(source.type())));
  }

  /** A 128-bit or decimal value as {@code FLOAT}, with native's conversion. */
  public static float toFloat(Value source) {
    if (source.type().id() == LogicalTypeId.INT128) {
      return Int128Definitions.castInt128ToFloat(source.low(), source.high());
    }
    if (source.type().id() == LogicalTypeId.UINT128) {
      return Int128Definitions.castUInt128ToFloat(source.low(), source.high());
    }
    return precision(source.type()) <= 18
        ? DecimalDefinitions.castDecimal64ToFloat(
            source.low(), Int128Math.pow10Low(scale(source.type())))
        : DecimalDefinitions.castDecimal128ToFloat(
            source.low(),
            source.high(),
            Int128Math.pow10Low(scale(source.type())),
            Int128Math.pow10High(scale(source.type())));
  }

  /**
   * {@code + - * / %} with an exact {@code result} type. Decimal {@code +} and {@code -} operands
   * already have the result type, {@code %} operands have it or are widened to {@code DECIMAL(38,
   * s1)} and {@code DECIMAL(38, s2)}, as {@code /} operands are, and {@code *} operands keep their
   * own.
   */
  public static Value arithmetic(
      ScalarImplementation operator, Value left, Value right, LogicalType result) {
    ErrorSink errors = new ErrorSink();
    long ll = left.low();
    long lh = left.high();
    long rl = right.low();
    long rh = right.high();
    if (result.id() == LogicalTypeId.DECIMAL) {
      long boundLow = Int128Math.pow10Low(precision(result));
      long boundHigh = Int128Math.pow10High(precision(result));
      if (operator == ScalarImplementation.ADD) {
        long low = DecimalDefinitions.addDecimal128Low(ll, lh, rl, rh, boundLow, boundHigh);
        long high =
            DecimalDefinitions.addDecimal128High(ll, lh, rl, rh, boundLow, boundHigh, errors);
        if (errors.takeFailure()) {
          throw DecimalDefinitions.addDecimal128HighFailure(ll, lh, rl, rh, boundLow, boundHigh);
        }
        return new Value(result, low, high);
      }
      if (operator == ScalarImplementation.SUBTRACT) {
        long low = DecimalDefinitions.subtractDecimal128Low(ll, lh, rl, rh, boundLow, boundHigh);
        long high =
            DecimalDefinitions.subtractDecimal128High(ll, lh, rl, rh, boundLow, boundHigh, errors);
        if (errors.takeFailure()) {
          throw DecimalDefinitions.subtractDecimal128HighFailure(
              ll, lh, rl, rh, boundLow, boundHigh);
        }
        return new Value(result, low, high);
      }
      if (operator == ScalarImplementation.MULTIPLY) {
        boolean wideLeft = precision(left.type()) > 18;
        boolean wideRight = precision(right.type()) > 18;
        long low;
        long high;
        if (precision(result) < precision(left.type()) + precision(right.type()) + 1) {
          // Capped at precision 38: checked against the result bound.
          if (wideLeft) {
            low =
                DecimalDefinitions.multiplyDecimal128By64To128CappedLow(
                    ll, lh, rl, boundLow, boundHigh);
            high =
                DecimalDefinitions.multiplyDecimal128By64To128CappedHigh(
                    ll, lh, rl, boundLow, boundHigh, errors);
            if (errors.takeFailure()) {
              throw DecimalDefinitions.multiplyDecimal128By64To128CappedHighFailure(
                  ll, lh, rl, boundLow, boundHigh);
            }
          } else {
            low =
                DecimalDefinitions.multiplyDecimal64By128To128CappedLow(
                    ll, rl, rh, boundLow, boundHigh);
            high =
                DecimalDefinitions.multiplyDecimal64By128To128CappedHigh(
                    ll, rl, rh, boundLow, boundHigh, errors);
            if (errors.takeFailure()) {
              throw DecimalDefinitions.multiplyDecimal64By128To128CappedHighFailure(
                  ll, rl, rh, boundLow, boundHigh);
            }
          }
          return new Value(result, low, high);
        }
        if (wideLeft) {
          low = DecimalDefinitions.multiplyDecimal128By64To128Low(ll, lh, rl);
          high = DecimalDefinitions.multiplyDecimal128By64To128High(ll, lh, rl);
        } else if (wideRight) {
          low = DecimalDefinitions.multiplyDecimal64By128To128Low(ll, rl, rh);
          high = DecimalDefinitions.multiplyDecimal64By128To128High(ll, rl, rh);
        } else {
          low = DecimalDefinitions.multiplyDecimal64By64To128Low(ll, rl);
          high = DecimalDefinitions.multiplyDecimal64By64To128High(ll, rl);
        }
        return new Value(result, low, high);
      }
      if (operator == ScalarImplementation.MODULO) {
        // The 128-bit remainder definitions, which also take operands of the result type.
        long scaleDifference = scale(right.type()) - scale(left.type());
        long high =
            DecimalDefinitions.moduloDecimal128To128Wide(ll, lh, rl, rh, scaleDifference, errors);
        if (errors.takeFailure()) {
          throw DecimalDefinitions.moduloDecimal128To128WideFailure(
              ll, lh, rl, rh, scaleDifference);
        }
        return new Value(result, errors.carriedLow(), high);
      }
      if (operator == ScalarImplementation.DIVIDE) {
        // The 128-bit quotient definitions; every result width computes the same quotient.
        long exponent = scale(result) - scale(left.type()) + scale(right.type());
        long high =
            DecimalDefinitions.divideDecimal128To128Wide(
                ll, lh, rl, rh, exponent, boundLow, boundHigh, errors);
        if (errors.takeFailure()) {
          throw DecimalDefinitions.divideDecimal128To128WideFailure(
              ll, lh, rl, rh, exponent, boundLow, boundHigh);
        }
        return new Value(result, errors.carriedLow(), high);
      }
      throw new IllegalArgumentException(operator + " over decimals");
    }
    return wide(operator, result.id() == LogicalTypeId.INT128, ll, lh, rl, rh, result);
  }

  /** Negation: {@code INT128} fails at its minimum, {@code UINT128} at every non-zero value. */
  public static Value negate(Value operand) {
    long low = operand.low();
    long high = operand.high();
    ErrorSink errors = new ErrorSink();
    if (operand.type().id() == LogicalTypeId.UINT128) {
      long negatedHigh = Int128Definitions.negateUInt128High(low, high, errors);
      if (errors.takeFailure()) {
        throw Int128Definitions.negateUInt128HighFailure(low, high);
      }
      return new Value(operand.type(), Int128Definitions.negateUInt128Low(low, high), negatedHigh);
    }
    long negatedHigh = Int128Definitions.negateInt128High(low, high, errors);
    if (errors.takeFailure()) {
      throw Int128Definitions.negateInt128HighFailure(low, high);
    }
    return new Value(operand.type(), Int128Definitions.negateInt128Low(low, high), negatedHigh);
  }

  /**
   * A comparison of two values of one exact type, or of two mismatched exact types as the exact
   * comparison kernels compute it.
   */
  public static boolean compare(ScalarImplementation operator, Value left, Value right) {
    long ll = left.low();
    long lh = left.high();
    long rl = right.low();
    long rh = right.high();
    if (!left.type().equals(right.type())) {
      return compareMixed(operator, left, right);
    }
    boolean unsigned = left.type().id() == LogicalTypeId.UINT128;
    if (operator == ScalarImplementation.EQUALS) {
      return Int128Definitions.equalsInt128(ll, lh, rl, rh);
    }
    if (operator == ScalarImplementation.NOT_EQUALS) {
      return Int128Definitions.notEqualsInt128(ll, lh, rl, rh);
    }
    if (operator == ScalarImplementation.LESS_THAN) {
      return unsigned
          ? Int128Definitions.lessThanUInt128(ll, lh, rl, rh)
          : Int128Definitions.lessThanInt128(ll, lh, rl, rh);
    }
    if (operator == ScalarImplementation.LESS_THAN_EQUALS) {
      return unsigned
          ? Int128Definitions.lessThanEqualsUInt128(ll, lh, rl, rh)
          : Int128Definitions.lessThanEqualsInt128(ll, lh, rl, rh);
    }
    if (operator == ScalarImplementation.GREATER_THAN) {
      return unsigned
          ? Int128Definitions.greaterThanUInt128(ll, lh, rl, rh)
          : Int128Definitions.greaterThanInt128(ll, lh, rl, rh);
    }
    if (operator == ScalarImplementation.GREATER_THAN_EQUALS) {
      return unsigned
          ? Int128Definitions.greaterThanEqualsUInt128(ll, lh, rl, rh)
          : Int128Definitions.greaterThanEqualsInt128(ll, lh, rl, rh);
    }
    throw new IllegalArgumentException(operator + " is not a comparison");
  }

  /**
   * A comparison of two mismatched exact types through the definitions the kernel of the bound
   * comparison names: a signed value (an integer, {@code INT128} or decimal) with a {@code
   * UINT128}, either way round, or two signed values at different scales. The operand with the
   * smaller scale is multiplied by {@code 10^(scale difference)}.
   */
  private static boolean compareMixed(ScalarImplementation operator, Value left, Value right) {
    long ll = left.low();
    long lh = left.high();
    long rl = right.low();
    long rh = right.high();
    int leftScale = scaleOrZero(left.type());
    int rightScale = scaleOrZero(right.type());
    int leftExponent = Math.max(0, rightScale - leftScale);
    int rightExponent = Math.max(0, leftScale - rightScale);
    long lfl = Int128Math.pow10Low(leftExponent);
    long lfh = Int128Math.pow10High(leftExponent);
    long rfl = Int128Math.pow10Low(rightExponent);
    long rfh = Int128Math.pow10High(rightExponent);
    boolean leftUnsigned = left.type().id() == LogicalTypeId.UINT128;
    boolean rightUnsigned = right.type().id() == LogicalTypeId.UINT128;
    if (leftUnsigned && rightUnsigned) {
      throw new IllegalArgumentException("two UINT128 operands are one exact type");
    }
    if (rightUnsigned) {
      if (operator == ScalarImplementation.EQUALS) {
        return Int128Definitions.equalsInt128UInt128(ll, lh, rl, rh, rfl, rfh);
      }
      if (operator == ScalarImplementation.NOT_EQUALS) {
        return Int128Definitions.notEqualsInt128UInt128(ll, lh, rl, rh, rfl, rfh);
      }
      if (operator == ScalarImplementation.LESS_THAN) {
        return Int128Definitions.lessThanInt128UInt128(ll, lh, rl, rh, rfl, rfh);
      }
      if (operator == ScalarImplementation.LESS_THAN_EQUALS) {
        return Int128Definitions.lessThanEqualsInt128UInt128(ll, lh, rl, rh, rfl, rfh);
      }
      if (operator == ScalarImplementation.GREATER_THAN) {
        return Int128Definitions.greaterThanInt128UInt128(ll, lh, rl, rh, rfl, rfh);
      }
      if (operator == ScalarImplementation.GREATER_THAN_EQUALS) {
        return Int128Definitions.greaterThanEqualsInt128UInt128(ll, lh, rl, rh, rfl, rfh);
      }
    } else if (leftUnsigned) {
      if (operator == ScalarImplementation.EQUALS) {
        return Int128Definitions.equalsUInt128Int128(ll, lh, rl, rh, lfl, lfh);
      }
      if (operator == ScalarImplementation.NOT_EQUALS) {
        return Int128Definitions.notEqualsUInt128Int128(ll, lh, rl, rh, lfl, lfh);
      }
      if (operator == ScalarImplementation.LESS_THAN) {
        return Int128Definitions.lessThanUInt128Int128(ll, lh, rl, rh, lfl, lfh);
      }
      if (operator == ScalarImplementation.LESS_THAN_EQUALS) {
        return Int128Definitions.lessThanEqualsUInt128Int128(ll, lh, rl, rh, lfl, lfh);
      }
      if (operator == ScalarImplementation.GREATER_THAN) {
        return Int128Definitions.greaterThanUInt128Int128(ll, lh, rl, rh, lfl, lfh);
      }
      if (operator == ScalarImplementation.GREATER_THAN_EQUALS) {
        return Int128Definitions.greaterThanEqualsUInt128Int128(ll, lh, rl, rh, lfl, lfh);
      }
    } else {
      if (operator == ScalarImplementation.EQUALS) {
        return DecimalDefinitions.equalsDecimal128Scaled(ll, lh, rl, rh, lfl, lfh, rfl, rfh);
      }
      if (operator == ScalarImplementation.NOT_EQUALS) {
        return DecimalDefinitions.notEqualsDecimal128Scaled(ll, lh, rl, rh, lfl, lfh, rfl, rfh);
      }
      if (operator == ScalarImplementation.LESS_THAN) {
        return DecimalDefinitions.lessThanDecimal128Scaled(ll, lh, rl, rh, lfl, lfh, rfl, rfh);
      }
      if (operator == ScalarImplementation.LESS_THAN_EQUALS) {
        return DecimalDefinitions.lessThanEqualsDecimal128Scaled(
            ll, lh, rl, rh, lfl, lfh, rfl, rfh);
      }
      if (operator == ScalarImplementation.GREATER_THAN) {
        return DecimalDefinitions.greaterThanDecimal128Scaled(ll, lh, rl, rh, lfl, lfh, rfl, rfh);
      }
      if (operator == ScalarImplementation.GREATER_THAN_EQUALS) {
        return DecimalDefinitions.greaterThanEqualsDecimal128Scaled(
            ll, lh, rl, rh, lfl, lfh, rfl, rfh);
      }
    }
    throw new IllegalArgumentException(operator + " is not a comparison");
  }

  private static int scaleOrZero(LogicalType type) {
    return type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo info ? info.scale() : 0;
  }

  private static Value wide(
      ScalarImplementation operator,
      boolean signed,
      long ll,
      long lh,
      long rl,
      long rh,
      LogicalType result) {
    ErrorSink errors = new ErrorSink();
    long low;
    long high;
    FunctionValueException failure;
    if (operator == ScalarImplementation.ADD) {
      low =
          signed
              ? Int128Definitions.addInt128Low(ll, lh, rl, rh)
              : Int128Definitions.addUInt128Low(ll, lh, rl, rh);
      high =
          signed
              ? Int128Definitions.addInt128High(ll, lh, rl, rh, errors)
              : Int128Definitions.addUInt128High(ll, lh, rl, rh, errors);
      failure =
          signed
              ? Int128Definitions.addInt128HighFailure(ll, lh, rl, rh)
              : Int128Definitions.addUInt128HighFailure(ll, lh, rl, rh);
    } else if (operator == ScalarImplementation.SUBTRACT) {
      low =
          signed
              ? Int128Definitions.subtractInt128Low(ll, lh, rl, rh)
              : Int128Definitions.subtractUInt128Low(ll, lh, rl, rh);
      high =
          signed
              ? Int128Definitions.subtractInt128High(ll, lh, rl, rh, errors)
              : Int128Definitions.subtractUInt128High(ll, lh, rl, rh, errors);
      failure =
          signed
              ? Int128Definitions.subtractInt128HighFailure(ll, lh, rl, rh)
              : Int128Definitions.subtractUInt128HighFailure(ll, lh, rl, rh);
    } else if (operator == ScalarImplementation.MULTIPLY) {
      low =
          signed
              ? Int128Definitions.multiplyInt128Low(ll, lh, rl, rh)
              : Int128Definitions.multiplyUInt128Low(ll, lh, rl, rh);
      high =
          signed
              ? Int128Definitions.multiplyInt128High(ll, lh, rl, rh, errors)
              : Int128Definitions.multiplyUInt128High(ll, lh, rl, rh, errors);
      failure =
          signed
              ? Int128Definitions.multiplyInt128HighFailure(ll, lh, rl, rh)
              : Int128Definitions.multiplyUInt128HighFailure(ll, lh, rl, rh);
    } else if (operator == ScalarImplementation.DIVIDE) {
      low =
          signed
              ? Int128Definitions.divideInt128Low(ll, lh, rl, rh)
              : Int128Definitions.divideUInt128Low(ll, lh, rl, rh);
      high =
          signed
              ? Int128Definitions.divideInt128High(ll, lh, rl, rh, errors)
              : Int128Definitions.divideUInt128High(ll, lh, rl, rh, errors);
      failure =
          signed
              ? Int128Definitions.divideInt128HighFailure(ll, lh, rl, rh)
              : Int128Definitions.divideUInt128HighFailure(ll, lh, rl, rh);
    } else if (operator == ScalarImplementation.MODULO) {
      low =
          signed
              ? Int128Definitions.moduloInt128Low(ll, lh, rl, rh)
              : Int128Definitions.moduloUInt128Low(ll, lh, rl, rh);
      high =
          signed
              ? Int128Definitions.moduloInt128High(ll, lh, rl, rh, errors)
              : Int128Definitions.moduloUInt128High(ll, lh, rl, rh, errors);
      failure =
          signed
              ? Int128Definitions.moduloInt128HighFailure(ll, lh, rl, rh)
              : Int128Definitions.moduloUInt128HighFailure(ll, lh, rl, rh);
    } else {
      throw new IllegalArgumentException(operator + " is not arithmetic");
    }
    if (errors.takeFailure()) {
      throw failure;
    }
    return new Value(result, low, high);
  }

  private static Value toDecimal(Value source, LogicalType target, ErrorSink errors) {
    int precision = precision(target);
    int scale = scale(target);
    long boundLow = Int128Math.pow10Low(precision);
    long boundHigh = Int128Math.pow10High(precision);
    long low = source.low();
    long high = source.high();
    LogicalTypeId from = source.type().id();
    if (from == LogicalTypeId.DECIMAL) {
      // Between decimals, the 128-bit rescale computes exactly what a narrower one does: a narrow
      // value times a narrow factor never leaves the INT128 range.
      int sourceScale = scale(source.type());
      boolean up = scale >= sourceScale;
      int shift = Math.abs(scale - sourceScale);
      long factorLow = Int128Math.pow10Low(shift);
      long factorHigh = Int128Math.pow10High(shift);
      long resultLow =
          up
              ? DecimalDefinitions.upscaleDecimal128ToDecimal128Low(
                  low, high, factorLow, factorHigh, boundLow, boundHigh, sourceScale)
              : DecimalDefinitions.downscaleDecimal128ToDecimal128Low(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  boundLow,
                  boundHigh,
                  sourceScale,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
      long resultHigh =
          up
              ? DecimalDefinitions.upscaleDecimal128ToDecimal128High(
                  low, high, factorLow, factorHigh, boundLow, boundHigh, sourceScale, errors)
              : DecimalDefinitions.downscaleDecimal128ToDecimal128High(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  boundLow,
                  boundHigh,
                  sourceScale,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh),
                  errors);
      if (errors.takeFailure()) {
        throw up
            ? DecimalDefinitions.upscaleDecimal128ToDecimal128HighFailure(
                low, high, factorLow, factorHigh, boundLow, boundHigh, sourceScale)
            : DecimalDefinitions.downscaleDecimal128ToDecimal128HighFailure(
                low,
                high,
                factorLow,
                factorHigh,
                boundLow,
                boundHigh,
                sourceScale,
                DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                DivisorMagic.int128Shift(factorLow, factorHigh));
      }
      return new Value(target, resultLow, resultHigh);
    }
    long factorLow = Int128Math.pow10Low(scale);
    long factorHigh = Int128Math.pow10High(scale);
    if (from == LogicalTypeId.UINT128 && precision <= 18) {
      // A UINT128 source multiplies in UINT128 for a narrow target and fails with its message.
      long result =
          DecimalDefinitions.castUInt128ToDecimal64(low, high, factorLow, boundLow, errors);
      if (errors.takeFailure()) {
        throw DecimalDefinitions.castUInt128ToDecimal64Failure(low, high, factorLow, boundLow);
      }
      return new Value(target, result, result >> 63);
    }
    long resultLow;
    long resultHigh;
    FunctionValueException failure;
    if (from == LogicalTypeId.INT128) {
      resultLow =
          DecimalDefinitions.castInt128ToDecimal128Low(
              low, high, factorLow, factorHigh, boundLow, boundHigh);
      resultHigh =
          DecimalDefinitions.castInt128ToDecimal128High(
              low, high, factorLow, factorHigh, boundLow, boundHigh, errors);
      failure =
          DecimalDefinitions.castInt128ToDecimal128HighFailure(
              low, high, factorLow, factorHigh, boundLow, boundHigh);
    } else if (from == LogicalTypeId.UINT128) {
      resultLow =
          DecimalDefinitions.castUInt128ToDecimal128Low(
              low, high, factorLow, factorHigh, boundLow, boundHigh);
      resultHigh =
          DecimalDefinitions.castUInt128ToDecimal128High(
              low, high, factorLow, factorHigh, boundLow, boundHigh, errors);
      failure =
          DecimalDefinitions.castUInt128ToDecimal128HighFailure(
              low, high, factorLow, factorHigh, boundLow, boundHigh);
    } else if (from == LogicalTypeId.UINT64) {
      resultLow =
          DecimalDefinitions.castUInt64ToDecimal128Low(
              low, factorLow, factorHigh, boundLow, boundHigh);
      resultHigh =
          DecimalDefinitions.castUInt64ToDecimal128High(
              low, factorLow, factorHigh, boundLow, boundHigh, errors);
      failure =
          DecimalDefinitions.castUInt64ToDecimal128HighFailure(
              low, factorLow, factorHigh, boundLow, boundHigh);
    } else {
      // Every other integer fits INT64 exactly, and a value of at most 64 bits times a factor of
      // at most 10^18 never leaves the INT128 range, so only the range message can follow.
      resultLow =
          DecimalDefinitions.castInt64ToDecimal128Low(
              low, factorLow, factorHigh, boundLow, boundHigh);
      resultHigh =
          DecimalDefinitions.castInt64ToDecimal128High(
              low, factorLow, factorHigh, boundLow, boundHigh, errors);
      failure =
          DecimalDefinitions.castInt64ToDecimal128HighFailure(
              low, factorLow, factorHigh, boundLow, boundHigh);
    }
    if (errors.takeFailure()) {
      throw failure;
    }
    return new Value(target, resultLow, resultHigh);
  }

  /** A cast to an integer type of at most 64 bits, as its widened {@code long}. */
  private static long toInteger(Value source, LogicalTypeId target, ErrorSink errors) {
    long low = source.low();
    long high = source.high();
    int width = integerWidth(target);
    LogicalTypeId from = source.type().id();
    if (from == LogicalTypeId.DECIMAL) {
      long factorLow = Int128Math.pow10Low(scale(source.type()));
      long factorHigh = Int128Math.pow10High(scale(source.type()));
      long result =
          switch (width) {
            case 0 ->
                DecimalDefinitions.castDecimal128ToInt64(
                    low,
                    high,
                    factorLow,
                    factorHigh,
                    DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                    DivisorMagic.int128Shift(factorLow, factorHigh),
                    errors);
            case 1 ->
                DecimalDefinitions.castDecimal128ToInt32(
                    low,
                    high,
                    factorLow,
                    factorHigh,
                    DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                    DivisorMagic.int128Shift(factorLow, factorHigh),
                    errors);
            case 2 ->
                DecimalDefinitions.castDecimal128ToInt16(
                    low,
                    high,
                    factorLow,
                    factorHigh,
                    DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                    DivisorMagic.int128Shift(factorLow, factorHigh),
                    errors);
            case 3 ->
                DecimalDefinitions.castDecimal128ToInt8(
                    low,
                    high,
                    factorLow,
                    factorHigh,
                    DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                    DivisorMagic.int128Shift(factorLow, factorHigh),
                    errors);
            case 4 ->
                DecimalDefinitions.castDecimal128ToUInt64(
                    low,
                    high,
                    factorLow,
                    factorHigh,
                    DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                    DivisorMagic.int128Shift(factorLow, factorHigh),
                    errors);
            case 5 ->
                Integer.toUnsignedLong(
                    DecimalDefinitions.castDecimal128ToUInt32(
                        low,
                        high,
                        factorLow,
                        factorHigh,
                        DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                        DivisorMagic.int128Shift(factorLow, factorHigh),
                        errors));
            case 6 ->
                Short.toUnsignedLong(
                    DecimalDefinitions.castDecimal128ToUInt16(
                        low,
                        high,
                        factorLow,
                        factorHigh,
                        DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                        DivisorMagic.int128Shift(factorLow, factorHigh),
                        errors));
            case 7 ->
                Byte.toUnsignedLong(
                    DecimalDefinitions.castDecimal128ToUInt8(
                        low,
                        high,
                        factorLow,
                        factorHigh,
                        DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                        DivisorMagic.int128Shift(factorLow, factorHigh),
                        errors));
            default -> throw new IllegalStateException("width " + width);
          };
      if (errors.takeFailure()) {
        throw switch (width) {
          case 0 ->
              DecimalDefinitions.castDecimal128ToInt64Failure(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
          case 1 ->
              DecimalDefinitions.castDecimal128ToInt32Failure(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
          case 2 ->
              DecimalDefinitions.castDecimal128ToInt16Failure(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
          case 3 ->
              DecimalDefinitions.castDecimal128ToInt8Failure(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
          case 4 ->
              DecimalDefinitions.castDecimal128ToUInt64Failure(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
          case 5 ->
              DecimalDefinitions.castDecimal128ToUInt32Failure(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
          case 6 ->
              DecimalDefinitions.castDecimal128ToUInt16Failure(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
          case 7 ->
              DecimalDefinitions.castDecimal128ToUInt8Failure(
                  low,
                  high,
                  factorLow,
                  factorHigh,
                  DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                  DivisorMagic.int128Shift(factorLow, factorHigh));
          default -> throw new IllegalStateException("width " + width);
        };
      }
      return result;
    }
    if (from != LogicalTypeId.INT128 && from != LogicalTypeId.UINT128) {
      throw new IllegalArgumentException(source.type() + " is not an exact cast source");
    }
    boolean signed = from == LogicalTypeId.INT128;
    long result =
        switch (width) {
          case 0 ->
              signed
                  ? Int128Definitions.castInt128ToInt64(low, high, errors)
                  : Int128Definitions.castUInt128ToInt64(low, high, errors);
          case 1 ->
              signed
                  ? Int128Definitions.castInt128ToInt32(low, high, errors)
                  : Int128Definitions.castUInt128ToInt32(low, high, errors);
          case 2 ->
              signed
                  ? Int128Definitions.castInt128ToInt16(low, high, errors)
                  : Int128Definitions.castUInt128ToInt16(low, high, errors);
          case 3 ->
              signed
                  ? Int128Definitions.castInt128ToInt8(low, high, errors)
                  : Int128Definitions.castUInt128ToInt8(low, high, errors);
          case 4 ->
              signed
                  ? Int128Definitions.castInt128ToUInt64(low, high, errors)
                  : Int128Definitions.castUInt128ToUInt64(low, high, errors);
          case 5 ->
              signed
                  ? Integer.toUnsignedLong(Int128Definitions.castInt128ToUInt32(low, high, errors))
                  : Integer.toUnsignedLong(
                      Int128Definitions.castUInt128ToUInt32(low, high, errors));
          case 6 ->
              signed
                  ? Short.toUnsignedLong(Int128Definitions.castInt128ToUInt16(low, high, errors))
                  : Short.toUnsignedLong(Int128Definitions.castUInt128ToUInt16(low, high, errors));
          case 7 ->
              signed
                  ? Byte.toUnsignedLong(Int128Definitions.castInt128ToUInt8(low, high, errors))
                  : Byte.toUnsignedLong(Int128Definitions.castUInt128ToUInt8(low, high, errors));
          default -> throw new IllegalStateException("width " + width);
        };
    if (errors.takeFailure()) {
      throw switch (width) {
        case 0 ->
            signed
                ? Int128Definitions.castInt128ToInt64Failure(low, high)
                : Int128Definitions.castUInt128ToInt64Failure(low, high);
        case 1 ->
            signed
                ? Int128Definitions.castInt128ToInt32Failure(low, high)
                : Int128Definitions.castUInt128ToInt32Failure(low, high);
        case 2 ->
            signed
                ? Int128Definitions.castInt128ToInt16Failure(low, high)
                : Int128Definitions.castUInt128ToInt16Failure(low, high);
        case 3 ->
            signed
                ? Int128Definitions.castInt128ToInt8Failure(low, high)
                : Int128Definitions.castUInt128ToInt8Failure(low, high);
        case 4 ->
            signed
                ? Int128Definitions.castInt128ToUInt64Failure(low, high)
                : Int128Definitions.castUInt128ToUInt64Failure(low, high);
        case 5 ->
            signed
                ? Int128Definitions.castInt128ToUInt32Failure(low, high)
                : Int128Definitions.castUInt128ToUInt32Failure(low, high);
        case 6 ->
            signed
                ? Int128Definitions.castInt128ToUInt16Failure(low, high)
                : Int128Definitions.castUInt128ToUInt16Failure(low, high);
        case 7 ->
            signed
                ? Int128Definitions.castInt128ToUInt8Failure(low, high)
                : Int128Definitions.castUInt128ToUInt8Failure(low, high);
        default -> throw new IllegalStateException("width " + width);
      };
    }
    return result;
  }

  /** The index of an integer width of at most 64 bits: INT64 … INT8, then UINT64 … UINT8. */
  private static int integerWidth(LogicalTypeId type) {
    return switch (type.physicalType()) {
      case INT64 -> 0;
      case INT32 -> 1;
      case INT16 -> 2;
      case INT8 -> 3;
      case UINT64 -> 4;
      case UINT32 -> 5;
      case UINT16 -> 6;
      case UINT8 -> 7;
      case ANY,
          BOOL,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          STRING,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalArgumentException(type + " is not an integer width");
    };
  }

  private static int precision(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).precision();
  }

  private static int scale(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale();
  }
}
