package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.function.kernel.DecimalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.DivisorMagic;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.MathDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.util.List;

/**
 * Constant folding of the numeric functions through their per-value definitions, so a folded
 * constant equals the kernel's value; a failing definition fails binding with the kernel's message.
 * Arguments are non-null and already cast to the overload's parameter types.
 */
final class NumericFolder {

  private NumericFolder() {}

  static BoundValue fold(ScalarFunctionExpression function, List<BoundValue> arguments) {
    ScalarImplementation implementation = function.overload().scalarImplementation();
    BoundValue first = arguments.isEmpty() ? null : arguments.get(0);
    if (implementation == ScalarImplementation.PI) {
      return new BoundValue.DoubleValue(3.141592653589793);
    }
    if (implementation == ScalarImplementation.XOR) {
      return new BoundValue.BooleanValue(
          ((BoundValue.BooleanValue) first).value()
              != ((BoundValue.BooleanValue) arguments.get(1)).value());
    }
    if (first instanceof BoundValue.DecimalValue decimal) {
      return decimal(function, implementation, decimal);
    }
    if (first instanceof BoundValue.Int128Value value) {
      return int128(function, implementation, value);
    }
    if (first instanceof BoundValue.Uint128Value value) {
      // ABS, FLOOR and CEIL of an unsigned 128-bit value are the value.
      return value;
    }
    if (implementation == ScalarImplementation.ABS
        || implementation == ScalarImplementation.FLOOR
        || implementation == ScalarImplementation.CEIL) {
      return sameType(function, implementation, first);
    }
    if (implementation == ScalarImplementation.SIGN) {
      long sign;
      if (first instanceof BoundValue.DoubleValue value) {
        sign = MathDefinitions.signDouble(value.value());
      } else if (first instanceof BoundValue.FloatValue value) {
        sign = MathDefinitions.signFloat(value.value());
      } else {
        sign = MathDefinitions.signInt64(((BoundValue.IntegerValue) first).value());
      }
      return new BoundValue.IntegerValue(LogicalTypeId.INT64, sign);
    }
    if (implementation == ScalarImplementation.FACTORIAL) {
      long operand = ((BoundValue.IntegerValue) first).value();
      ErrorSink errors = new ErrorSink();
      long result = MathDefinitions.factorialInt64(operand, errors);
      if (errors.takeFailure()) {
        throw new BinderException(
            MathDefinitions.factorialInt64Failure(operand).nativeMessage(), function.span());
      }
      return new BoundValue.IntegerValue(LogicalTypeId.INT64, result);
    }
    if (implementation == ScalarImplementation.ROUND) {
      return new BoundValue.DoubleValue(
          MathDefinitions.roundDouble(
              ((BoundValue.DoubleValue) first).value(),
              ((BoundValue.IntegerValue) arguments.get(1)).value()));
    }
    if (implementation == ScalarImplementation.ATAN2) {
      return new BoundValue.DoubleValue(
          MathDefinitions.atan2Double(
              ((BoundValue.DoubleValue) first).value(),
              ((BoundValue.DoubleValue) arguments.get(1)).value()));
    }
    if (first instanceof BoundValue.IntegerValue left) {
      long right = ((BoundValue.IntegerValue) arguments.get(1)).value();
      return new BoundValue.IntegerValue(
          LogicalTypeId.INT64, bitwise(implementation, left.value(), right));
    }
    return new BoundValue.DoubleValue(
        unaryDouble(implementation, ((BoundValue.DoubleValue) first).value()));
  }

  /** {@code ABS}, {@code FLOOR} or {@code CEIL} of an {@code INT128}: the definitions' words. */
  private static BoundValue int128(
      ScalarFunctionExpression function,
      ScalarImplementation implementation,
      BoundValue.Int128Value value) {
    if (implementation != ScalarImplementation.ABS) {
      return value;
    }
    ErrorSink errors = new ErrorSink();
    long high = MathDefinitions.absInt128High(value.low(), value.high(), errors);
    if (errors.takeFailure()) {
      throw new BinderException(
          MathDefinitions.absInt128HighFailure(value.low(), value.high()).nativeMessage(),
          function.span());
    }
    return new BoundValue.Int128Value(
        MathDefinitions.absInt128Low(value.low(), value.high()), high);
  }

