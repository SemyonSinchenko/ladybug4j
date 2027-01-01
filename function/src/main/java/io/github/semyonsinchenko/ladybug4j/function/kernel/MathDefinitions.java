package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingMath;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.GammaMath;

/**
 * Per-value definitions of the numeric functions: {@code ABS}, {@code FLOOR}, {@code CEIL} and
 * {@code SIGN} per physical type, the {@code DOUBLE} functions ({@code SQRT}, logarithms,
 * trigonometry, {@code ROUND}, {@code EVEN}, {@code GAMMA}, {@code LGAMMA}), {@code FACTORIAL} and
 * the {@code INT64} bitwise operators. The 128-bit functions are low/high word pairs.
 *
 * <p>Floating functions use {@link StrictMath} (fdlibm), so interpreted kernels, fused stages and
 * constant folding agree bit for bit on every platform; they may differ from native's glibc results
 * in the last place. Shift distances are taken modulo 64, as Java and Spark do; native shifts by 64
 * or more are undefined behaviour in C++.
 */
public final class MathDefinitions {

  private MathDefinitions() {}

  public static long absInt64(long operand, ErrorSink errors) {
    if (operand == Long.MIN_VALUE) {
      errors.fail();
    }
    return (operand < 0 ? -operand : operand);
  }

  public static FunctionValueException absInt64Failure(long operand) {
    return FunctionValueException.overflow(
        "Cannot take the absolute value of " + operand + " within INT64 range.");
  }

  public static long floorInt64(long operand) {
    return operand;
  }

  public static long ceilInt64(long operand) {
    return operand;
  }

  public static int absInt32(int operand, ErrorSink errors) {
    if (operand == Integer.MIN_VALUE) {
      errors.fail();
    }
    return (operand < 0 ? -operand : operand);
  }

  public static FunctionValueException absInt32Failure(int operand) {
    return FunctionValueException.overflow(
        "Cannot take the absolute value of " + operand + " within INT32 range.");
  }

  public static int floorInt32(int operand) {
    return operand;
  }

  public static int ceilInt32(int operand) {
    return operand;
  }

  public static short absInt16(short operand, ErrorSink errors) {
    if (operand == Short.MIN_VALUE) {
      errors.fail();
    }
    return (short) (operand < 0 ? -operand : operand);
  }

  public static FunctionValueException absInt16Failure(short operand) {
    return FunctionValueException.overflow(
        "Cannot take the absolute value of " + operand + " within INT16 range.");
  }

  public static short floorInt16(short operand) {
    return operand;
  }

  public static short ceilInt16(short operand) {
    return operand;
  }

  public static byte absInt8(byte operand, ErrorSink errors) {
    if (operand == Byte.MIN_VALUE) {
      errors.fail();
    }
    return (byte) (operand < 0 ? -operand : operand);
  }

  public static FunctionValueException absInt8Failure(byte operand) {
    return FunctionValueException.overflow(
        "Cannot take the absolute value of " + operand + " within INT8 range.");
  }

  public static byte floorInt8(byte operand) {
    return operand;
  }

  public static byte ceilInt8(byte operand) {
    return operand;
  }

  public static long absUInt64(long operand) {
    return operand;
  }

  public static long floorUInt64(long operand) {
    return operand;
  }

  public static long ceilUInt64(long operand) {
    return operand;
  }

  public static int absUInt32(int operand) {
    return operand;
  }

  public static int floorUInt32(int operand) {
    return operand;
  }

  public static int ceilUInt32(int operand) {
    return operand;
  }

  public static short absUInt16(short operand) {
    return operand;
  }

  public static short floorUInt16(short operand) {
    return operand;
  }

  public static short ceilUInt16(short operand) {
    return operand;
  }

  public static byte absUInt8(byte operand) {
    return operand;
  }

  public static byte floorUInt8(byte operand) {
    return operand;
  }

  public static byte ceilUInt8(byte operand) {
    return operand;
  }

