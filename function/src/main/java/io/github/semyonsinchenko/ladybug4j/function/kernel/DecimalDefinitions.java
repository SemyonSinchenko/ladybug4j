package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.DecimalDivision;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DecimalText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;

/**
 * The per-value decimal arithmetic and casts of native {@code DecimalFunction} and {@code
 * cast_decimal.h}, one definition per physical width ({@code Decimal16} {@code short}, {@code
 * Decimal32} {@code int}, {@code Decimal64} {@code long}, {@code Decimal128} two words, low first),
 * never per precision or scale. A definition takes the precision bound {@code 10^p} of its result
 * and the rescaling factor {@code 10^k} as trailing {@code long} arguments, two words each when the
 * computation is 128-bit; the kernel passes them from the bound types, and a fused stage inlines
 * them as constants. A downscaling cast also takes the source scale, which only its failure message
 * reads. A definition that divides by the factor ({@code FLOOR}, {@code CEIL}, downscaling casts,
 * casts to an integer) takes the factor's reciprocal last, and divides through {@link
 * DivisorMagic}: a one-word computation its magic number and shift, a two-word one its {@code
 * int128Reciprocal} and shift; reciprocal 0 divides. A 128-bit result is a {@code ...Low} and
 * {@code ...High} pair, as in {@link Int128Definitions}.
 *
 * <p>Results are exact: where native computes in a narrower type and wraps, or rounds a floating
 * value twice, the definition fails or rounds once instead. A decimal's comparison, {@code %},
 * negation, hash and order key are the definitions of its physical integer type, because its stored
 * integers never reach that type's limits.
 *
 * <p>Shape rule: see {@link ComparisonDefinitions}.
 */
public final class DecimalDefinitions {

  private DecimalDefinitions() {}

  // Exact comparisons of two INT128-backed values at different scales, a decimal with a decimal or
  // an INT128, where native compares DOUBLE casts: the operand with the smaller
  // scale is multiplied by 10^(scale difference), the other by 1. See Int128Math.compareScaled.