  /**
   * {@code ABS}, {@code FLOOR} or {@code CEIL} of a decimal, in the 128-bit words every decimal
   * width folds in: the definitions of the {@code INT128} width give the same value as the narrower
   * ones, and the result type is the function's.
   */
  private static BoundValue decimal(
      ScalarFunctionExpression function,
      ScalarImplementation implementation,
      BoundValue.DecimalValue value) {
    long low = value.low();
    long high = value.high();
    if (implementation == ScalarImplementation.ABS) {
      // A decimal's magnitude is below 10^38, so the INT128_MIN failure cannot occur.
      return new BoundValue.DecimalValue(
          MathDefinitions.absInt128Low(low, high),
          MathDefinitions.absInt128High(low, high, new ErrorSink()),
          function.type());
    }
    int scale = ((LogicalType.DecimalTypeInfo) value.type().extraTypeInfo()).scale();
    long factorLow = Int128Math.pow10Low(scale);
    long factorHigh = Int128Math.pow10High(scale);
    boolean floor = implementation == ScalarImplementation.DECIMAL_FLOOR;
    return new BoundValue.DecimalValue(
        floor
            ? DecimalDefinitions.floorDecimal128Low(
                low,
                high,
                factorLow,
                factorHigh,
                DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                DivisorMagic.int128Shift(factorLow, factorHigh))
            : DecimalDefinitions.ceilDecimal128Low(
                low,
                high,
                factorLow,
                factorHigh,
                DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                DivisorMagic.int128Shift(factorLow, factorHigh)),
        floor
            ? DecimalDefinitions.floorDecimal128High(
                low,
                high,
                factorLow,
                factorHigh,
                DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                DivisorMagic.int128Shift(factorLow, factorHigh))
            : DecimalDefinitions.ceilDecimal128High(
                low,
                high,
                factorLow,
                factorHigh,
                DivisorMagic.int128Reciprocal(factorLow, factorHigh),
                DivisorMagic.int128Shift(factorLow, factorHigh)),
        function.type());
  }

  private static BoundValue sameType(
      ScalarFunctionExpression function, ScalarImplementation implementation, BoundValue operand) {
    if (operand instanceof BoundValue.DoubleValue value) {
      double v = value.value();
      return new BoundValue.DoubleValue(
          implementation == ScalarImplementation.ABS
              ? MathDefinitions.absDouble(v)
              : implementation == ScalarImplementation.FLOOR
                  ? MathDefinitions.floorDouble(v)
                  : MathDefinitions.ceilDouble(v));
    }
    if (operand instanceof BoundValue.FloatValue value) {
      float v = value.value();
      return new BoundValue.FloatValue(
          implementation == ScalarImplementation.ABS
              ? MathDefinitions.absFloat(v)
              : implementation == ScalarImplementation.FLOOR
                  ? MathDefinitions.floorFloat(v)
                  : MathDefinitions.ceilFloat(v));
    }
    BoundValue.IntegerValue integer = (BoundValue.IntegerValue) operand;
    LogicalTypeId type = function.overload().returnType();
    long value = integer.value();
    if (implementation != ScalarImplementation.ABS || value >= 0 || !signed(type)) {
      return new BoundValue.IntegerValue(type, value);
    }
    if (value == minimum(type)) {
      FunctionValueException failure =
          type == LogicalTypeId.INT8
              ? MathDefinitions.absInt8Failure((byte) value)
              : type == LogicalTypeId.INT16
                  ? MathDefinitions.absInt16Failure((short) value)
                  : type == LogicalTypeId.INT32
                      ? MathDefinitions.absInt32Failure((int) value)
                      : MathDefinitions.absInt64Failure(value);
      throw new BinderException(failure.nativeMessage(), function.span());
    }
    return new BoundValue.IntegerValue(type, -value);
  }

