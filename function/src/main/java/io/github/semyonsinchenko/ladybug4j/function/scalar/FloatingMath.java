package io.github.semyonsinchenko.ladybug4j.function.scalar;

/**
 * Native's floating {@code %} and {@code ^} where Java's operators differ: C {@code fmod} and glibc
 * {@code pow} on x86-64, including the NaN each returns. Called by the {@code
 * ArithmeticDefinitions} bodies; the rules below are the ones the native expression fixture records
 * (see {@code fixtures/native-v49/provenance/floating-native-facts.md}).
 *
 * <ul>
 *   <li>A NaN operand propagates quieted, the left one first; when both are NaN and the left has
 *       its sign bit set, the right one. An invalid operation returns the default NaN, sign bit
 *       set.
 *   <li>{@code fmod}: an infinite dividend or a zero divisor is invalid.
 *   <li>{@code pow}: {@code pow(x, ±0)} and {@code pow(1, y)} are 1 and {@code pow(-1, ±inf)} is 1,
 *       NaN operands included, as C99 defines; a NaN base with an odd integer exponent gives the
 *       NaN's positive form. Finite results come from {@code StrictMath.pow} (fdlibm), which may
 *       differ from glibc by an ulp (design P5).
 * </ul>
 */
public final class FloatingMath {

  private static final long DOUBLE_QUIET_BIT = 0x0008000000000000L;
  private static final int FLOAT_QUIET_BIT = 0x00400000;
  private static final double DOUBLE_DEFAULT_NAN = Double.longBitsToDouble(0xfff8000000000000L);
  private static final float FLOAT_DEFAULT_NAN = Float.intBitsToFloat(0xffc00000);

  private FloatingMath() {}

  /** C {@code fmod} over {@code DOUBLE}. */
  public static double modulo(double left, double right) {
    if (left != left || right != right) {
      return propagate(left, right);
    }
    if (Double.isInfinite(left) || right == 0) {
      return DOUBLE_DEFAULT_NAN;
    }
    return left % right;
  }

  /** C {@code fmodf} over {@code FLOAT}. */
  public static float modulo(float left, float right) {
    if (left != left || right != right) {
      boolean leftNan = left != left;
      boolean leftFirst = leftNan && (right == right || Float.floatToRawIntBits(left) >= 0);
      float nan = leftFirst ? left : right;
      return Float.intBitsToFloat(Float.floatToRawIntBits(nan) | FLOAT_QUIET_BIT);
    }
    if (Float.isInfinite(left) || right == 0) {
      return FLOAT_DEFAULT_NAN;
    }
    return left % right;
  }

  /** glibc {@code pow}. */
  public static double power(double base, double exponent) {
    if (exponent == 0 || base == 1 || (base == -1 && Double.isInfinite(exponent))) {
      return 1.0;
    }
    if (base != base) {
      double quiet = quiet(base);
      return exponent == exponent && isOddInteger(exponent) ? Math.abs(quiet) : quiet;
    }
    if (exponent != exponent) {
      return quiet(exponent);
    }
    double result = StrictMath.pow(base, exponent);
    return result != result ? DOUBLE_DEFAULT_NAN : result;
  }

  private static boolean isOddInteger(double value) {
    return Math.abs(value) < 9.007199254740992E15
        && (long) value == value
        && ((long) value & 1) != 0;
  }

  private static double propagate(double left, double right) {
    boolean leftNan = left != left;
    boolean leftFirst = leftNan && (right == right || Double.doubleToRawLongBits(left) >= 0);
    return quiet(leftFirst ? left : right);
  }

  private static double quiet(double nan) {
    return Double.longBitsToDouble(Double.doubleToRawLongBits(nan) | DOUBLE_QUIET_BIT);
  }
}