  public static boolean equalsDecimal128Scaled(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            rightFactorLow,
            rightFactorHigh)
        == 0;
  }

  public static boolean notEqualsDecimal128Scaled(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            rightFactorLow,
            rightFactorHigh)
        != 0;
  }

  public static boolean lessThanDecimal128Scaled(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            rightFactorLow,
            rightFactorHigh)
        < 0;
  }

  public static boolean lessThanEqualsDecimal128Scaled(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            rightFactorLow,
            rightFactorHigh)
        <= 0;
  }

  public static boolean greaterThanDecimal128Scaled(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            rightFactorLow,
            rightFactorHigh)
        > 0;
  }

  public static boolean greaterThanEqualsDecimal128Scaled(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            rightFactorLow,
            rightFactorHigh)
        >= 0;
  }

  // + and -: both operands already have the result type, so the sum is exact in the
  // result's physical width (or two words) and only its magnitude is checked.

  public static short addDecimal16(short left, short right, long bound, ErrorSink errors) {
    long result = (long) left + right;
    if (result >= bound || result <= -bound) {
      errors.fail();
    }
    return (short) result;
  }

  public static FunctionValueException addDecimal16Failure(short left, short right, long bound) {
    return FunctionValueException.overflow("Decimal Addition result is out of range");
  }

  public static int addDecimal32(int left, int right, long bound, ErrorSink errors) {
    long result = (long) left + right;
    if (result >= bound || result <= -bound) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException addDecimal32Failure(int left, int right, long bound) {
    return FunctionValueException.overflow("Decimal Addition result is out of range");
  }

  public static long addDecimal64(long left, long right, long bound, ErrorSink errors) {
    long result = left + right;
    if (result >= bound || result <= -bound) {
      errors.fail();
    }
    return result;
  }

  public static FunctionValueException addDecimal64Failure(long left, long right, long bound) {
    return FunctionValueException.overflow("Decimal Addition result is out of range");
  }

  public static long addDecimal128Low(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long boundLow, long boundHigh) {
    return Int128Math.addLow(leftLow, rightLow);
  }

  public static long addDecimal128High(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    long low = Int128Math.addLow(leftLow, rightLow);
    long high = Int128Math.addHigh(leftLow, leftHigh, rightLow, rightHigh);
    if (Int128Math.addOverflows(leftLow, leftHigh, rightLow, rightHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException addDecimal128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long boundLow, long boundHigh) {
    return FunctionValueException.overflow("Decimal Addition result is out of range");
  }

  public static short subtractDecimal16(short left, short right, long bound, ErrorSink errors) {
    long result = (long) left - right;
    if (result >= bound || result <= -bound) {
      errors.fail();
    }
    return (short) result;
  }

  public static FunctionValueException subtractDecimal16Failure(
      short left, short right, long bound) {
    return FunctionValueException.overflow("Decimal Subtraction result is out of range");
  }

  public static int subtractDecimal32(int left, int right, long bound, ErrorSink errors) {
    long result = (long) left - right;
    if (result >= bound || result <= -bound) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException subtractDecimal32Failure(int left, int right, long bound) {
    return FunctionValueException.overflow("Decimal Subtraction result is out of range");
  }

  public static long subtractDecimal64(long left, long right, long bound, ErrorSink errors) {
    long result = left - right;
    if (result >= bound || result <= -bound) {
      errors.fail();
    }
    return result;
  }

  public static FunctionValueException subtractDecimal64Failure(long left, long right, long bound) {
    return FunctionValueException.overflow("Decimal Subtraction result is out of range");
  }

  public static long subtractDecimal128Low(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long boundLow, long boundHigh) {
    return Int128Math.subtractLow(leftLow, rightLow);
  }

  public static long subtractDecimal128High(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    long low = Int128Math.subtractLow(leftLow, rightLow);
    long high = Int128Math.subtractHigh(leftLow, leftHigh, rightLow, rightHigh);
    if (Int128Math.subtractOverflows(leftLow, leftHigh, rightLow, rightHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException subtractDecimal128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long boundLow, long boundHigh) {
    return FunctionValueException.overflow("Decimal Subtraction result is out of range");
  }

  // *: the operands keep their types and the result precision is p1 + p2 + 1, so the
  // exact product always fits the result's physical width (the capped products follow below).

  public static short multiplyDecimal16By16To16(short left, short right) {
    return (short) ((long) left * right);
  }

  public static int multiplyDecimal16By16To32(short left, short right) {
    return (int) ((long) left * right);
  }

  public static int multiplyDecimal16By32To32(short left, int right) {
    return (int) ((long) left * right);
  }

  public static long multiplyDecimal16By32To64(short left, int right) {
    return (long) left * right;
  }

  public static long multiplyDecimal16By64To64(short left, long right) {
    return (long) left * right;
  }

  public static long multiplyDecimal16By64To128Low(short left, long right) {
    return (long) left * right;
  }

  public static long multiplyDecimal16By64To128High(short left, long right) {
    return Math.multiplyHigh(left, right);
  }

  public static long multiplyDecimal16By128To128Low(short left, long rightLow, long rightHigh) {
    return Int128Math.multiplyLow(left, rightLow);
  }

  public static long multiplyDecimal16By128To128High(short left, long rightLow, long rightHigh) {
    return Int128Math.multiplyHigh(left, (left < 0 ? -1L : 0L), rightLow, rightHigh);
  }

  public static int multiplyDecimal32By16To32(int left, short right) {
    return (int) ((long) left * right);
  }

  public static long multiplyDecimal32By16To64(int left, short right) {
    return (long) left * right;
  }

  public static long multiplyDecimal32By32To64(int left, int right) {
    return (long) left * right;
  }

  public static long multiplyDecimal32By32To128Low(int left, int right) {
    return (long) left * right;
  }

  public static long multiplyDecimal32By32To128High(int left, int right) {
    return Math.multiplyHigh(left, right);
  }

  public static long multiplyDecimal32By64To64(int left, long right) {
    return (long) left * right;
  }

  public static long multiplyDecimal32By64To128Low(int left, long right) {
    return (long) left * right;
  }

  public static long multiplyDecimal32By64To128High(int left, long right) {
    return Math.multiplyHigh(left, right);
  }

  public static long multiplyDecimal32By128To128Low(int left, long rightLow, long rightHigh) {
    return Int128Math.multiplyLow(left, rightLow);
  }

  public static long multiplyDecimal32By128To128High(int left, long rightLow, long rightHigh) {
    return Int128Math.multiplyHigh(left, (left < 0 ? -1L : 0L), rightLow, rightHigh);
  }

  public static long multiplyDecimal64By16To64(long left, short right) {
    return (long) left * right;
  }

  public static long multiplyDecimal64By16To128Low(long left, short right) {
    return (long) left * right;
  }

  public static long multiplyDecimal64By16To128High(long left, short right) {
    return Math.multiplyHigh(left, right);
  }

  public static long multiplyDecimal64By32To64(long left, int right) {
    return (long) left * right;
  }

  public static long multiplyDecimal64By32To128Low(long left, int right) {
    return (long) left * right;
  }

  public static long multiplyDecimal64By32To128High(long left, int right) {
    return Math.multiplyHigh(left, right);
  }

  public static long multiplyDecimal64By64To128Low(long left, long right) {
    return (long) left * right;
  }

  public static long multiplyDecimal64By64To128High(long left, long right) {
    return Math.multiplyHigh(left, right);
  }

  public static long multiplyDecimal64By128To128Low(long left, long rightLow, long rightHigh) {
    return Int128Math.multiplyLow(left, rightLow);
  }

  public static long multiplyDecimal64By128To128High(long left, long rightLow, long rightHigh) {
    return Int128Math.multiplyHigh(left, (left < 0 ? -1L : 0L), rightLow, rightHigh);
  }

  public static long multiplyDecimal128By16To128Low(long leftLow, long leftHigh, short right) {
    return Int128Math.multiplyLow(leftLow, right);
  }

  public static long multiplyDecimal128By16To128High(long leftLow, long leftHigh, short right) {
    return Int128Math.multiplyHigh(leftLow, leftHigh, right, (right < 0 ? -1L : 0L));
  }

  public static long multiplyDecimal128By32To128Low(long leftLow, long leftHigh, int right) {
    return Int128Math.multiplyLow(leftLow, right);
  }

  public static long multiplyDecimal128By32To128High(long leftLow, long leftHigh, int right) {
    return Int128Math.multiplyHigh(leftLow, leftHigh, right, (right < 0 ? -1L : 0L));
  }

  public static long multiplyDecimal128By64To128Low(long leftLow, long leftHigh, long right) {
    return Int128Math.multiplyLow(leftLow, right);
  }

  public static long multiplyDecimal128By64To128High(long leftLow, long leftHigh, long right) {
    return Int128Math.multiplyHigh(leftLow, leftHigh, right, (right < 0 ? -1L : 0L));
  }

  // * capped at precision 38: an integer operand's DECIMAL(d, 0) can take the
  // product past precision 38 where native binds, so the result precision is capped and the
  // product checked against the result bound 10^38, a 128-bit product of one narrow and one
  // 128-bit operand. A product beyond the INT128 range fails too.

  public static long multiplyDecimal16By128To128CappedLow(
      short left, long rightLow, long rightHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(left, rightLow);
  }

  public static long multiplyDecimal16By128To128CappedHigh(
      short left, long rightLow, long rightHigh, long boundLow, long boundHigh, ErrorSink errors) {
    long leftHigh = left < 0 ? -1L : 0L;
    long low = Int128Math.multiplyLow(left, rightLow);
    long high = Int128Math.multiplyHigh(left, leftHigh, rightLow, rightHigh);
    if (Int128Math.multiplyOverflows(left, leftHigh, rightLow, rightHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException multiplyDecimal16By128To128CappedHighFailure(
      short left, long rightLow, long rightHigh, long boundLow, long boundHigh) {
    return FunctionValueException.overflow("Decimal Multiplication Result is out of range");
  }

  public static long multiplyDecimal128By16To128CappedLow(
      long leftLow, long leftHigh, short right, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(leftLow, right);
  }

  public static long multiplyDecimal128By16To128CappedHigh(
      long leftLow, long leftHigh, short right, long boundLow, long boundHigh, ErrorSink errors) {
    long rightHigh = right < 0 ? -1L : 0L;
    long low = Int128Math.multiplyLow(leftLow, right);
    long high = Int128Math.multiplyHigh(leftLow, leftHigh, right, rightHigh);
    if (Int128Math.multiplyOverflows(leftLow, leftHigh, right, rightHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException multiplyDecimal128By16To128CappedHighFailure(
      long leftLow, long leftHigh, short right, long boundLow, long boundHigh) {
    return FunctionValueException.overflow("Decimal Multiplication Result is out of range");
  }

  public static long multiplyDecimal32By128To128CappedLow(
      int left, long rightLow, long rightHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(left, rightLow);
  }

  public static long multiplyDecimal32By128To128CappedHigh(
      int left, long rightLow, long rightHigh, long boundLow, long boundHigh, ErrorSink errors) {
    long leftHigh = left < 0 ? -1L : 0L;
    long low = Int128Math.multiplyLow(left, rightLow);
    long high = Int128Math.multiplyHigh(left, leftHigh, rightLow, rightHigh);
    if (Int128Math.multiplyOverflows(left, leftHigh, rightLow, rightHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException multiplyDecimal32By128To128CappedHighFailure(
      int left, long rightLow, long rightHigh, long boundLow, long boundHigh) {
    return FunctionValueException.overflow("Decimal Multiplication Result is out of range");
  }

  public static long multiplyDecimal128By32To128CappedLow(
      long leftLow, long leftHigh, int right, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(leftLow, right);
  }

  public static long multiplyDecimal128By32To128CappedHigh(
      long leftLow, long leftHigh, int right, long boundLow, long boundHigh, ErrorSink errors) {
    long rightHigh = right < 0 ? -1L : 0L;
    long low = Int128Math.multiplyLow(leftLow, right);
    long high = Int128Math.multiplyHigh(leftLow, leftHigh, right, rightHigh);
    if (Int128Math.multiplyOverflows(leftLow, leftHigh, right, rightHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException multiplyDecimal128By32To128CappedHighFailure(
      long leftLow, long leftHigh, int right, long boundLow, long boundHigh) {
    return FunctionValueException.overflow("Decimal Multiplication Result is out of range");
  }

  public static long multiplyDecimal64By128To128CappedLow(
      long left, long rightLow, long rightHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(left, rightLow);
  }

  public static long multiplyDecimal64By128To128CappedHigh(
      long left, long rightLow, long rightHigh, long boundLow, long boundHigh, ErrorSink errors) {
    long leftHigh = left < 0 ? -1L : 0L;
    long low = Int128Math.multiplyLow(left, rightLow);
    long high = Int128Math.multiplyHigh(left, leftHigh, rightLow, rightHigh);
    if (Int128Math.multiplyOverflows(left, leftHigh, rightLow, rightHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException multiplyDecimal64By128To128CappedHighFailure(
      long left, long rightLow, long rightHigh, long boundLow, long boundHigh) {
    return FunctionValueException.overflow("Decimal Multiplication Result is out of range");
  }

  public static long multiplyDecimal128By64To128CappedLow(
      long leftLow, long leftHigh, long right, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(leftLow, right);
  }

  public static long multiplyDecimal128By64To128CappedHigh(
      long leftLow, long leftHigh, long right, long boundLow, long boundHigh, ErrorSink errors) {
    long rightHigh = right < 0 ? -1L : 0L;
    long low = Int128Math.multiplyLow(leftLow, right);
    long high = Int128Math.multiplyHigh(leftLow, leftHigh, right, rightHigh);
    if (Int128Math.multiplyOverflows(leftLow, leftHigh, right, rightHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException multiplyDecimal128By64To128CappedHighFailure(
      long leftLow, long leftHigh, long right, long boundLow, long boundHigh) {
    return FunctionValueException.overflow("Decimal Multiplication Result is out of range");
  }

  // Casts to a decimal: value · 10^s, exact, then the magnitude check. A 128-bit source
  // multiplies as native's 128-bit types do, with their messages.

  public static short castInt64ToDecimal16(long value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException castInt64ToDecimal16Failure(
      long value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static int castInt64ToDecimal32(long value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException castInt64ToDecimal32Failure(
      long value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castInt64ToDecimal64(long value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException castInt64ToDecimal64Failure(
      long value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castInt64ToDecimal128Low(
      long value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(value, factorLow);
  }

  public static long castInt64ToDecimal128High(
      long value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(value, factorLow);
    long high = Int128Math.multiplyHigh(value, (value < 0 ? -1L : 0L), factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castInt64ToDecimal128HighFailure(
      long value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + value
                + " is not in "
                + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                + " range");
  }

  public static short castInt32ToDecimal16(int value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException castInt32ToDecimal16Failure(
      int value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static int castInt32ToDecimal32(int value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException castInt32ToDecimal32Failure(
      int value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castInt32ToDecimal64(int value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException castInt32ToDecimal64Failure(
      int value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castInt32ToDecimal128Low(
      int value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(value, factorLow);
  }

  public static long castInt32ToDecimal128High(
      int value, long factorLow, long factorHigh, long boundLow, long boundHigh, ErrorSink errors) {
    long low = Int128Math.multiplyLow(value, factorLow);
    long high = Int128Math.multiplyHigh(value, (value < 0 ? -1L : 0L), factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castInt32ToDecimal128HighFailure(
      int value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + value
                + " is not in "
                + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                + " range");
  }

  public static short castInt16ToDecimal16(short value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException castInt16ToDecimal16Failure(
      short value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static int castInt16ToDecimal32(short value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException castInt16ToDecimal32Failure(
      short value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castInt16ToDecimal64(short value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException castInt16ToDecimal64Failure(
      short value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castInt16ToDecimal128Low(
      short value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(value, factorLow);
  }

  public static long castInt16ToDecimal128High(
      short value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(value, factorLow);
    long high = Int128Math.multiplyHigh(value, (value < 0 ? -1L : 0L), factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castInt16ToDecimal128HighFailure(
      short value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + value
                + " is not in "
                + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                + " range");
  }

  public static short castInt8ToDecimal16(byte value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException castInt8ToDecimal16Failure(
      byte value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static int castInt8ToDecimal32(byte value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException castInt8ToDecimal32Failure(
      byte value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castInt8ToDecimal64(byte value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException castInt8ToDecimal64Failure(
      byte value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + value
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castInt8ToDecimal128Low(
      byte value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(value, factorLow);
  }

  public static long castInt8ToDecimal128High(
      byte value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(value, factorLow);
    long high = Int128Math.multiplyHigh(value, (value < 0 ? -1L : 0L), factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castInt8ToDecimal128HighFailure(
      byte value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + value
                + " is not in "
                + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                + " range");
  }

  public static short castUInt64ToDecimal16(long value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.unsignedMultiplyHigh(value, factor) != 0 || Long.compareUnsigned(scaled, bound) >= 0) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException castUInt64ToDecimal16Failure(
      long value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Long.toUnsignedString(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static int castUInt64ToDecimal32(long value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.unsignedMultiplyHigh(value, factor) != 0 || Long.compareUnsigned(scaled, bound) >= 0) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException castUInt64ToDecimal32Failure(
      long value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Long.toUnsignedString(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castUInt64ToDecimal64(long value, long factor, long bound, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.unsignedMultiplyHigh(value, factor) != 0 || Long.compareUnsigned(scaled, bound) >= 0) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException castUInt64ToDecimal64Failure(
      long value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Long.toUnsignedString(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castUInt64ToDecimal128Low(
      long value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(value, factorLow);
  }

  public static long castUInt64ToDecimal128High(
      long value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(value, factorLow);
    long high = Int128Math.multiplyHigh(value, 0L, factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(value, 0L, factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castUInt64ToDecimal128HighFailure(
      long value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyOverflows(value, 0L, factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + Long.toUnsignedString(value)
                + " is not in "
                + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                + " range");
  }

  public static short castUInt32ToDecimal16(int value, long factor, long bound, ErrorSink errors) {
    long widened = Integer.toUnsignedLong(value);
    long scaled = widened * factor;
    if (Math.multiplyHigh(widened, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException castUInt32ToDecimal16Failure(
      int value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Integer.toUnsignedLong(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static int castUInt32ToDecimal32(int value, long factor, long bound, ErrorSink errors) {
    long widened = Integer.toUnsignedLong(value);
    long scaled = widened * factor;
    if (Math.multiplyHigh(widened, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException castUInt32ToDecimal32Failure(
      int value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Integer.toUnsignedLong(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castUInt32ToDecimal64(int value, long factor, long bound, ErrorSink errors) {
    long widened = Integer.toUnsignedLong(value);
    long scaled = widened * factor;
    if (Math.multiplyHigh(widened, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException castUInt32ToDecimal64Failure(
      int value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Integer.toUnsignedLong(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castUInt32ToDecimal128Low(
      int value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(Integer.toUnsignedLong(value), factorLow);
  }

  public static long castUInt32ToDecimal128High(
      int value, long factorLow, long factorHigh, long boundLow, long boundHigh, ErrorSink errors) {
    long low = Int128Math.multiplyLow(Integer.toUnsignedLong(value), factorLow);
    long high = Int128Math.multiplyHigh(Integer.toUnsignedLong(value), 0L, factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(Integer.toUnsignedLong(value), 0L, factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castUInt32ToDecimal128HighFailure(
      int value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyOverflows(Integer.toUnsignedLong(value), 0L, factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + Integer.toUnsignedLong(value)
                + " is not in "
                + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                + " range");
  }

  public static short castUInt16ToDecimal16(
      short value, long factor, long bound, ErrorSink errors) {
    long widened = Short.toUnsignedLong(value);
    long scaled = widened * factor;
    if (Math.multiplyHigh(widened, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException castUInt16ToDecimal16Failure(
      short value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Short.toUnsignedLong(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static int castUInt16ToDecimal32(short value, long factor, long bound, ErrorSink errors) {
    long widened = Short.toUnsignedLong(value);
    long scaled = widened * factor;
    if (Math.multiplyHigh(widened, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException castUInt16ToDecimal32Failure(
      short value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Short.toUnsignedLong(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castUInt16ToDecimal64(short value, long factor, long bound, ErrorSink errors) {
    long widened = Short.toUnsignedLong(value);
    long scaled = widened * factor;
    if (Math.multiplyHigh(widened, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException castUInt16ToDecimal64Failure(
      short value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Short.toUnsignedLong(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castUInt16ToDecimal128Low(
      short value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(Short.toUnsignedLong(value), factorLow);
  }

  public static long castUInt16ToDecimal128High(
      short value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(Short.toUnsignedLong(value), factorLow);
    long high = Int128Math.multiplyHigh(Short.toUnsignedLong(value), 0L, factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(Short.toUnsignedLong(value), 0L, factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castUInt16ToDecimal128HighFailure(
      short value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyOverflows(Short.toUnsignedLong(value), 0L, factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + Short.toUnsignedLong(value)
                + " is not in "
                + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                + " range");
  }

  public static short castUInt8ToDecimal16(byte value, long factor, long bound, ErrorSink errors) {
    long widened = Byte.toUnsignedLong(value);
    long scaled = widened * factor;
    if (Math.multiplyHigh(widened, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException castUInt8ToDecimal16Failure(
      byte value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Byte.toUnsignedLong(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static int castUInt8ToDecimal32(byte value, long factor, long bound, ErrorSink errors) {
    long widened = Byte.toUnsignedLong(value);
    long scaled = widened * factor;
    if (Math.multiplyHigh(widened, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException castUInt8ToDecimal32Failure(
      byte value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Byte.toUnsignedLong(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castUInt8ToDecimal64(byte value, long factor, long bound, ErrorSink errors) {
    long widened = Byte.toUnsignedLong(value);
    long scaled = widened * factor;
    if (Math.multiplyHigh(widened, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException castUInt8ToDecimal64Failure(
      byte value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + Byte.toUnsignedLong(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castUInt8ToDecimal128Low(
      byte value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyLow(Byte.toUnsignedLong(value), factorLow);
  }

  public static long castUInt8ToDecimal128High(
      byte value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(Byte.toUnsignedLong(value), factorLow);
    long high = Int128Math.multiplyHigh(Byte.toUnsignedLong(value), 0L, factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(Byte.toUnsignedLong(value), 0L, factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castUInt8ToDecimal128HighFailure(
      byte value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    return Int128Math.multiplyOverflows(Byte.toUnsignedLong(value), 0L, factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + Byte.toUnsignedLong(value)
                + " is not in "
                + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                + " range");
  }

  public static short castInt128ToDecimal16(
      long valueLow, long valueHigh, long factor, long bound, ErrorSink errors) {
    boolean minimum = valueHigh == Long.MIN_VALUE && valueLow == 0;
    long low = Int128Math.multiplyLow(valueLow, factor);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factor, 0L);
    if (minimum
        || Int128Math.multiplyOverflows(valueLow, valueHigh, factor, 0L)
        || !Int128Math.magnitudeBelow(low, high, bound, 0L)) {
      errors.fail();
    }
    return (short) low;
  }

  public static FunctionValueException castInt128ToDecimal16Failure(
      long valueLow, long valueHigh, long factor, long bound) {
    return valueHigh == Long.MIN_VALUE && valueLow == 0
        ? FunctionValueException.overflow("INT128 is out of range: cannot negate INT128_MIN")
        : Int128Math.multiplyOverflows(valueLow, valueHigh, factor, 0L)
            ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
            : FunctionValueException.overflow(
                "To Decimal Cast Failed: "
                    + Int128Math.toString(valueLow, valueHigh)
                    + " is not in "
                    + DecimalText.typeName(bound, 0L, factor, 0L)
                    + " range");
  }

  public static int castInt128ToDecimal32(
      long valueLow, long valueHigh, long factor, long bound, ErrorSink errors) {
    boolean minimum = valueHigh == Long.MIN_VALUE && valueLow == 0;
    long low = Int128Math.multiplyLow(valueLow, factor);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factor, 0L);
    if (minimum
        || Int128Math.multiplyOverflows(valueLow, valueHigh, factor, 0L)
        || !Int128Math.magnitudeBelow(low, high, bound, 0L)) {
      errors.fail();
    }
    return (int) low;
  }

  public static FunctionValueException castInt128ToDecimal32Failure(
      long valueLow, long valueHigh, long factor, long bound) {
    return valueHigh == Long.MIN_VALUE && valueLow == 0
        ? FunctionValueException.overflow("INT128 is out of range: cannot negate INT128_MIN")
        : Int128Math.multiplyOverflows(valueLow, valueHigh, factor, 0L)
            ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
            : FunctionValueException.overflow(
                "To Decimal Cast Failed: "
                    + Int128Math.toString(valueLow, valueHigh)
                    + " is not in "
                    + DecimalText.typeName(bound, 0L, factor, 0L)
                    + " range");
  }

  public static long castInt128ToDecimal64(
      long valueLow, long valueHigh, long factor, long bound, ErrorSink errors) {
    boolean minimum = valueHigh == Long.MIN_VALUE && valueLow == 0;
    long low = Int128Math.multiplyLow(valueLow, factor);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factor, 0L);
    if (minimum
        || Int128Math.multiplyOverflows(valueLow, valueHigh, factor, 0L)
        || !Int128Math.magnitudeBelow(low, high, bound, 0L)) {
      errors.fail();
    }
    return low;
  }

  public static FunctionValueException castInt128ToDecimal64Failure(
      long valueLow, long valueHigh, long factor, long bound) {
    return valueHigh == Long.MIN_VALUE && valueLow == 0
        ? FunctionValueException.overflow("INT128 is out of range: cannot negate INT128_MIN")
        : Int128Math.multiplyOverflows(valueLow, valueHigh, factor, 0L)
            ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
            : FunctionValueException.overflow(
                "To Decimal Cast Failed: "
                    + Int128Math.toString(valueLow, valueHigh)
                    + " is not in "
                    + DecimalText.typeName(bound, 0L, factor, 0L)
                    + " range");
  }

  public static long castInt128ToDecimal128Low(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh) {
    return Int128Math.multiplyLow(valueLow, factorLow);
  }

  public static long castInt128ToDecimal128High(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    boolean minimum = valueHigh == Long.MIN_VALUE && valueLow == 0;
    long low = Int128Math.multiplyLow(valueLow, factorLow);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factorLow, factorHigh);
    if (minimum
        || Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castInt128ToDecimal128HighFailure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh) {
    return valueHigh == Long.MIN_VALUE && valueLow == 0
        ? FunctionValueException.overflow("INT128 is out of range: cannot negate INT128_MIN")
        : Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
            ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
            : FunctionValueException.overflow(
                "To Decimal Cast Failed: "
                    + Int128Math.toString(valueLow, valueHigh)
                    + " is not in "
                    + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                    + " range");
  }

  public static short castUInt128ToDecimal16(
      long valueLow, long valueHigh, long factor, long bound, ErrorSink errors) {
    long low = Int128Math.multiplyLow(valueLow, factor);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factor, 0L);
    if (Int128Math.unsignedMultiplyOverflows(valueLow, valueHigh, factor, 0L)
        || Int128Math.compareUnsigned(low, high, bound, 0L) >= 0) {
      errors.fail();
    }
    return (short) low;
  }

  public static FunctionValueException castUInt128ToDecimal16Failure(
      long valueLow, long valueHigh, long factor, long bound) {
    return Int128Math.unsignedMultiplyOverflows(valueLow, valueHigh, factor, 0L)
        ? FunctionValueException.overflow("UINT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + Int128Math.toUnsignedString(valueLow, valueHigh)
                + " is not in "
                + DecimalText.typeName(bound, 0L, factor, 0L)
                + " range");
  }

  public static int castUInt128ToDecimal32(
      long valueLow, long valueHigh, long factor, long bound, ErrorSink errors) {
    long low = Int128Math.multiplyLow(valueLow, factor);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factor, 0L);
    if (Int128Math.unsignedMultiplyOverflows(valueLow, valueHigh, factor, 0L)
        || Int128Math.compareUnsigned(low, high, bound, 0L) >= 0) {
      errors.fail();
    }
    return (int) low;
  }

  public static FunctionValueException castUInt128ToDecimal32Failure(
      long valueLow, long valueHigh, long factor, long bound) {
    return Int128Math.unsignedMultiplyOverflows(valueLow, valueHigh, factor, 0L)
        ? FunctionValueException.overflow("UINT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + Int128Math.toUnsignedString(valueLow, valueHigh)
                + " is not in "
                + DecimalText.typeName(bound, 0L, factor, 0L)
                + " range");
  }

  public static long castUInt128ToDecimal64(
      long valueLow, long valueHigh, long factor, long bound, ErrorSink errors) {
    long low = Int128Math.multiplyLow(valueLow, factor);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factor, 0L);
    if (Int128Math.unsignedMultiplyOverflows(valueLow, valueHigh, factor, 0L)
        || Int128Math.compareUnsigned(low, high, bound, 0L) >= 0) {
      errors.fail();
    }
    return low;
  }

  public static FunctionValueException castUInt128ToDecimal64Failure(
      long valueLow, long valueHigh, long factor, long bound) {
    return Int128Math.unsignedMultiplyOverflows(valueLow, valueHigh, factor, 0L)
        ? FunctionValueException.overflow("UINT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + Int128Math.toUnsignedString(valueLow, valueHigh)
                + " is not in "
                + DecimalText.typeName(bound, 0L, factor, 0L)
                + " range");
  }

  public static long castUInt128ToDecimal128Low(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh) {
    return Int128Math.multiplyLow(valueLow, factorLow);
  }

  public static long castUInt128ToDecimal128High(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(valueLow, factorLow);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factorLow, factorHigh);
    if (valueHigh < 0
        || Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castUInt128ToDecimal128HighFailure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh) {
    return valueHigh < 0
        ? FunctionValueException.overflow(
            "Value "
                + Int128Math.toUnsignedString(valueLow, valueHigh)
                + " is not within INT128 range.")
        : Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
            ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
            : FunctionValueException.overflow(
                "To Decimal Cast Failed: "
                    + Int128Math.toUnsignedString(valueLow, valueHigh)
                    + " is not in "
                    + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                    + " range");
  }

  public static short castDoubleToDecimal16(
      double value, long factor, long bound, ErrorSink errors) {
    double scaled = factor * value + (value < 0 ? -0.5 : 0.5);
    boolean inRange = Math.abs(scaled) < bound;
    if (!inRange) {
      errors.fail();
    }
    return (short) (inRange ? (long) scaled : 0L);
  }

  public static FunctionValueException castDoubleToDecimal16Failure(
      double value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + FloatingText.fixed(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static int castDoubleToDecimal32(double value, long factor, long bound, ErrorSink errors) {
    double scaled = factor * value + (value < 0 ? -0.5 : 0.5);
    boolean inRange = Math.abs(scaled) < bound;
    if (!inRange) {
      errors.fail();
    }
    return (int) (inRange ? (long) scaled : 0L);
  }

  public static FunctionValueException castDoubleToDecimal32Failure(
      double value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + FloatingText.fixed(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castDoubleToDecimal64(
      double value, long factor, long bound, ErrorSink errors) {
    double scaled = factor * value + (value < 0 ? -0.5 : 0.5);
    boolean inRange = Math.abs(scaled) < bound;
    if (!inRange) {
      errors.fail();
    }
    return (inRange ? (long) scaled : 0L);
  }

  public static FunctionValueException castDoubleToDecimal64Failure(
      double value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + FloatingText.fixed(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castDoubleToDecimal128Low(
      double value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    double scaled = Int128Math.toDouble(factorLow, factorHigh) * value + (value < 0 ? -0.5 : 0.5);
    boolean representable = scaled > -0x1p127 && scaled < 0x1p127;
    return representable ? Int128Math.fromDoubleLow(scaled) : 0L;
  }

  public static long castDoubleToDecimal128High(
      double value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    double scaled = Int128Math.toDouble(factorLow, factorHigh) * value + (value < 0 ? -0.5 : 0.5);
    boolean representable = scaled > -0x1p127 && scaled < 0x1p127;
    long low = representable ? Int128Math.fromDoubleLow(scaled) : 0L;
    long high = representable ? Int128Math.fromDoubleHigh(scaled) : 0L;
    if (!representable || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castDoubleToDecimal128HighFailure(
      double value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    double scaled = Int128Math.toDouble(factorLow, factorHigh) * value + (value < 0 ? -0.5 : 0.5);
    // Native converts a NaN without a range failure, then fails the decimal check.
    return !Double.isNaN(scaled) && !(scaled > -0x1p127 && scaled < 0x1p127)
        ? FunctionValueException.overflow("INT128 is out of range")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + FloatingText.fixed(value)
                + " is not in "
                + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                + " range");
  }

  public static short castFloatToDecimal16(float value, long factor, long bound, ErrorSink errors) {
    double scaled = factor * (double) value + (value < 0 ? -0.5 : 0.5);
    boolean inRange = Math.abs(scaled) < bound;
    if (!inRange) {
      errors.fail();
    }
    return (short) (inRange ? (long) scaled : 0L);
  }

  public static FunctionValueException castFloatToDecimal16Failure(
      float value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + FloatingText.fixed(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static int castFloatToDecimal32(float value, long factor, long bound, ErrorSink errors) {
    double scaled = factor * (double) value + (value < 0 ? -0.5 : 0.5);
    boolean inRange = Math.abs(scaled) < bound;
    if (!inRange) {
      errors.fail();
    }
    return (int) (inRange ? (long) scaled : 0L);
  }

  public static FunctionValueException castFloatToDecimal32Failure(
      float value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + FloatingText.fixed(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castFloatToDecimal64(float value, long factor, long bound, ErrorSink errors) {
    double scaled = factor * (double) value + (value < 0 ? -0.5 : 0.5);
    boolean inRange = Math.abs(scaled) < bound;
    if (!inRange) {
      errors.fail();
    }
    return (inRange ? (long) scaled : 0L);
  }

  public static FunctionValueException castFloatToDecimal64Failure(
      float value, long factor, long bound) {
    return FunctionValueException.overflow(
        "To Decimal Cast Failed: "
            + FloatingText.fixed(value)
            + " is not in "
            + DecimalText.typeName(bound, 0L, factor, 0L)
            + " range");
  }

  public static long castFloatToDecimal128Low(
      float value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    double scaled = Int128Math.toDouble(factorLow, factorHigh) * value + (value < 0 ? -0.5 : 0.5);
    boolean representable = scaled > -0x1p127 && scaled < 0x1p127;
    return representable ? Int128Math.fromDoubleLow(scaled) : 0L;
  }

  public static long castFloatToDecimal128High(
      float value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    double scaled = Int128Math.toDouble(factorLow, factorHigh) * value + (value < 0 ? -0.5 : 0.5);
    boolean representable = scaled > -0x1p127 && scaled < 0x1p127;
    long low = representable ? Int128Math.fromDoubleLow(scaled) : 0L;
    long high = representable ? Int128Math.fromDoubleHigh(scaled) : 0L;
    if (!representable || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castFloatToDecimal128HighFailure(
      float value, long factorLow, long factorHigh, long boundLow, long boundHigh) {
    double scaled = Int128Math.toDouble(factorLow, factorHigh) * value + (value < 0 ? -0.5 : 0.5);
    // Native converts a NaN without a range failure, then fails the decimal check.
    return !Double.isNaN(scaled) && !(scaled > -0x1p127 && scaled < 0x1p127)
        ? FunctionValueException.overflow("INT128 is out of range")
        : FunctionValueException.overflow(
            "To Decimal Cast Failed: "
                + FloatingText.fixed(value)
                + " is not in "
                + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
                + " range");
  }

  // Casts between decimals. Upscaling multiplies by 10^(s2 - s1); a 128-bit computation
  // fails as native's 128-bit multiplication does. Downscaling adds half of 10^(s1 - s2)
  // with the value's sign and divides, rounding half away from zero.

  public static short upscaleDecimal16ToDecimal16(
      short value, long factor, long bound, long sourceScale, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException upscaleDecimal16ToDecimal16Failure(
      short value, long factor, long bound, long sourceScale) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale + Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static int upscaleDecimal16ToDecimal32(
      short value, long factor, long bound, long sourceScale, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException upscaleDecimal16ToDecimal32Failure(
      short value, long factor, long bound, long sourceScale) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale + Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long upscaleDecimal16ToDecimal64(
      short value, long factor, long bound, long sourceScale, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException upscaleDecimal16ToDecimal64Failure(
      short value, long factor, long bound, long sourceScale) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale + Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long upscaleDecimal16ToDecimal128Low(
      short value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale) {
    return Int128Math.multiplyLow(value, factorLow);
  }

  public static long upscaleDecimal16ToDecimal128High(
      short value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(value, factorLow);
    long high = Int128Math.multiplyHigh(value, (value < 0 ? -1L : 0L), factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException upscaleDecimal16ToDecimal128HighFailure(
      short value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale) {
    return Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "Decimal Cast Failed: input "
                + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
                + " is not in range of "
                + "DECIMAL("
                + Int128Math.powerOfTenExponent(boundLow, boundHigh)
                + ", "
                + (sourceScale + Int128Math.powerOfTenExponent(factorLow, factorHigh))
                + ")");
  }

  public static short upscaleDecimal32ToDecimal16(
      int value, long factor, long bound, long sourceScale, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException upscaleDecimal32ToDecimal16Failure(
      int value, long factor, long bound, long sourceScale) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale + Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static int upscaleDecimal32ToDecimal32(
      int value, long factor, long bound, long sourceScale, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException upscaleDecimal32ToDecimal32Failure(
      int value, long factor, long bound, long sourceScale) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale + Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long upscaleDecimal32ToDecimal64(
      int value, long factor, long bound, long sourceScale, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException upscaleDecimal32ToDecimal64Failure(
      int value, long factor, long bound, long sourceScale) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale + Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long upscaleDecimal32ToDecimal128Low(
      int value, long factorLow, long factorHigh, long boundLow, long boundHigh, long sourceScale) {
    return Int128Math.multiplyLow(value, factorLow);
  }

  public static long upscaleDecimal32ToDecimal128High(
      int value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(value, factorLow);
    long high = Int128Math.multiplyHigh(value, (value < 0 ? -1L : 0L), factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException upscaleDecimal32ToDecimal128HighFailure(
      int value, long factorLow, long factorHigh, long boundLow, long boundHigh, long sourceScale) {
    return Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "Decimal Cast Failed: input "
                + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
                + " is not in range of "
                + "DECIMAL("
                + Int128Math.powerOfTenExponent(boundLow, boundHigh)
                + ", "
                + (sourceScale + Int128Math.powerOfTenExponent(factorLow, factorHigh))
                + ")");
  }

  public static short upscaleDecimal64ToDecimal16(
      long value, long factor, long bound, long sourceScale, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException upscaleDecimal64ToDecimal16Failure(
      long value, long factor, long bound, long sourceScale) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale + Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static int upscaleDecimal64ToDecimal32(
      long value, long factor, long bound, long sourceScale, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException upscaleDecimal64ToDecimal32Failure(
      long value, long factor, long bound, long sourceScale) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale + Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long upscaleDecimal64ToDecimal64(
      long value, long factor, long bound, long sourceScale, ErrorSink errors) {
    long scaled = value * factor;
    if (Math.multiplyHigh(value, factor) != scaled >> 63 || scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException upscaleDecimal64ToDecimal64Failure(
      long value, long factor, long bound, long sourceScale) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale + Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long upscaleDecimal64ToDecimal128Low(
      long value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale) {
    return Int128Math.multiplyLow(value, factorLow);
  }

  public static long upscaleDecimal64ToDecimal128High(
      long value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(value, factorLow);
    long high = Int128Math.multiplyHigh(value, (value < 0 ? -1L : 0L), factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException upscaleDecimal64ToDecimal128HighFailure(
      long value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale) {
    return Int128Math.multiplyOverflows(value, (value < 0 ? -1L : 0L), factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "Decimal Cast Failed: input "
                + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
                + " is not in range of "
                + "DECIMAL("
                + Int128Math.powerOfTenExponent(boundLow, boundHigh)
                + ", "
                + (sourceScale + Int128Math.powerOfTenExponent(factorLow, factorHigh))
                + ")");
  }

  public static short upscaleDecimal128ToDecimal16(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(valueLow, factorLow);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, bound, 0L)) {
      errors.fail();
    }
    return (short) low;
  }

  public static FunctionValueException upscaleDecimal128ToDecimal16Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale) {
    return Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "Decimal Cast Failed: input "
                + Int128Math.toDecimalString(valueLow, valueHigh, (int) sourceScale)
                + " is not in range of "
                + "DECIMAL("
                + Int128Math.powerOfTenExponent(bound, 0L)
                + ", "
                + (sourceScale + Int128Math.powerOfTenExponent(factorLow, factorHigh))
                + ")");
  }

  public static int upscaleDecimal128ToDecimal32(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(valueLow, factorLow);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, bound, 0L)) {
      errors.fail();
    }
    return (int) low;
  }

  public static FunctionValueException upscaleDecimal128ToDecimal32Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale) {
    return Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "Decimal Cast Failed: input "
                + Int128Math.toDecimalString(valueLow, valueHigh, (int) sourceScale)
                + " is not in range of "
                + "DECIMAL("
                + Int128Math.powerOfTenExponent(bound, 0L)
                + ", "
                + (sourceScale + Int128Math.powerOfTenExponent(factorLow, factorHigh))
                + ")");
  }

  public static long upscaleDecimal128ToDecimal64(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(valueLow, factorLow);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, bound, 0L)) {
      errors.fail();
    }
    return low;
  }

  public static FunctionValueException upscaleDecimal128ToDecimal64Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale) {
    return Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "Decimal Cast Failed: input "
                + Int128Math.toDecimalString(valueLow, valueHigh, (int) sourceScale)
                + " is not in range of "
                + "DECIMAL("
                + Int128Math.powerOfTenExponent(bound, 0L)
                + ", "
                + (sourceScale + Int128Math.powerOfTenExponent(factorLow, factorHigh))
                + ")");
  }

  public static long upscaleDecimal128ToDecimal128Low(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale) {
    return Int128Math.multiplyLow(valueLow, factorLow);
  }

  public static long upscaleDecimal128ToDecimal128High(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      ErrorSink errors) {
    long low = Int128Math.multiplyLow(valueLow, factorLow);
    long high = Int128Math.multiplyHigh(valueLow, valueHigh, factorLow, factorHigh);
    if (Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
        || !Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException upscaleDecimal128ToDecimal128HighFailure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale) {
    return Int128Math.multiplyOverflows(valueLow, valueHigh, factorLow, factorHigh)
        ? FunctionValueException.overflow("INT128 is out of range: cannot multiply.")
        : FunctionValueException.overflow(
            "Decimal Cast Failed: input "
                + Int128Math.toDecimalString(valueLow, valueHigh, (int) sourceScale)
                + " is not in range of "
                + "DECIMAL("
                + Int128Math.powerOfTenExponent(boundLow, boundHigh)
                + ", "
                + (sourceScale + Int128Math.powerOfTenExponent(factorLow, factorHigh))
                + ")");
  }

  public static short downscaleDecimal16ToDecimal16(
      short value,
      long factor,
      long bound,
      long sourceScale,
      long factorMagic,
      long factorShift,
      ErrorSink errors) {
    long half = factor / 2;
    long scaled =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException downscaleDecimal16ToDecimal16Failure(
      short value, long factor, long bound, long sourceScale, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static int downscaleDecimal16ToDecimal32(
      short value,
      long factor,
      long bound,
      long sourceScale,
      long factorMagic,
      long factorShift,
      ErrorSink errors) {
    long half = factor / 2;
    long scaled =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException downscaleDecimal16ToDecimal32Failure(
      short value, long factor, long bound, long sourceScale, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long downscaleDecimal16ToDecimal64(
      short value,
      long factor,
      long bound,
      long sourceScale,
      long factorMagic,
      long factorShift,
      ErrorSink errors) {
    long half = factor / 2;
    long scaled =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException downscaleDecimal16ToDecimal64Failure(
      short value, long factor, long bound, long sourceScale, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long downscaleDecimal16ToDecimal128Low(
      short value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractLow(value, halfLow)
            : Int128Math.addLow(value, halfLow);
    long roundedHigh =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh)
            : Int128Math.addHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    return low;
  }

  public static long downscaleDecimal16ToDecimal128High(
      short value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractLow(value, halfLow)
            : Int128Math.addLow(value, halfLow);
    long roundedHigh =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh)
            : Int128Math.addHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException downscaleDecimal16ToDecimal128HighFailure(
      short value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(boundLow, boundHigh)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + ")");
  }

  public static short downscaleDecimal32ToDecimal16(
      int value,
      long factor,
      long bound,
      long sourceScale,
      long factorMagic,
      long factorShift,
      ErrorSink errors) {
    long half = factor / 2;
    long scaled =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException downscaleDecimal32ToDecimal16Failure(
      int value, long factor, long bound, long sourceScale, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static int downscaleDecimal32ToDecimal32(
      int value,
      long factor,
      long bound,
      long sourceScale,
      long factorMagic,
      long factorShift,
      ErrorSink errors) {
    long half = factor / 2;
    long scaled =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException downscaleDecimal32ToDecimal32Failure(
      int value, long factor, long bound, long sourceScale, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long downscaleDecimal32ToDecimal64(
      int value,
      long factor,
      long bound,
      long sourceScale,
      long factorMagic,
      long factorShift,
      ErrorSink errors) {
    long half = factor / 2;
    long scaled =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException downscaleDecimal32ToDecimal64Failure(
      int value, long factor, long bound, long sourceScale, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long downscaleDecimal32ToDecimal128Low(
      int value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractLow(value, halfLow)
            : Int128Math.addLow(value, halfLow);
    long roundedHigh =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh)
            : Int128Math.addHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    return low;
  }

  public static long downscaleDecimal32ToDecimal128High(
      int value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractLow(value, halfLow)
            : Int128Math.addLow(value, halfLow);
    long roundedHigh =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh)
            : Int128Math.addHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException downscaleDecimal32ToDecimal128HighFailure(
      int value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(boundLow, boundHigh)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + ")");
  }

  public static short downscaleDecimal64ToDecimal16(
      long value,
      long factor,
      long bound,
      long sourceScale,
      long factorMagic,
      long factorShift,
      ErrorSink errors) {
    long half = factor / 2;
    long scaled =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (short) scaled;
  }

  public static FunctionValueException downscaleDecimal64ToDecimal16Failure(
      long value, long factor, long bound, long sourceScale, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static int downscaleDecimal64ToDecimal32(
      long value,
      long factor,
      long bound,
      long sourceScale,
      long factorMagic,
      long factorShift,
      ErrorSink errors) {
    long half = factor / 2;
    long scaled =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return (int) scaled;
  }

  public static FunctionValueException downscaleDecimal64ToDecimal32Failure(
      long value, long factor, long bound, long sourceScale, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long downscaleDecimal64ToDecimal64(
      long value,
      long factor,
      long bound,
      long sourceScale,
      long factorMagic,
      long factorShift,
      ErrorSink errors) {
    long half = factor / 2;
    long scaled =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (scaled >= bound || scaled <= -bound) {
      errors.fail();
    }
    return scaled;
  }

  public static FunctionValueException downscaleDecimal64ToDecimal64Failure(
      long value, long factor, long bound, long sourceScale, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factor, 0L))
            + ")");
  }

  public static long downscaleDecimal64ToDecimal128Low(
      long value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractLow(value, halfLow)
            : Int128Math.addLow(value, halfLow);
    long roundedHigh =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh)
            : Int128Math.addHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    return low;
  }

  public static long downscaleDecimal64ToDecimal128High(
      long value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractLow(value, halfLow)
            : Int128Math.addLow(value, halfLow);
    long roundedHigh =
        (value < 0 ? -1L : 0L) < 0
            ? Int128Math.subtractHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh)
            : Int128Math.addHigh(value, (value < 0 ? -1L : 0L), halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException downscaleDecimal64ToDecimal128HighFailure(
      long value,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(value, (value < 0 ? -1L : 0L), (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(boundLow, boundHigh)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + ")");
  }

  public static short downscaleDecimal128ToDecimal16(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!Int128Math.magnitudeBelow(low, high, bound, 0L)) {
      errors.fail();
    }
    return (short) low;
  }

  public static FunctionValueException downscaleDecimal128ToDecimal16Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(valueLow, valueHigh, (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + ")");
  }

  public static int downscaleDecimal128ToDecimal32(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!Int128Math.magnitudeBelow(low, high, bound, 0L)) {
      errors.fail();
    }
    return (int) low;
  }

  public static FunctionValueException downscaleDecimal128ToDecimal32Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(valueLow, valueHigh, (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + ")");
  }

  public static long downscaleDecimal128ToDecimal64(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!Int128Math.magnitudeBelow(low, high, bound, 0L)) {
      errors.fail();
    }
    return low;
  }

  public static FunctionValueException downscaleDecimal128ToDecimal64Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long bound,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(valueLow, valueHigh, (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(bound, 0L)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + ")");
  }

  public static long downscaleDecimal128ToDecimal128Low(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    return low;
  }

  public static long downscaleDecimal128ToDecimal128High(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!Int128Math.magnitudeBelow(low, high, boundLow, boundHigh)) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException downscaleDecimal128ToDecimal128HighFailure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      long sourceScale,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Decimal Cast Failed: input "
            + Int128Math.toDecimalString(valueLow, valueHigh, (int) sourceScale)
            + " is not in range of "
            + "DECIMAL("
            + Int128Math.powerOfTenExponent(boundLow, boundHigh)
            + ", "
            + (sourceScale - Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + ")");
  }

  // FLOOR and CEIL of DECIMAL(p, s): DECIMAL(p, 0) in the same width, the quotient by 10^s
  // truncated toward zero, then moved down (floor of a negative value) or up (ceiling of a
  // positive one) when a remainder is left. The result never leaves the width's range.

  public static short floorDecimal16(short value, long factor, long factorMagic, long factorShift) {
    long quotient = DivisorMagic.divideByFactor(value, factor, factorMagic, factorShift);
    return (short) (value < 0 && quotient * factor != value ? quotient - 1 : quotient);
  }

  public static short ceilDecimal16(short value, long factor, long factorMagic, long factorShift) {
    long quotient = DivisorMagic.divideByFactor(value, factor, factorMagic, factorShift);
    return (short) (value > 0 && quotient * factor != value ? quotient + 1 : quotient);
  }

  public static int floorDecimal32(int value, long factor, long factorMagic, long factorShift) {
    long quotient = DivisorMagic.divideByFactor(value, factor, factorMagic, factorShift);
    return (int) (value < 0 && quotient * factor != value ? quotient - 1 : quotient);
  }

  public static int ceilDecimal32(int value, long factor, long factorMagic, long factorShift) {
    long quotient = DivisorMagic.divideByFactor(value, factor, factorMagic, factorShift);
    return (int) (value > 0 && quotient * factor != value ? quotient + 1 : quotient);
  }

  public static long floorDecimal64(long value, long factor, long factorMagic, long factorShift) {
    long quotient = DivisorMagic.divideByFactor(value, factor, factorMagic, factorShift);
    return (value < 0 && quotient * factor != value ? quotient - 1 : quotient);
  }

  public static long ceilDecimal64(long value, long factor, long factorMagic, long factorShift) {
    long quotient = DivisorMagic.divideByFactor(value, factor, factorMagic, factorShift);
    return (value > 0 && quotient * factor != value ? quotient + 1 : quotient);
  }

  public static long floorDecimal128Low(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    long quotientLow =
        DivisorMagic.divideByFactorLow(
            valueLow, valueHigh, factorLow, factorHigh, factorReciprocal, factorReciprocalShift);
    return valueHigh < 0
            && DivisorMagic.hasRemainderByFactor(
                valueLow, valueHigh, quotientLow, factorLow, factorHigh, factorReciprocal)
        ? Int128Math.subtractLow(quotientLow, 1)
        : quotientLow;
  }

  public static long floorDecimal128High(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    long quotientLow =
        DivisorMagic.divideByFactorLow(
            valueLow, valueHigh, factorLow, factorHigh, factorReciprocal, factorReciprocalShift);
    long quotientHigh =
        DivisorMagic.divideByFactorHigh(
            valueLow, valueHigh, factorLow, factorHigh, factorReciprocal, factorReciprocalShift);
    return valueHigh < 0
            && DivisorMagic.hasRemainderByFactor(
                valueLow, valueHigh, quotientLow, factorLow, factorHigh, factorReciprocal)
        ? Int128Math.subtractHigh(quotientLow, quotientHigh, 1, 0)
        : quotientHigh;
  }

  public static long ceilDecimal128Low(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    long quotientLow =
        DivisorMagic.divideByFactorLow(
            valueLow, valueHigh, factorLow, factorHigh, factorReciprocal, factorReciprocalShift);
    return valueHigh >= 0
            && DivisorMagic.hasRemainderByFactor(
                valueLow, valueHigh, quotientLow, factorLow, factorHigh, factorReciprocal)
        ? Int128Math.addLow(quotientLow, 1)
        : quotientLow;
  }

  public static long ceilDecimal128High(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    long quotientLow =
        DivisorMagic.divideByFactorLow(
            valueLow, valueHigh, factorLow, factorHigh, factorReciprocal, factorReciprocalShift);
    long quotientHigh =
        DivisorMagic.divideByFactorHigh(
            valueLow, valueHigh, factorLow, factorHigh, factorReciprocal, factorReciprocalShift);
    return valueHigh >= 0
            && DivisorMagic.hasRemainderByFactor(
                valueLow, valueHigh, quotientLow, factorLow, factorHigh, factorReciprocal)
        ? Int128Math.addHigh(quotientLow, quotientHigh, 1, 0)
        : quotientHigh;
  }

  // Quotients: operands widened to DECIMAL(38, s), the dividend scaled by 10^exponent, rounded half
  // away from zero, bounded by 10^p of the result.

  public static int divideDecimal128To32(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long exponent,
      long bound,
      ErrorSink errors) {
    long magnitude =
        DecimalDivision.magnitudeWord(leftLow, leftHigh, rightLow, rightHigh, exponent, bound);
    if (magnitude == DecimalDivision.FAILED) {
      errors.fail();
    }
    return (int) (DecimalDivision.negative(leftHigh, rightHigh) ? -magnitude : magnitude);
  }

  public static FunctionValueException divideDecimal128To32Failure(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long exponent, long bound) {
    // Native's messages from its unused DecimalDivide.
    return (rightLow | rightHigh) == 0
        ? FunctionValueException.runtime("Divide by zero.")
        : FunctionValueException.overflow(
            "Overflow encountered when attempting to divide decimals");
  }

  public static long divideDecimal128To64(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long exponent,
      long bound,
      ErrorSink errors) {
    long magnitude =
        DecimalDivision.magnitudeWord(leftLow, leftHigh, rightLow, rightHigh, exponent, bound);
    if (magnitude == DecimalDivision.FAILED) {
      errors.fail();
    }
    return DecimalDivision.negative(leftHigh, rightHigh) ? -magnitude : magnitude;
  }

  public static FunctionValueException divideDecimal128To64Failure(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long exponent, long bound) {
    // Native's messages from its unused DecimalDivide.
    return (rightLow | rightHigh) == 0
        ? FunctionValueException.runtime("Divide by zero.")
        : FunctionValueException.overflow(
            "Overflow encountered when attempting to divide decimals");
  }

  public static long divideDecimal128To128Wide(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long exponent,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    long magnitudeHigh =
        DecimalDivision.magnitudeHigh(
            leftLow, leftHigh, rightLow, rightHigh, exponent, boundLow, boundHigh, errors);
    if (magnitudeHigh == DecimalDivision.FAILED) {
      errors.fail();
    }
    long magnitudeLow = errors.carriedLow();
    boolean negate = DecimalDivision.negative(leftHigh, rightHigh);
    errors.carryLow(negate ? Int128Math.negateLow(magnitudeLow) : magnitudeLow);
    return negate ? Int128Math.negateHigh(magnitudeLow, magnitudeHigh) : magnitudeHigh;
  }

  public static FunctionValueException divideDecimal128To128WideFailure(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long exponent,
      long boundLow,
      long boundHigh) {
    // Native's messages from its unused DecimalDivide.
    return (rightLow | rightHigh) == 0
        ? FunctionValueException.runtime("Divide by zero.")
        : FunctionValueException.overflow(
            "Overflow encountered when attempting to divide decimals");
  }

  // Remainders: operands widened to DECIMAL(38, s1) and DECIMAL(38, s2), brought to the larger
  // scale, truncated with the dividend's sign. The magnitude is below the divisor's and at most the
  // dividend's, so it fits the result and only a zero divisor fails.

  public static short moduloDecimal128To16(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long scaleDifference,
      ErrorSink errors) {
    if ((rightLow | rightHigh) == 0) {
      errors.fail();
    }
    long magnitude =
        DecimalDivision.remainderWord(leftLow, leftHigh, rightLow, rightHigh, scaleDifference);
    return (short) (leftHigh < 0 ? -magnitude : magnitude);
  }

  public static FunctionValueException moduloDecimal128To16Failure(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long scaleDifference) {
    return FunctionValueException.runtime("Modulo by zero.");
  }

  public static int moduloDecimal128To32(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long scaleDifference,
      ErrorSink errors) {
    if ((rightLow | rightHigh) == 0) {
      errors.fail();
    }
    long magnitude =
        DecimalDivision.remainderWord(leftLow, leftHigh, rightLow, rightHigh, scaleDifference);
    return (int) (leftHigh < 0 ? -magnitude : magnitude);
  }

  public static FunctionValueException moduloDecimal128To32Failure(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long scaleDifference) {
    return FunctionValueException.runtime("Modulo by zero.");
  }

  public static long moduloDecimal128To64(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long scaleDifference,
      ErrorSink errors) {
    if ((rightLow | rightHigh) == 0) {
      errors.fail();
    }
    long magnitude =
        DecimalDivision.remainderWord(leftLow, leftHigh, rightLow, rightHigh, scaleDifference);
    return leftHigh < 0 ? -magnitude : magnitude;
  }

  public static FunctionValueException moduloDecimal128To64Failure(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long scaleDifference) {
    return FunctionValueException.runtime("Modulo by zero.");
  }

  public static long moduloDecimal128To128Wide(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long scaleDifference,
      ErrorSink errors) {
    if ((rightLow | rightHigh) == 0) {
      errors.fail();
    }
    long magnitudeHigh =
        DecimalDivision.remainderHigh(
            leftLow, leftHigh, rightLow, rightHigh, scaleDifference, errors);
    long magnitudeLow = errors.carriedLow();
    errors.carryLow(leftHigh < 0 ? Int128Math.negateLow(magnitudeLow) : magnitudeLow);
    return leftHigh < 0 ? Int128Math.negateHigh(magnitudeLow, magnitudeHigh) : magnitudeHigh;
  }

  public static FunctionValueException moduloDecimal128To128WideFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long scaleDifference) {
    return FunctionValueException.runtime("Modulo by zero.");
  }

  // Casts from a decimal: divided by 10^s, rounding half away from zero, then checked
  // against the target range. A floating target divides in its own type.

  public static long castDecimal16ToInt64(
      short value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded;
  }

  public static int castDecimal16ToInt32(
      short value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= -2147483648L && rounded <= 2147483647L)) {
      errors.fail();
    }
    return (int) rounded;
  }

  public static FunctionValueException castDecimal16ToInt32Failure(
      short value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in INT32 range");
  }

  public static short castDecimal16ToInt16(
      short value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= -32768L && rounded <= 32767L)) {
      errors.fail();
    }
    return (short) rounded;
  }

  public static FunctionValueException castDecimal16ToInt16Failure(
      short value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in INT16 range");
  }

  public static byte castDecimal16ToInt8(
      short value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= -128L && rounded <= 127L)) {
      errors.fail();
    }
    return (byte) rounded;
  }

  public static FunctionValueException castDecimal16ToInt8Failure(
      short value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in INT8 range");
  }

  public static long castDecimal16ToUInt64(
      short value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0)) {
      errors.fail();
    }
    return rounded;
  }

  public static FunctionValueException castDecimal16ToUInt64Failure(
      short value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT64 range");
  }

  public static int castDecimal16ToUInt32(
      short value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0 && rounded <= 4294967295L)) {
      errors.fail();
    }
    return (int) rounded;
  }

  public static FunctionValueException castDecimal16ToUInt32Failure(
      short value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT32 range");
  }

  public static short castDecimal16ToUInt16(
      short value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0 && rounded <= 65535L)) {
      errors.fail();
    }
    return (short) rounded;
  }

  public static FunctionValueException castDecimal16ToUInt16Failure(
      short value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT16 range");
  }

  public static byte castDecimal16ToUInt8(
      short value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0 && rounded <= 255L)) {
      errors.fail();
    }
    return (byte) rounded;
  }

  public static FunctionValueException castDecimal16ToUInt8Failure(
      short value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT8 range");
  }

  public static long castDecimal16ToInt128Low(
      short value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded;
  }

  public static long castDecimal16ToInt128High(
      short value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded < 0 ? -1L : 0L;
  }

  public static long castDecimal16ToUInt128Low(
      short value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded;
  }

  public static long castDecimal16ToUInt128High(
      short value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return 0L;
  }

  public static FunctionValueException castDecimal16ToUInt128HighFailure(
      short value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow("Cannot cast negative value to UINT128.");
  }

  public static double castDecimal16ToDouble(short value, long factor) {
    return (double) value / (double) factor;
  }

  public static float castDecimal16ToFloat(short value, long factor) {
    return (float) value / (float) factor;
  }

  public static long castDecimal32ToInt64(
      int value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded;
  }

  public static int castDecimal32ToInt32(
      int value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= -2147483648L && rounded <= 2147483647L)) {
      errors.fail();
    }
    return (int) rounded;
  }

  public static FunctionValueException castDecimal32ToInt32Failure(
      int value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in INT32 range");
  }

  public static short castDecimal32ToInt16(
      int value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= -32768L && rounded <= 32767L)) {
      errors.fail();
    }
    return (short) rounded;
  }

  public static FunctionValueException castDecimal32ToInt16Failure(
      int value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in INT16 range");
  }

  public static byte castDecimal32ToInt8(
      int value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= -128L && rounded <= 127L)) {
      errors.fail();
    }
    return (byte) rounded;
  }

  public static FunctionValueException castDecimal32ToInt8Failure(
      int value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in INT8 range");
  }

  public static long castDecimal32ToUInt64(
      int value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0)) {
      errors.fail();
    }
    return rounded;
  }

  public static FunctionValueException castDecimal32ToUInt64Failure(
      int value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT64 range");
  }

  public static int castDecimal32ToUInt32(
      int value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0 && rounded <= 4294967295L)) {
      errors.fail();
    }
    return (int) rounded;
  }

  public static FunctionValueException castDecimal32ToUInt32Failure(
      int value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT32 range");
  }

  public static short castDecimal32ToUInt16(
      int value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0 && rounded <= 65535L)) {
      errors.fail();
    }
    return (short) rounded;
  }

  public static FunctionValueException castDecimal32ToUInt16Failure(
      int value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT16 range");
  }

  public static byte castDecimal32ToUInt8(
      int value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0 && rounded <= 255L)) {
      errors.fail();
    }
    return (byte) rounded;
  }

  public static FunctionValueException castDecimal32ToUInt8Failure(
      int value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT8 range");
  }

  public static long castDecimal32ToInt128Low(
      int value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded;
  }

  public static long castDecimal32ToInt128High(
      int value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded < 0 ? -1L : 0L;
  }

  public static long castDecimal32ToUInt128Low(
      int value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded;
  }

  public static long castDecimal32ToUInt128High(
      int value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return 0L;
  }

  public static FunctionValueException castDecimal32ToUInt128HighFailure(
      int value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow("Cannot cast negative value to UINT128.");
  }

  public static double castDecimal32ToDouble(int value, long factor) {
    return (double) value / (double) factor;
  }

  public static float castDecimal32ToFloat(int value, long factor) {
    return (float) value / (float) factor;
  }

  public static long castDecimal64ToInt64(
      long value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded;
  }

  public static int castDecimal64ToInt32(
      long value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= -2147483648L && rounded <= 2147483647L)) {
      errors.fail();
    }
    return (int) rounded;
  }

  public static FunctionValueException castDecimal64ToInt32Failure(
      long value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in INT32 range");
  }

  public static short castDecimal64ToInt16(
      long value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= -32768L && rounded <= 32767L)) {
      errors.fail();
    }
    return (short) rounded;
  }

  public static FunctionValueException castDecimal64ToInt16Failure(
      long value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in INT16 range");
  }

  public static byte castDecimal64ToInt8(
      long value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= -128L && rounded <= 127L)) {
      errors.fail();
    }
    return (byte) rounded;
  }

  public static FunctionValueException castDecimal64ToInt8Failure(
      long value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in INT8 range");
  }

  public static long castDecimal64ToUInt64(
      long value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0)) {
      errors.fail();
    }
    return rounded;
  }

  public static FunctionValueException castDecimal64ToUInt64Failure(
      long value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT64 range");
  }

  public static int castDecimal64ToUInt32(
      long value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0 && rounded <= 4294967295L)) {
      errors.fail();
    }
    return (int) rounded;
  }

  public static FunctionValueException castDecimal64ToUInt32Failure(
      long value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT32 range");
  }

  public static short castDecimal64ToUInt16(
      long value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0 && rounded <= 65535L)) {
      errors.fail();
    }
    return (short) rounded;
  }

  public static FunctionValueException castDecimal64ToUInt16Failure(
      long value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT16 range");
  }

  public static byte castDecimal64ToUInt8(
      long value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    if (!(rounded >= 0 && rounded <= 255L)) {
      errors.fail();
    }
    return (byte) rounded;
  }

  public static FunctionValueException castDecimal64ToUInt8Failure(
      long value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                value, (value < 0 ? -1L : 0L), Int128Math.powerOfTenExponent(factor, 0L))
            + " is not in UINT8 range");
  }

  public static long castDecimal64ToInt128Low(
      long value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded;
  }

  public static long castDecimal64ToInt128High(
      long value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded < 0 ? -1L : 0L;
  }

  public static long castDecimal64ToUInt128Low(
      long value, long factor, long factorMagic, long factorShift) {
    long half = factor / 2;
    long rounded =
        DivisorMagic.divideByFactor(
            value + (value < 0 ? -half : half), factor, factorMagic, factorShift);
    return rounded;
  }

  public static long castDecimal64ToUInt128High(
      long value, long factor, long factorMagic, long factorShift, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return 0L;
  }

  public static FunctionValueException castDecimal64ToUInt128HighFailure(
      long value, long factor, long factorMagic, long factorShift) {
    return FunctionValueException.overflow("Cannot cast negative value to UINT128.");
  }

  public static double castDecimal64ToDouble(long value, long factor) {
    return (double) value / (double) factor;
  }

  public static float castDecimal64ToFloat(long value, long factor) {
    return (float) value / (float) factor;
  }

  public static long castDecimal128ToInt64(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!(high == low >> 63)) {
      errors.fail();
    }
    return low;
  }

  public static FunctionValueException castDecimal128ToInt64Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                valueLow, valueHigh, Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + " is not in INT64 range");
  }

  public static int castDecimal128ToInt32(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!(high == low >> 63 && low >= -2147483648L && low <= 2147483647L)) {
      errors.fail();
    }
    return (int) low;
  }

  public static FunctionValueException castDecimal128ToInt32Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                valueLow, valueHigh, Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + " is not in INT32 range");
  }

  public static short castDecimal128ToInt16(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!(high == low >> 63 && low >= -32768L && low <= 32767L)) {
      errors.fail();
    }
    return (short) low;
  }

  public static FunctionValueException castDecimal128ToInt16Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                valueLow, valueHigh, Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + " is not in INT16 range");
  }

  public static byte castDecimal128ToInt8(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!(high == low >> 63 && low >= -128L && low <= 127L)) {
      errors.fail();
    }
    return (byte) low;
  }

  public static FunctionValueException castDecimal128ToInt8Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                valueLow, valueHigh, Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + " is not in INT8 range");
  }

  public static long castDecimal128ToUInt64(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!(high == 0)) {
      errors.fail();
    }
    return low;
  }

  public static FunctionValueException castDecimal128ToUInt64Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                valueLow, valueHigh, Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + " is not in UINT64 range");
  }

  public static int castDecimal128ToUInt32(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!(high == 0 && Long.compareUnsigned(low, 4294967295L) <= 0)) {
      errors.fail();
    }
    return (int) low;
  }

  public static FunctionValueException castDecimal128ToUInt32Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                valueLow, valueHigh, Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + " is not in UINT32 range");
  }

  public static short castDecimal128ToUInt16(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!(high == 0 && Long.compareUnsigned(low, 65535L) <= 0)) {
      errors.fail();
    }
    return (short) low;
  }

  public static FunctionValueException castDecimal128ToUInt16Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                valueLow, valueHigh, Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + " is not in UINT16 range");
  }

  public static byte castDecimal128ToUInt8(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    if (!(high == 0 && Long.compareUnsigned(low, 255L) <= 0)) {
      errors.fail();
    }
    return (byte) low;
  }

  public static FunctionValueException castDecimal128ToUInt8Failure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow(
        "Cast Failed: "
            + Int128Math.toDecimalString(
                valueLow, valueHigh, Int128Math.powerOfTenExponent(factorLow, factorHigh))
            + " is not in UINT8 range");
  }

  public static long castDecimal128ToInt128Low(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    return low;
  }

  public static long castDecimal128ToInt128High(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow =
        valueHigh < 0
            ? Int128Math.subtractLow(valueLow, halfLow)
            : Int128Math.addLow(valueLow, halfLow);
    long roundedHigh =
        valueHigh < 0
            ? Int128Math.subtractHigh(valueLow, valueHigh, halfLow, halfHigh)
            : Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    long low =
        DivisorMagic.divideByFactorLow(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    long high =
        DivisorMagic.divideByFactorHigh(
            roundedLow,
            roundedHigh,
            factorLow,
            factorHigh,
            factorReciprocal,
            factorReciprocalShift);
    return high;
  }

  // A negative value fails before rounding, as for the narrower widths; every other value rounds
  // half away from zero and fits, because |value| < 10^38. Native checks against INT128's limits
  // with UINT128's maximum, so every INT128-backed decimal fails there.

  public static long castDecimal128ToUInt128Low(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedLow = Int128Math.addLow(valueLow, halfLow);
    long roundedHigh = Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    return Int128Math.divideUnsignedLow(roundedLow, roundedHigh, factorLow, factorHigh);
  }

  public static long castDecimal128ToUInt128High(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift,
      ErrorSink errors) {
    if (valueHigh < 0) {
      errors.fail();
    }
    long halfLow = (factorLow >>> 1) | (factorHigh << 63);
    long halfHigh = factorHigh >> 1;
    long roundedHigh = Int128Math.addHigh(valueLow, valueHigh, halfLow, halfHigh);
    return Int128Math.divideUnsignedHigh(roundedHigh, factorLow, factorHigh);
  }

  public static FunctionValueException castDecimal128ToUInt128HighFailure(
      long valueLow,
      long valueHigh,
      long factorLow,
      long factorHigh,
      long factorReciprocal,
      long factorReciprocalShift) {
    return FunctionValueException.overflow("Cannot cast negative value to UINT128.");
  }

  public static double castDecimal128ToDouble(
      long valueLow, long valueHigh, long factorLow, long factorHigh) {
    return Int128Math.toDouble(valueLow, valueHigh) / Int128Math.toDouble(factorLow, factorHigh);
  }

  public static float castDecimal128ToFloat(
      long valueLow, long valueHigh, long factorLow, long factorHigh) {
    return (float) Int128Math.toDouble(valueLow, valueHigh)
        / (float) Int128Math.toDouble(factorLow, factorHigh);
  }
}