  private static boolean signed(LogicalTypeId type) {
    return type == LogicalTypeId.INT64
        || type == LogicalTypeId.SERIAL
        || type == LogicalTypeId.INT32
        || type == LogicalTypeId.INT16
        || type == LogicalTypeId.INT8;
  }

  private static long minimum(LogicalTypeId type) {
    if (type == LogicalTypeId.INT32) {
      return Integer.MIN_VALUE;
    }
    if (type == LogicalTypeId.INT16) {
      return Short.MIN_VALUE;
    }
    if (type == LogicalTypeId.INT8) {
      return Byte.MIN_VALUE;
    }
    return Long.MIN_VALUE;
  }

  /** The kernel's type name in the overflow message: {@code SERIAL} computes as {@code INT64}. */
  private static long bitwise(ScalarImplementation implementation, long left, long right) {
    if (implementation == ScalarImplementation.BITWISE_AND) {
      return MathDefinitions.bitwiseAndInt64(left, right);
    }
    if (implementation == ScalarImplementation.BITWISE_OR) {
      return MathDefinitions.bitwiseOrInt64(left, right);
    }
    if (implementation == ScalarImplementation.BITWISE_XOR) {
      return MathDefinitions.bitwiseXorInt64(left, right);
    }
    if (implementation == ScalarImplementation.BITSHIFT_LEFT) {
      return MathDefinitions.bitshiftLeftInt64(left, right);
    }
    if (implementation == ScalarImplementation.BITSHIFT_RIGHT) {
      return MathDefinitions.bitshiftRightInt64(left, right);
    }
    throw new IllegalStateException("not a bitwise function: " + implementation);
  }

  /** The {@code DOUBLE -> DOUBLE} functions. */
  static double unaryDouble(ScalarImplementation implementation, double v) {
    if (implementation == ScalarImplementation.SQRT) {
      return MathDefinitions.sqrtDouble(v);
    }
    if (implementation == ScalarImplementation.CBRT) {
      return MathDefinitions.cbrtDouble(v);
    }
    if (implementation == ScalarImplementation.LN) {
      return MathDefinitions.lnDouble(v);
    }
    if (implementation == ScalarImplementation.LOG10) {
      return MathDefinitions.log10Double(v);
    }
    if (implementation == ScalarImplementation.LOG2) {
      return MathDefinitions.log2Double(v);
    }
    if (implementation == ScalarImplementation.SIN) {
      return MathDefinitions.sinDouble(v);
    }
    if (implementation == ScalarImplementation.COS) {
      return MathDefinitions.cosDouble(v);
    }
    if (implementation == ScalarImplementation.TAN) {
      return MathDefinitions.tanDouble(v);
    }
    if (implementation == ScalarImplementation.COT) {
      return MathDefinitions.cotDouble(v);
    }
    if (implementation == ScalarImplementation.ASIN) {
      return MathDefinitions.asinDouble(v);
    }
    if (implementation == ScalarImplementation.ACOS) {
      return MathDefinitions.acosDouble(v);
    }
    if (implementation == ScalarImplementation.ATAN) {
      return MathDefinitions.atanDouble(v);
    }
    if (implementation == ScalarImplementation.DEGREES) {
      return MathDefinitions.degreesDouble(v);
    }
    if (implementation == ScalarImplementation.RADIANS) {
      return MathDefinitions.radiansDouble(v);
    }
    if (implementation == ScalarImplementation.EVEN) {
      return MathDefinitions.evenDouble(v);
    }
    if (implementation == ScalarImplementation.GAMMA) {
      return MathDefinitions.gammaDouble(v);
    }
    if (implementation == ScalarImplementation.LGAMMA) {
      return MathDefinitions.lgammaDouble(v);
    }
    throw new IllegalStateException("not a DOUBLE function: " + implementation);
  }
}