  public static float absFloat(float operand) {
    return StrictMath.abs(operand);
  }

  public static float floorFloat(float operand) {
    return (float) StrictMath.floor(operand);
  }

  public static float ceilFloat(float operand) {
    return (float) StrictMath.ceil(operand);
  }

  /** Native {@code (x > 0) - (x < 0)}: 0 for NaN. */
  public static long signFloat(float operand) {
    return operand > 0 ? 1L : operand < 0 ? -1L : 0L;
  }

  public static double absDouble(double operand) {
    return StrictMath.abs(operand);
  }

  public static double floorDouble(double operand) {
    return StrictMath.floor(operand);
  }

  public static double ceilDouble(double operand) {
    return StrictMath.ceil(operand);
  }

  /** Native {@code (x > 0) - (x < 0)}: 0 for NaN. */
  public static long signDouble(double operand) {
    return operand > 0 ? 1L : operand < 0 ? -1L : 0L;
  }

  public static long absInt128Low(long operandLow, long operandHigh) {
    return operandHigh < 0 ? Int128Math.negateLow(operandLow) : operandLow;
  }

  public static long absInt128High(long operandLow, long operandHigh, ErrorSink errors) {
    if (operandHigh == Long.MIN_VALUE && operandLow == 0) {
      errors.fail();
    }
    return operandHigh < 0 ? Int128Math.negateHigh(operandLow, operandHigh) : operandHigh;
  }

  public static FunctionValueException absInt128HighFailure(long operandLow, long operandHigh) {
    return FunctionValueException.overflow("INT128 is out of range: cannot negate INT128_MIN");
  }

  public static long floorInt128Low(long operandLow, long operandHigh) {
    return operandLow;
  }

  public static long floorInt128High(long operandLow, long operandHigh) {
    return operandHigh;
  }

  public static long ceilInt128Low(long operandLow, long operandHigh) {
    return operandLow;
  }

  public static long ceilInt128High(long operandLow, long operandHigh) {
    return operandHigh;
  }

  public static long absUInt128Low(long operandLow, long operandHigh) {
    return operandLow;
  }

  public static long absUInt128High(long operandLow, long operandHigh) {
    return operandHigh;
  }

  public static long floorUInt128Low(long operandLow, long operandHigh) {
    return operandLow;
  }

  public static long floorUInt128High(long operandLow, long operandHigh) {
    return operandHigh;
  }

  public static long ceilUInt128Low(long operandLow, long operandHigh) {
    return operandLow;
  }

  public static long ceilUInt128High(long operandLow, long operandHigh) {
    return operandHigh;
  }

  public static long signInt64(long operand) {
    return operand > 0 ? 1L : operand < 0 ? -1L : 0L;
  }

  public static double sqrtDouble(double operand) {
    return StrictMath.sqrt(operand);
  }

  public static double cbrtDouble(double operand) {
    return StrictMath.cbrt(operand);
  }

  /**
   * The logarithms of a negative operand are the positive quiet NaN, as glibc returns them; the x86
   * default NaN that a plain {@code 0 / 0} would give has its sign bit set.
   */
  public static double lnDouble(double operand) {
    return operand < 0 ? Double.NaN : StrictMath.log(operand);
  }

  public static double log10Double(double operand) {
    return operand < 0 ? Double.NaN : StrictMath.log10(operand);
  }

  /** Exact for powers of two, the natural logarithm over {@code ln 2} otherwise. */
  public static double log2Double(double operand) {
    int exponent = StrictMath.getExponent(operand);
    boolean powerOfTwo = operand > 0 && operand == StrictMath.scalb(1.0, exponent);
    double logarithm =
        powerOfTwo ? (double) exponent : StrictMath.log(operand) / 0.6931471805599453;
    return operand < 0 ? Double.NaN : logarithm;
  }

  public static double sinDouble(double operand) {
    return StrictMath.sin(operand);
  }

