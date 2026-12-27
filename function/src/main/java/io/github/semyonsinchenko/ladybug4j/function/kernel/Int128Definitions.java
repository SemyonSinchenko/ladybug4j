package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;

/**
 * The per-value comparisons, checked arithmetic and casts of native {@code int128_t} and {@code
 * uint128_t} ({@code src/common/types/int128_t.cpp}, {@code uint128_t.cpp}). A value is two {@code
 * long} words, low first. An operation with a 128-bit result is a {@code ...Low} and a {@code
 * ...High} definition over the same operands; the high word's definition takes the error sink when
 * the operation can fail, and both are pure, so a kernel may evaluate them in either order. A
 * failing row's words are unspecified, and a zero divisor is replaced before dividing, so no
 * definition traps.
 *
 * <p>Results are exact where native fails or wraps: native's {@code INT128} {@code *}, {@code /}
 * and {@code %} negate negative operands first, so an {@code INT128_MIN} operand always fails
 * there, and its subtraction fails whenever the exact result is {@code INT128_MIN}; here an {@code
 * INT128_MIN} operand or result fails only when the exact result is outside the range, keeping
 * native's message for that operation. {@code UINT128} negation of a non-zero value fails with the
 * subtraction message, where native wraps. {@code UINT128} addition fails on every overflow, where
 * native misses one carry. A floating source rounds half to even and fails when the rounded value
 * is outside the target range or on NaN, where native ignores its own range check; for {@code
 * UINT128} a value from -0.5 to 0 gives 0.
 *
 * <p>Shape rule: see {@link ComparisonDefinitions}.
 */
public final class Int128Definitions {

  private Int128Definitions() {}

  // Comparisons. Equality is the same for both types; ordering compares the high words
  // signed (INT128) or unsigned (UINT128), then the low words unsigned.

  public static boolean equalsInt128(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return leftLow == rightLow && leftHigh == rightHigh;
  }

  public static boolean notEqualsInt128(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return leftLow != rightLow || leftHigh != rightHigh;
  }

  public static boolean lessThanInt128(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.compare(leftLow, leftHigh, rightLow, rightHigh) < 0;
  }

  public static boolean lessThanEqualsInt128(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.compare(leftLow, leftHigh, rightLow, rightHigh) <= 0;
  }

  public static boolean greaterThanInt128(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.compare(leftLow, leftHigh, rightLow, rightHigh) > 0;
  }

  public static boolean greaterThanEqualsInt128(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.compare(leftLow, leftHigh, rightLow, rightHigh) >= 0;
  }

  public static boolean lessThanUInt128(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.compareUnsigned(leftLow, leftHigh, rightLow, rightHigh) < 0;
  }

  public static boolean lessThanEqualsUInt128(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.compareUnsigned(leftLow, leftHigh, rightLow, rightHigh) <= 0;
  }

  public static boolean greaterThanUInt128(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.compareUnsigned(leftLow, leftHigh, rightLow, rightHigh) > 0;
  }

  public static boolean greaterThanEqualsUInt128(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.compareUnsigned(leftLow, leftHigh, rightLow, rightHigh) >= 0;
  }

  // Exact comparisons between INT128 and UINT128 operands, where native
  // compares DOUBLE casts. The signed operand may be a decimal's scaled integer: the unsigned
  // operand is then scaled by 10^s, the decimal's scale, through the factor constant (1 for an
  // INT128). See Int128Math.compareScaled.