  public static double cosDouble(double operand) {
    return StrictMath.cos(operand);
  }

  public static double tanDouble(double operand) {
    return StrictMath.tan(operand);
  }

  /** Native {@code 1 / tan(x)}. */
  public static double cotDouble(double operand) {
    return 1.0 / StrictMath.tan(operand);
  }

  /** Outside [-1, 1] the positive quiet NaN, as glibc returns it. */
  public static double asinDouble(double operand) {
    return StrictMath.abs(operand) > 1 ? Double.NaN : StrictMath.asin(operand);
  }

  /** Outside [-1, 1] the positive quiet NaN, as glibc returns it. */
  public static double acosDouble(double operand) {
    return StrictMath.abs(operand) > 1 ? Double.NaN : StrictMath.acos(operand);
  }

  public static double atanDouble(double operand) {
    return StrictMath.atan(operand);
  }

  /**
   * glibc's {@code atan2(y, x)} returns {@code x + y} for a NaN operand, which x86-64 evaluates to
   * {@code x}'s NaN when both are NaN; Java's order of that addition depends on the JIT tier, so
   * the NaN operand is returned explicitly, quieted ({@code x + x}), the right one first.
   */
  public static double atan2Double(double left, double right) {
    return right != right
        ? right + right
        : left != left ? left + left : StrictMath.atan2(left, right);
  }

  /** Native {@code x * 180 / M_PI}, in that order. */
  public static double degreesDouble(double operand) {
    return operand * 180.0 / 3.141592653589793;
  }

  /** Native {@code PI()}: {@code M_PI}. */
  public static double piDouble() {
    return 3.141592653589793;
  }

  /** Native {@code x * M_PI / 180}, in that order. */
  public static double radiansDouble(double operand) {
    return operand * 3.141592653589793 / 180.0;
  }

  /** Native {@code EVEN}: away from zero to an integer, then to the next even one. */
  public static double evenDouble(double operand) {
    double rounded = operand >= 0 ? StrictMath.ceil(operand) : StrictMath.floor(operand);
    double step = operand >= 0 ? 1.0 : -1.0;
    return StrictMath.floor(rounded / 2) * 2 != rounded ? rounded + step : rounded;
  }

  /**
   * Native {@code round(x * 10^d) / 10^d} with C {@code round}, halves away from zero; the power is
   * glibc {@code pow}, see {@link FloatingMath#power}.
   */
  public static double gammaDouble(double operand) {
    return GammaMath.gamma(operand);
  }

  public static double lgammaDouble(double operand) {
    return GammaMath.logGamma(operand);
  }

  public static double roundDouble(double left, long right) {
    double multiplier = FloatingMath.power(10.0, (double) right);
    double scaled = left * multiplier;
    double magnitude = StrictMath.abs(scaled);
    double whole = StrictMath.floor(magnitude);
    double rounded = magnitude - whole >= 0.5 ? whole + 1.0 : whole;
    return Math.copySign(rounded, scaled) / multiplier;
  }

  /**
   * The product 2 * ... * n, 1 for n below 2 as in native; fails above 20, where native wraps
   * (recorded in {@code upstream-defects.md}).
   */
  public static long factorialInt64(long operand, ErrorSink errors) {
    if (operand > 20) {
      errors.fail();
    }
    return MathTables.factorial(operand);
  }

  public static FunctionValueException factorialInt64Failure(long operand) {
    return FunctionValueException.overflow(
        "FACTORIAL of " + operand + " is out of the INT64 range.");
  }

  public static long bitwiseAndInt64(long left, long right) {
    return left & right;
  }

  public static long bitwiseOrInt64(long left, long right) {
    return left | right;
  }

  public static long bitwiseXorInt64(long left, long right) {
    return left ^ right;
  }

  public static long bitshiftLeftInt64(long left, long right) {
    return left << right;
  }

  public static long bitshiftRightInt64(long left, long right) {
    return left >> right;
  }
}