  public static boolean equalsInt128UInt128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            1L,
            0L,
            rightLow,
            rightHigh,
            false,
            rightFactorLow,
            rightFactorHigh)
        == 0;
  }

  public static boolean notEqualsInt128UInt128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            1L,
            0L,
            rightLow,
            rightHigh,
            false,
            rightFactorLow,
            rightFactorHigh)
        != 0;
  }

  public static boolean lessThanInt128UInt128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            1L,
            0L,
            rightLow,
            rightHigh,
            false,
            rightFactorLow,
            rightFactorHigh)
        < 0;
  }

  public static boolean lessThanEqualsInt128UInt128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            1L,
            0L,
            rightLow,
            rightHigh,
            false,
            rightFactorLow,
            rightFactorHigh)
        <= 0;
  }

  public static boolean greaterThanInt128UInt128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            1L,
            0L,
            rightLow,
            rightHigh,
            false,
            rightFactorLow,
            rightFactorHigh)
        > 0;
  }

  public static boolean greaterThanEqualsInt128UInt128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long rightFactorLow,
      long rightFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            true,
            1L,
            0L,
            rightLow,
            rightHigh,
            false,
            rightFactorLow,
            rightFactorHigh)
        >= 0;
  }

  public static boolean equalsUInt128Int128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            false,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            1L,
            0L)
        == 0;
  }

  public static boolean notEqualsUInt128Int128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            false,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            1L,
            0L)
        != 0;
  }

  public static boolean lessThanUInt128Int128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            false,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            1L,
            0L)
        < 0;
  }

  public static boolean lessThanEqualsUInt128Int128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            false,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            1L,
            0L)
        <= 0;
  }

  public static boolean greaterThanUInt128Int128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            false,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            1L,
            0L)
        > 0;
  }

  public static boolean greaterThanEqualsUInt128Int128(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long leftFactorLow,
      long leftFactorHigh) {
    return Int128Math.compareScaled(
            leftLow,
            leftHigh,
            false,
            leftFactorLow,
            leftFactorHigh,
            rightLow,
            rightHigh,
            true,
            1L,
            0L)
        >= 0;
  }

  // INT128 arithmetic.

  public static long addInt128Low(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.addLow(leftLow, rightLow);
  }

  public static long addInt128High(
      long leftLow, long leftHigh, long rightLow, long rightHigh, ErrorSink errors) {
    if (Int128Math.addOverflows(leftLow, leftHigh, rightLow, rightHigh)) {
      errors.fail();
    }
    return Int128Math.addHigh(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static FunctionValueException addInt128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return FunctionValueException.overflow("INT128 is out of range: cannot add.");
  }

  public static long subtractInt128Low(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.subtractLow(leftLow, rightLow);
  }

  public static long subtractInt128High(
      long leftLow, long leftHigh, long rightLow, long rightHigh, ErrorSink errors) {
    if (Int128Math.subtractOverflows(leftLow, leftHigh, rightLow, rightHigh)) {
      errors.fail();
    }
    return Int128Math.subtractHigh(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static FunctionValueException subtractInt128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return FunctionValueException.overflow("INT128 is out of range: cannot subtract.");
  }

  public static long multiplyInt128Low(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.multiplyLow(leftLow, rightLow);
  }

  public static long multiplyInt128High(
      long leftLow, long leftHigh, long rightLow, long rightHigh, ErrorSink errors) {
    if (Int128Math.multiplyOverflows(leftLow, leftHigh, rightLow, rightHigh)) {
      errors.fail();
    }
    return Int128Math.multiplyHigh(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static FunctionValueException multiplyInt128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    boolean minimum =
        (leftHigh == Long.MIN_VALUE && leftLow == 0)
            || (rightHigh == Long.MIN_VALUE && rightLow == 0);
    return FunctionValueException.overflow(
        minimum
            ? "INT128 is out of range: cannot negate INT128_MIN"
            : "INT128 is out of range: cannot multiply.");
  }

  public static long divideInt128Low(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    boolean zero = (rightLow | rightHigh) == 0;
    return zero ? 0L : Int128Math.divideLow(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static long divideInt128High(
      long leftLow, long leftHigh, long rightLow, long rightHigh, ErrorSink errors) {
    boolean zero = (rightLow | rightHigh) == 0;
    // INT128_MIN / -1 is the only quotient outside the range; it wraps to INT128_MIN.
    boolean overflow = leftHigh == Long.MIN_VALUE && leftLow == 0 && (rightLow & rightHigh) == -1L;
    if (zero || overflow) {
      errors.fail();
    }
    return zero ? 0L : Int128Math.divideHigh(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static FunctionValueException divideInt128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return (rightLow | rightHigh) == 0
        ? FunctionValueException.runtime("Divide by zero.")
        : FunctionValueException.overflow("INT128 is out of range: cannot negate INT128_MIN");
  }

  public static long moduloInt128Low(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    boolean zero = (rightLow | rightHigh) == 0;
    return zero ? 0L : Int128Math.remainderLow(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static long moduloInt128High(
      long leftLow, long leftHigh, long rightLow, long rightHigh, ErrorSink errors) {
    boolean zero = (rightLow | rightHigh) == 0;
    if (zero) {
      errors.fail();
    }
    return zero ? 0L : Int128Math.remainderHigh(leftLow, leftHigh, rightLow, rightHigh);
  }

  /** Every remainder is in range, so only a zero divisor fails. */
  public static FunctionValueException moduloInt128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return FunctionValueException.runtime("Modulo by zero.");
  }

  // The ByMagic overloads take the divisor's DivisorMagic.int128Reciprocal and int128Shift after
  // the operands; a zero reciprocal runs the plain overload, whose failures stay where they were.
  // Every other divisor has a magnitude in [2, 2^63), so neither zero nor overflow can occur.

  public static long divideInt128ByMagicLow(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long magic, int shift) {
    return magic == 0
        ? Int128Definitions.divideInt128Low(leftLow, leftHigh, rightLow, rightHigh)
        : DivisorMagic.int128QuotientLow(leftLow, leftHigh, rightLow, magic, shift);
  }

  public static long divideInt128ByMagicHigh(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long magic,
      int shift,
      ErrorSink errors) {
    return magic == 0
        ? Int128Definitions.divideInt128High(leftLow, leftHigh, rightLow, rightHigh, errors)
        : DivisorMagic.int128QuotientHigh(leftLow, leftHigh, rightLow, magic, shift);
  }

  public static FunctionValueException divideInt128ByMagicHighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long magic, int shift) {
    return Int128Definitions.divideInt128HighFailure(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static long moduloInt128ByMagicLow(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long magic, int shift) {
    return magic == 0
        ? Int128Definitions.moduloInt128Low(leftLow, leftHigh, rightLow, rightHigh)
        : DivisorMagic.int128RemainderLow(leftLow, leftHigh, rightLow, magic, shift);
  }

  public static long moduloInt128ByMagicHigh(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long magic,
      int shift,
      ErrorSink errors) {
    // The remainder's magnitude is below 2^63, so its high word extends its low word's sign.
    return magic == 0
        ? Int128Definitions.moduloInt128High(leftLow, leftHigh, rightLow, rightHigh, errors)
        : DivisorMagic.int128RemainderLow(leftLow, leftHigh, rightLow, magic, shift) >> 63;
  }

  public static FunctionValueException moduloInt128ByMagicHighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long magic, int shift) {
    return Int128Definitions.moduloInt128HighFailure(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static long negateInt128Low(long operandLow, long operandHigh) {
    return Int128Math.negateLow(operandLow);
  }

  public static long negateInt128High(long operandLow, long operandHigh, ErrorSink errors) {
    if (operandHigh == Long.MIN_VALUE && operandLow == 0) {
      errors.fail();
    }
    return Int128Math.negateHigh(operandLow, operandHigh);
  }

  public static FunctionValueException negateInt128HighFailure(long operandLow, long operandHigh) {
    return FunctionValueException.overflow("INT128 is out of range: cannot negate INT128_MIN");
  }

  // UINT128 arithmetic.

  public static long addUInt128Low(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.addLow(leftLow, rightLow);
  }

  public static long addUInt128High(
      long leftLow, long leftHigh, long rightLow, long rightHigh, ErrorSink errors) {
    if (Int128Math.unsignedAddOverflows(leftLow, leftHigh, rightLow, rightHigh)) {
      errors.fail();
    }
    return Int128Math.addHigh(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static FunctionValueException addUInt128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return FunctionValueException.overflow("UINT128 is out of range: cannot add.");
  }

  public static long subtractUInt128Low(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.subtractLow(leftLow, rightLow);
  }

  public static long subtractUInt128High(
      long leftLow, long leftHigh, long rightLow, long rightHigh, ErrorSink errors) {
    if (Int128Math.unsignedSubtractOverflows(leftLow, leftHigh, rightLow, rightHigh)) {
      errors.fail();
    }
    return Int128Math.subtractHigh(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static FunctionValueException subtractUInt128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return FunctionValueException.overflow("UINT128 is out of range: cannot subtract.");
  }

  public static long multiplyUInt128Low(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Int128Math.multiplyLow(leftLow, rightLow);
  }

  public static long multiplyUInt128High(
      long leftLow, long leftHigh, long rightLow, long rightHigh, ErrorSink errors) {
    if (Int128Math.unsignedMultiplyOverflows(leftLow, leftHigh, rightLow, rightHigh)) {
      errors.fail();
    }
    return Int128Math.multiplyHigh(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static FunctionValueException multiplyUInt128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return FunctionValueException.overflow("UINT128 is out of range: cannot multiply.");
  }

  public static long divideUInt128Low(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    boolean zero = (rightLow | rightHigh) == 0;
    return zero ? 0L : Int128Math.divideUnsignedLow(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static long divideUInt128High(
      long leftLow, long leftHigh, long rightLow, long rightHigh, ErrorSink errors) {
    boolean zero = (rightLow | rightHigh) == 0;
    if (zero) {
      errors.fail();
    }
    return zero ? 0L : Int128Math.divideUnsignedHigh(leftHigh, rightLow, rightHigh);
  }

  public static FunctionValueException divideUInt128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return FunctionValueException.runtime("Divide by zero.");
  }

  public static long moduloUInt128Low(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    boolean zero = (rightLow | rightHigh) == 0;
    return zero ? 0L : Int128Math.remainderUnsignedLow(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static long moduloUInt128High(
      long leftLow, long leftHigh, long rightLow, long rightHigh, ErrorSink errors) {
    boolean zero = (rightLow | rightHigh) == 0;
    if (zero) {
      errors.fail();
    }
    return zero ? 0L : Int128Math.remainderUnsignedHigh(leftLow, leftHigh, rightLow, rightHigh);
  }

  public static FunctionValueException moduloUInt128HighFailure(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return FunctionValueException.runtime("Modulo by zero.");
  }

  public static long negateUInt128Low(long operandLow, long operandHigh) {
    return Int128Math.negateLow(operandLow);
  }

  public static long negateUInt128High(long operandLow, long operandHigh, ErrorSink errors) {
    if ((operandLow | operandHigh) != 0) {
      errors.fail();
    }
    return Int128Math.negateHigh(operandLow, operandHigh);
  }

  /** The message of {@code 0 - operand}, which negation equals. */
  public static FunctionValueException negateUInt128HighFailure(long operandLow, long operandHigh) {
    return FunctionValueException.overflow("UINT128 is out of range: cannot subtract.");
  }

  // Casts from the integer widths.

  public static long castInt64ToInt128Low(long value) {
    return value;
  }

  public static long castInt64ToInt128High(long value) {
    return (value < 0 ? -1L : 0L);
  }

  public static long castInt32ToInt128Low(int value) {
    return value;
  }

  public static long castInt32ToInt128High(int value) {
    return (value < 0 ? -1L : 0L);
  }

  public static long castInt16ToInt128Low(short value) {
    return value;
  }

  public static long castInt16ToInt128High(short value) {
    return (value < 0 ? -1L : 0L);
  }

  public static long castInt8ToInt128Low(byte value) {
    return value;
  }

  public static long castInt8ToInt128High(byte value) {
    return (value < 0 ? -1L : 0L);
  }

  public static long castUInt64ToInt128Low(long value) {
    return value;
  }

  public static long castUInt64ToInt128High(long value) {
    return 0L;
  }

  public static long castUInt32ToInt128Low(int value) {
    return Integer.toUnsignedLong(value);
  }

  public static long castUInt32ToInt128High(int value) {
    return 0L;
  }

  public static long castUInt16ToInt128Low(short value) {
    return Short.toUnsignedLong(value);
  }

  public static long castUInt16ToInt128High(short value) {
    return 0L;
  }

  public static long castUInt8ToInt128Low(byte value) {
    return Byte.toUnsignedLong(value);
  }

  public static long castUInt8ToInt128High(byte value) {
    return 0L;
  }

  public static long castInt64ToUInt128Low(long value) {
    return value;
  }

  public static long castInt64ToUInt128High(long value, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return 0L;
  }

  public static FunctionValueException castInt64ToUInt128HighFailure(long value) {
    return FunctionValueException.overflow("Cannot cast negative value to UINT128.");
  }

  public static long castInt32ToUInt128Low(int value) {
    return value;
  }

  public static long castInt32ToUInt128High(int value, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return 0L;
  }

  public static FunctionValueException castInt32ToUInt128HighFailure(int value) {
    return FunctionValueException.overflow("Cannot cast negative value to UINT128.");
  }

  public static long castInt16ToUInt128Low(short value) {
    return value;
  }

  public static long castInt16ToUInt128High(short value, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return 0L;
  }

  public static FunctionValueException castInt16ToUInt128HighFailure(short value) {
    return FunctionValueException.overflow("Cannot cast negative value to UINT128.");
  }

  public static long castInt8ToUInt128Low(byte value) {
    return value;
  }

  public static long castInt8ToUInt128High(byte value, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return 0L;
  }

  public static FunctionValueException castInt8ToUInt128HighFailure(byte value) {
    return FunctionValueException.overflow("Cannot cast negative value to UINT128.");
  }

  public static long castUInt64ToUInt128Low(long value) {
    return value;
  }

  public static long castUInt64ToUInt128High(long value) {
    return 0L;
  }

  public static long castUInt32ToUInt128Low(int value) {
    return Integer.toUnsignedLong(value);
  }

  public static long castUInt32ToUInt128High(int value) {
    return 0L;
  }

  public static long castUInt16ToUInt128Low(short value) {
    return Short.toUnsignedLong(value);
  }

  public static long castUInt16ToUInt128High(short value) {
    return 0L;
  }

  public static long castUInt8ToUInt128Low(byte value) {
    return Byte.toUnsignedLong(value);
  }

  public static long castUInt8ToUInt128High(byte value) {
    return 0L;
  }

  // Casts to the integer widths.

  public static long castInt128ToInt64(long low, long high, ErrorSink errors) {
    if (!(high == low >> 63)) {
      errors.fail();
    }
    return low;
  }

  public static FunctionValueException castInt128ToInt64Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toString(low, high) + " is not within INT64 range");
  }

  public static int castInt128ToInt32(long low, long high, ErrorSink errors) {
    if (!(high == low >> 63 && low >= -2147483648L && low <= 2147483647L)) {
      errors.fail();
    }
    return (int) low;
  }

  public static FunctionValueException castInt128ToInt32Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toString(low, high) + " is not within INT32 range");
  }

  public static short castInt128ToInt16(long low, long high, ErrorSink errors) {
    if (!(high == low >> 63 && low >= -32768L && low <= 32767L)) {
      errors.fail();
    }
    return (short) low;
  }

  public static FunctionValueException castInt128ToInt16Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toString(low, high) + " is not within INT16 range");
  }

  public static byte castInt128ToInt8(long low, long high, ErrorSink errors) {
    if (!(high == low >> 63 && low >= -128L && low <= 127L)) {
      errors.fail();
    }
    return (byte) low;
  }

  public static FunctionValueException castInt128ToInt8Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toString(low, high) + " is not within INT8 range");
  }

  public static long castInt128ToUInt64(long low, long high, ErrorSink errors) {
    if (!(high == 0)) {
      errors.fail();
    }
    return low;
  }

  public static FunctionValueException castInt128ToUInt64Failure(long low, long high) {
    return FunctionValueException.overflow(
        high == -1
            ? "Cast failed. Cannot cast " + Int128Math.toString(low, high) + " to unsigned type."
            : "Value " + Int128Math.toString(low, high) + " is not within UINT64 range");
  }

  public static int castInt128ToUInt32(long low, long high, ErrorSink errors) {
    if (!(high == 0 && Long.compareUnsigned(low, 4294967295L) <= 0)) {
      errors.fail();
    }
    return (int) low;
  }

  public static FunctionValueException castInt128ToUInt32Failure(long low, long high) {
    return FunctionValueException.overflow(
        high == -1
            ? "Cast failed. Cannot cast " + Int128Math.toString(low, high) + " to unsigned type."
            : "Value " + Int128Math.toString(low, high) + " is not within UINT32 range");
  }

  public static short castInt128ToUInt16(long low, long high, ErrorSink errors) {
    if (!(high == 0 && Long.compareUnsigned(low, 65535L) <= 0)) {
      errors.fail();
    }
    return (short) low;
  }

  public static FunctionValueException castInt128ToUInt16Failure(long low, long high) {
    return FunctionValueException.overflow(
        high == -1
            ? "Cast failed. Cannot cast " + Int128Math.toString(low, high) + " to unsigned type."
            : "Value " + Int128Math.toString(low, high) + " is not within UINT16 range");
  }

  public static byte castInt128ToUInt8(long low, long high, ErrorSink errors) {
    if (!(high == 0 && Long.compareUnsigned(low, 255L) <= 0)) {
      errors.fail();
    }
    return (byte) low;
  }

  public static FunctionValueException castInt128ToUInt8Failure(long low, long high) {
    return FunctionValueException.overflow(
        high == -1
            ? "Cast failed. Cannot cast " + Int128Math.toString(low, high) + " to unsigned type."
            : "Value " + Int128Math.toString(low, high) + " is not within UINT8 range");
  }

  public static long castUInt128ToInt64(long low, long high, ErrorSink errors) {
    if (!(high == 0 && Long.compareUnsigned(low, Long.MAX_VALUE) <= 0)) {
      errors.fail();
    }
    return low;
  }

  public static FunctionValueException castUInt128ToInt64Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toUnsignedString(low, high) + " is not within INT64 range");
  }

  public static int castUInt128ToInt32(long low, long high, ErrorSink errors) {
    if (!(high == 0 && Long.compareUnsigned(low, 2147483647L) <= 0)) {
      errors.fail();
    }
    return (int) low;
  }

  public static FunctionValueException castUInt128ToInt32Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toUnsignedString(low, high) + " is not within INT32 range");
  }

  public static short castUInt128ToInt16(long low, long high, ErrorSink errors) {
    if (!(high == 0 && Long.compareUnsigned(low, 32767L) <= 0)) {
      errors.fail();
    }
    return (short) low;
  }

  public static FunctionValueException castUInt128ToInt16Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toUnsignedString(low, high) + " is not within INT16 range");
  }

  public static byte castUInt128ToInt8(long low, long high, ErrorSink errors) {
    if (!(high == 0 && Long.compareUnsigned(low, 127L) <= 0)) {
      errors.fail();
    }
    return (byte) low;
  }

  public static FunctionValueException castUInt128ToInt8Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toUnsignedString(low, high) + " is not within INT8 range");
  }

  public static long castUInt128ToUInt64(long low, long high, ErrorSink errors) {
    if (!(high == 0)) {
      errors.fail();
    }
    return low;
  }

  public static FunctionValueException castUInt128ToUInt64Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toUnsignedString(low, high) + " is not within UINT64 range");
  }

  public static int castUInt128ToUInt32(long low, long high, ErrorSink errors) {
    if (!(high == 0 && Long.compareUnsigned(low, 4294967295L) <= 0)) {
      errors.fail();
    }
    return (int) low;
  }

  public static FunctionValueException castUInt128ToUInt32Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toUnsignedString(low, high) + " is not within UINT32 range");
  }

  public static short castUInt128ToUInt16(long low, long high, ErrorSink errors) {
    if (!(high == 0 && Long.compareUnsigned(low, 65535L) <= 0)) {
      errors.fail();
    }
    return (short) low;
  }

  public static FunctionValueException castUInt128ToUInt16Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toUnsignedString(low, high) + " is not within UINT16 range");
  }

  public static byte castUInt128ToUInt8(long low, long high, ErrorSink errors) {
    if (!(high == 0 && Long.compareUnsigned(low, 255L) <= 0)) {
      errors.fail();
    }
    return (byte) low;
  }

  public static FunctionValueException castUInt128ToUInt8Failure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toUnsignedString(low, high) + " is not within UINT8 range");
  }

  // Casts between the 128-bit types; the identities serve TO_INT128 and TO_UINT128 over
  // their own type.

  public static long castInt128ToInt128Low(long low, long high) {
    return low;
  }

  public static long castInt128ToInt128High(long low, long high) {
    return high;
  }

  public static long castUInt128ToUInt128Low(long low, long high) {
    return low;
  }

  public static long castUInt128ToUInt128High(long low, long high) {
    return high;
  }

  public static long castInt128ToUInt128Low(long low, long high) {
    return low;
  }

  public static long castInt128ToUInt128High(long low, long high, ErrorSink errors) {
    if (high < 0) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castInt128ToUInt128HighFailure(long low, long high) {
    return FunctionValueException.overflow(
        "Cannot cast negative INT128 value " + Int128Math.toString(low, high) + " to UINT128");
  }

  public static long castUInt128ToInt128Low(long low, long high) {
    return low;
  }

  public static long castUInt128ToInt128High(long low, long high, ErrorSink errors) {
    if (high < 0) {
      errors.fail();
    }
    return high;
  }

  public static FunctionValueException castUInt128ToInt128HighFailure(long low, long high) {
    return FunctionValueException.overflow(
        "Value " + Int128Math.toUnsignedString(low, high) + " is not within INT128 range.");
  }

  // Floating casts. To a floating type follows native's two-step conversion; from one
  // rounds half to even and fails outside the target range or on NaN.

  public static double castInt128ToDouble(long low, long high) {
    return Int128Math.toDouble(low, high);
  }

  public static float castInt128ToFloat(long low, long high) {
    return (float) Int128Math.toDouble(low, high);
  }

  public static double castUInt128ToDouble(long low, long high) {
    return Int128Math.unsignedToDouble(low, high);
  }

  public static float castUInt128ToFloat(long low, long high) {
    return (float) Int128Math.unsignedToDouble(low, high);
  }

  public static long castDoubleToInt128Low(double value) {
    boolean inRange = value >= -0x1p127 && value < 0x1p127;
    return inRange ? Int128Math.fromDoubleLow(Math.rint(value)) : 0L;
  }

  public static long castDoubleToInt128High(double value, ErrorSink errors) {
    boolean inRange = value >= -0x1p127 && value < 0x1p127;
    if (!inRange) {
      errors.fail();
    }
    return inRange ? Int128Math.fromDoubleHigh(Math.rint(value)) : 0L;
  }

  public static FunctionValueException castDoubleToInt128HighFailure(double value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within INT128 range.");
  }

  public static long castDoubleToUInt128Low(double value) {
    double rounded = Math.rint(value);
    boolean inRange = rounded >= 0.0 && rounded < 0x1p128;
    return inRange ? Int128Math.fromUnsignedDoubleLow(rounded) : 0L;
  }

  public static long castDoubleToUInt128High(double value, ErrorSink errors) {
    double rounded = Math.rint(value);
    boolean inRange = rounded >= 0.0 && rounded < 0x1p128;
    if (!inRange) {
      errors.fail();
    }
    return inRange ? Int128Math.fromUnsignedDoubleHigh(rounded) : 0L;
  }

  public static FunctionValueException castDoubleToUInt128HighFailure(double value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within UINT128 range");
  }

  public static long castFloatToInt128Low(float value) {
    boolean inRange = value >= -0x1p127 && value < 0x1p127;
    return inRange ? Int128Math.fromDoubleLow(Math.rint(value)) : 0L;
  }

  public static long castFloatToInt128High(float value, ErrorSink errors) {
    boolean inRange = value >= -0x1p127 && value < 0x1p127;
    if (!inRange) {
      errors.fail();
    }
    return inRange ? Int128Math.fromDoubleHigh(Math.rint(value)) : 0L;
  }

  public static FunctionValueException castFloatToInt128HighFailure(float value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within INT128 range.");
  }

  public static long castFloatToUInt128Low(float value) {
    double rounded = Math.rint(value);
    boolean inRange = rounded >= 0.0 && rounded < 0x1p128;
    return inRange ? Int128Math.fromUnsignedDoubleLow(rounded) : 0L;
  }

  public static long castFloatToUInt128High(float value, ErrorSink errors) {
    double rounded = Math.rint(value);
    boolean inRange = rounded >= 0.0 && rounded < 0x1p128;
    if (!inRange) {
      errors.fail();
    }
    return inRange ? Int128Math.fromUnsignedDoubleHigh(rounded) : 0L;
  }

  public static FunctionValueException castFloatToUInt128HighFailure(float value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within UINT128 range");
  }
}
