package io.github.semyonsinchenko.ladybug4j.common.types.internal;

/**
 * Allocation-free 128-bit integer steps over two 64-bit words, the one 128-bit implementation of
 * the engine. A value is {@code high·2^64 + unsigned(low)}: {@code high} is signed for {@code
 * INT128} (native {@code int128_t}) and unsigned for {@code UINT128} (native {@code uint128_t}).
 *
 * <p>Java has no two-word return value, so every operation with a 128-bit result has a {@code
 * ...Low} and a {@code ...High} method over the same operands; the overflow predicates are separate
 * methods as well. Arithmetic wraps modulo 2^128; callers check the predicate first. Only {@link
 * #toString}, {@link #toUnsignedString} and {@link #toDecimalString} allocate.
 */
public final class Int128Math {

  /** The largest scale of a decimal, and the largest power of ten in the tables. */
  public static final int MAX_POWER_OF_TEN = 38;

  private static final long[] POW10_LOW = new long[MAX_POWER_OF_TEN + 1];
  private static final long[] POW10_HIGH = new long[MAX_POWER_OF_TEN + 1];
  private static final long TEN_TO_18 = 1_000_000_000_000_000_000L;

  /** 10^19, read as unsigned. */
  private static final long TEN_TO_19 = 0x8AC7_2304_89E8_0000L;

  /** 10^0 to 10^18. */
  private static final long[] POWERS_OF_TEN = powersOfTen();

  static {
    POW10_LOW[0] = 1;
    for (int i = 1; i <= MAX_POWER_OF_TEN; i++) {
      POW10_LOW[i] = POW10_LOW[i - 1] * 10;
      POW10_HIGH[i] = POW10_HIGH[i - 1] * 10 + Math.unsignedMultiplyHigh(POW10_LOW[i - 1], 10);
    }
  }

  private Int128Math() {}

  /** The low word of {@code 10^exponent}, {@code 0 <= exponent <= 38}. */
  public static long pow10Low(int exponent) {
    return POW10_LOW[exponent];
  }

  /** The high word of {@code 10^exponent}, {@code 0 <= exponent <= 38}. */
  public static long pow10High(int exponent) {
    return POW10_HIGH[exponent];
  }

  /** Whether the signed value fits a {@code long}, that is, its high word extends the low sign. */
  public static boolean fitsInLong(long low, long high) {
    return high == low >> 63;
  }

  /** Signed comparison: negative, zero or positive as {@code left} is below, equal or above. */
  public static int compare(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return leftHigh != rightHigh
        ? Long.compare(leftHigh, rightHigh)
        : Long.compareUnsigned(leftLow, rightLow);
  }

  /** Unsigned comparison, as {@link #compare} for {@code UINT128}. */
  public static int compareUnsigned(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return leftHigh != rightHigh
        ? Long.compareUnsigned(leftHigh, rightHigh)
        : Long.compareUnsigned(leftLow, rightLow);
  }

  /**
   * Exact comparison of {@code left · leftFactor} with {@code right · rightFactor}: negative, zero
   * or positive as the left product is below, equal to or above the right one. Each operand is
   * signed ({@code INT128}) or unsigned ({@code UINT128}) by its flag; each factor is an unsigned
   * power of ten up to {@code 10^38}, and at least one factor is 1. The signs decide first; equal
   * signs compare the magnitudes, where a scaled magnitude reaching {@code 2^128} exceeds every
   * unscaled one. Mixed-type comparisons over exact operands use it instead of {@code DOUBLE}.
   */
  public static int compareScaled(
      long leftLow,
      long leftHigh,
      boolean leftSigned,
      long leftFactorLow,
      long leftFactorHigh,
      long rightLow,
      long rightHigh,
      boolean rightSigned,
      long rightFactorLow,
      long rightFactorHigh) {
    boolean leftNegative = leftSigned && leftHigh < 0;
    boolean rightNegative = rightSigned && rightHigh < 0;
    if (leftNegative != rightNegative) {
      return leftNegative ? -1 : 1;
    }
    long leftMagnitudeLow = leftNegative ? negateLow(leftLow) : leftLow;
    long leftMagnitudeHigh = leftNegative ? negateHigh(leftLow, leftHigh) : leftHigh;
    long rightMagnitudeLow = rightNegative ? negateLow(rightLow) : rightLow;
    long rightMagnitudeHigh = rightNegative ? negateHigh(rightLow, rightHigh) : rightHigh;
    int magnitude;
    if (leftFactorLow != 1 || leftFactorHigh != 0) {
      magnitude =
          unsignedMultiplyOverflows(
                  leftMagnitudeLow, leftMagnitudeHigh, leftFactorLow, leftFactorHigh)
              ? 1
              : compareUnsigned(
                  multiplyLow(leftMagnitudeLow, leftFactorLow),
                  multiplyHigh(leftMagnitudeLow, leftMagnitudeHigh, leftFactorLow, leftFactorHigh),
                  rightMagnitudeLow,
                  rightMagnitudeHigh);
    } else if (rightFactorLow != 1 || rightFactorHigh != 0) {
      magnitude =
          unsignedMultiplyOverflows(
                  rightMagnitudeLow, rightMagnitudeHigh, rightFactorLow, rightFactorHigh)
              ? -1
              : compareUnsigned(
                  leftMagnitudeLow,
                  leftMagnitudeHigh,
                  multiplyLow(rightMagnitudeLow, rightFactorLow),
                  multiplyHigh(
                      rightMagnitudeLow, rightMagnitudeHigh, rightFactorLow, rightFactorHigh));
    } else {
      magnitude =
          compareUnsigned(
              leftMagnitudeLow, leftMagnitudeHigh, rightMagnitudeLow, rightMagnitudeHigh);
    }
    return leftNegative ? -magnitude : magnitude;
  }

  // Addition and subtraction

  public static long addLow(long leftLow, long rightLow) {
    return leftLow + rightLow;
  }

  public static long addHigh(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return leftHigh + rightHigh + carry(leftLow, rightLow);
  }

  /** Whether the signed sum leaves the {@code INT128} range. */
  public static boolean addOverflows(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    long high = addHigh(leftLow, leftHigh, rightLow, rightHigh);
    return ((leftHigh ^ high) & (rightHigh ^ high)) < 0;
  }

  /** Whether the unsigned sum reaches 2^128. */
  public static boolean unsignedAddOverflows(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    long carry = carry(leftLow, rightLow);
    if (carry == 1 && rightHigh == -1) {
      return true;
    }
    long addend = rightHigh + carry;
    return Long.compareUnsigned(leftHigh + addend, leftHigh) < 0;
  }

  public static long subtractLow(long leftLow, long rightLow) {
    return leftLow - rightLow;
  }

  public static long subtractHigh(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return leftHigh - rightHigh - (Long.compareUnsigned(leftLow, rightLow) < 0 ? 1 : 0);
  }

  /** Whether the signed difference leaves the {@code INT128} range. */
  public static boolean subtractOverflows(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    long high = subtractHigh(leftLow, leftHigh, rightLow, rightHigh);
    return ((leftHigh ^ rightHigh) & (leftHigh ^ high)) < 0;
  }

  /** Whether the unsigned difference is negative. */
  public static boolean unsignedSubtractOverflows(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return compareUnsigned(leftLow, leftHigh, rightLow, rightHigh) < 0;
  }

  public static long negateLow(long low) {
    return -low;
  }

  public static long negateHigh(long low, long high) {
    return ~high + (low == 0 ? 1 : 0);
  }

  // Multiplication

  public static long multiplyLow(long leftLow, long rightLow) {
    return leftLow * rightLow;
  }

  /** The high word of the product modulo 2^128, the same for signed and unsigned operands. */
  public static long multiplyHigh(long leftLow, long leftHigh, long rightLow, long rightHigh) {
    return Math.unsignedMultiplyHigh(leftLow, rightLow) + leftLow * rightHigh + leftHigh * rightLow;
  }

  /** Whether the unsigned product reaches 2^128. */
  public static boolean unsignedMultiplyOverflows(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    if (leftHigh != 0 && rightHigh != 0) {
      return true;
    }
    if (Math.unsignedMultiplyHigh(leftHigh, rightLow) != 0
        || Math.unsignedMultiplyHigh(rightHigh, leftLow) != 0) {
      return true;
    }
    // One cross term is zero and the other fits a word.
    long cross = leftHigh * rightLow + leftLow * rightHigh;
    long high = Math.unsignedMultiplyHigh(leftLow, rightLow) + cross;
    return Long.compareUnsigned(high, cross) < 0;
  }

  /** Whether the signed product leaves the {@code INT128} range. */
  public static boolean multiplyOverflows(
      long leftLow, long leftHigh, long rightLow, long rightHigh) {
    long absLeftLow = leftHigh < 0 ? negateLow(leftLow) : leftLow;
    long absLeftHigh = leftHigh < 0 ? negateHigh(leftLow, leftHigh) : leftHigh;
    long absRightLow = rightHigh < 0 ? negateLow(rightLow) : rightLow;
    long absRightHigh = rightHigh < 0 ? negateHigh(rightLow, rightHigh) : rightHigh;
    if (unsignedMultiplyOverflows(absLeftLow, absLeftHigh, absRightLow, absRightHigh)) {
      return true;
    }
    long high = multiplyHigh(absLeftLow, absLeftHigh, absRightLow, absRightHigh);
    if (high >= 0) {
      return false;
    }
    // A magnitude of exactly 2^127 fits only a negative product.
    boolean negative = (leftHigh < 0) != (rightHigh < 0);
    return !(negative && high == Long.MIN_VALUE && multiplyLow(absLeftLow, absRightLow) == 0);
  }

  // Division, truncating toward zero. A zero divisor is the caller's to reject.

  /** The low word of the unsigned quotient. */
  public static long divideUnsignedLow(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh) {
    if (divisorHigh == 0) {
      if (dividendHigh == 0) {
        return Long.divideUnsigned(dividendLow, divisorLow);
      }
      return divideWord(Long.remainderUnsigned(dividendHigh, divisorLow), dividendLow, divisorLow);
    }
    return divideWide(dividendLow, dividendHigh, divisorLow, divisorHigh);
  }

  /** The high word of the unsigned quotient. */
  public static long divideUnsignedHigh(long dividendHigh, long divisorLow, long divisorHigh) {
    return divisorHigh == 0 ? Long.divideUnsigned(dividendHigh, divisorLow) : 0;
  }

  /** The low word of the unsigned remainder. */
  public static long remainderUnsignedLow(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh) {
    // The product's low word depends on the low words only.
    long quotientLow = divideUnsignedLow(dividendLow, dividendHigh, divisorLow, divisorHigh);
    return dividendLow - multiplyLow(quotientLow, divisorLow);
  }

  /** The high word of the unsigned remainder. */
  public static long remainderUnsignedHigh(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh) {
    if (divisorHigh == 0) {
      return 0;
    }
    long quotientLow = divideWide(dividendLow, dividendHigh, divisorLow, divisorHigh);
    long productLow = multiplyLow(quotientLow, divisorLow);
    long productHigh = multiplyHigh(quotientLow, 0, divisorLow, divisorHigh);
    return subtractHigh(dividendLow, dividendHigh, productLow, productHigh);
  }

  /** The low word of the signed quotient; {@code INT128_MIN / -1} wraps. */
  public static long divideLow(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh) {
    long low =
        divideUnsignedLow(
            absLow(dividendLow, dividendHigh),
            absHigh(dividendLow, dividendHigh),
            absLow(divisorLow, divisorHigh),
            absHigh(divisorLow, divisorHigh));
    return (dividendHigh < 0) != (divisorHigh < 0) ? negateLow(low) : low;
  }

  /** The high word of the signed quotient. */
  public static long divideHigh(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh) {
    long absDividendLow = absLow(dividendLow, dividendHigh);
    long absDividendHigh = absHigh(dividendLow, dividendHigh);
    long absDivisorLow = absLow(divisorLow, divisorHigh);
    long absDivisorHigh = absHigh(divisorLow, divisorHigh);
    long low = divideUnsignedLow(absDividendLow, absDividendHigh, absDivisorLow, absDivisorHigh);
    long high = divideUnsignedHigh(absDividendHigh, absDivisorLow, absDivisorHigh);
    return (dividendHigh < 0) != (divisorHigh < 0) ? negateHigh(low, high) : high;
  }

  /** The low word of the signed remainder, which takes the dividend's sign. */
  public static long remainderLow(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh) {
    long low =
        remainderUnsignedLow(
            absLow(dividendLow, dividendHigh),
            absHigh(dividendLow, dividendHigh),
            absLow(divisorLow, divisorHigh),
            absHigh(divisorLow, divisorHigh));
    return dividendHigh < 0 ? negateLow(low) : low;
  }

  /** The high word of the signed remainder. */
  public static long remainderHigh(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh) {
    long absDividendLow = absLow(dividendLow, dividendHigh);
    long absDividendHigh = absHigh(dividendLow, dividendHigh);
    long absDivisorLow = absLow(divisorLow, divisorHigh);
    long absDivisorHigh = absHigh(divisorLow, divisorHigh);
    long low = remainderUnsignedLow(absDividendLow, absDividendHigh, absDivisorLow, absDivisorHigh);
    long high =
        remainderUnsignedHigh(absDividendLow, absDividendHigh, absDivisorLow, absDivisorHigh);
    return dividendHigh < 0 ? negateHigh(low, high) : high;
  }

  /**
   * The signed quotient, computed once: returns its high word and hands its low word to {@code
   * low}. Equal to {@link #divideLow} and {@link #divideHigh}; {@code INT128_MIN / -1} wraps.
   */
  public static long divide(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh, LowWordSink low) {
    long absDividendLow = absLow(dividendLow, dividendHigh);
    long absDividendHigh = absHigh(dividendLow, dividendHigh);
    long absDivisorLow = absLow(divisorLow, divisorHigh);
    long absDivisorHigh = absHigh(divisorLow, divisorHigh);
    long quotientLow;
    long quotientHigh;
    if (absDivisorHigh != 0) {
      quotientLow = divideWide(absDividendLow, absDividendHigh, absDivisorLow, absDivisorHigh);
      quotientHigh = 0;
    } else if (absDividendHigh == 0) {
      quotientLow = Long.divideUnsigned(absDividendLow, absDivisorLow);
      quotientHigh = 0;
    } else {
      // One hardware division of the high word gives both its quotient and the remainder the
      // low word's division starts from.
      quotientHigh = Long.divideUnsigned(absDividendHigh, absDivisorLow);
      long rest = absDividendHigh - quotientHigh * absDivisorLow;
      quotientLow = divideWord(rest, absDividendLow, absDivisorLow);
    }
    boolean negate = (dividendHigh < 0) != (divisorHigh < 0);
    low.carryLow(negate ? negateLow(quotientLow) : quotientLow);
    return negate ? negateHigh(quotientLow, quotientHigh) : quotientHigh;
  }

  /**
   * The signed remainder, computed once: returns its high word and hands its low word to {@code
   * low}. Equal to {@link #remainderLow} and {@link #remainderHigh}; it takes the dividend's sign.
   */
  public static long remainder(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh, LowWordSink low) {
    long absDividendLow = absLow(dividendLow, dividendHigh);
    long absDividendHigh = absHigh(dividendLow, dividendHigh);
    long absDivisorLow = absLow(divisorLow, divisorHigh);
    long absDivisorHigh = absHigh(divisorLow, divisorHigh);
    long remainderLow;
    long remainderHigh;
    if (absDivisorHigh != 0) {
      long quotient = divideWide(absDividendLow, absDividendHigh, absDivisorLow, absDivisorHigh);
      long productLow = multiplyLow(quotient, absDivisorLow);
      long productHigh = multiplyHigh(quotient, 0, absDivisorLow, absDivisorHigh);
      remainderLow = subtractLow(absDividendLow, productLow);
      remainderHigh = subtractHigh(absDividendLow, absDividendHigh, productLow, productHigh);
    } else if (absDividendHigh == 0) {
      remainderLow = Long.remainderUnsigned(absDividendLow, absDivisorLow);
      remainderHigh = 0;
    } else {
      // The remainder is below a one-word divisor, so its high word is zero.
      long rest = Long.remainderUnsigned(absDividendHigh, absDivisorLow);
      long quotientLow = divideWord(rest, absDividendLow, absDivisorLow);
      remainderLow = absDividendLow - quotientLow * absDivisorLow;
      remainderHigh = 0;
    }
    boolean negate = dividendHigh < 0;
    low.carryLow(negate ? negateLow(remainderLow) : remainderLow);
    return negate ? negateHigh(remainderLow, remainderHigh) : remainderHigh;
  }

  /** Whether the signed division of the dividend by the divisor leaves a remainder. */
  public static boolean hasRemainder(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh) {
    return (remainderLow(dividendLow, dividendHigh, divisorLow, divisorHigh)
            | remainderHigh(dividendLow, dividendHigh, divisorLow, divisorHigh))
        != 0;
  }

  /** Whether {@code |value| < bound} for a signed value and a positive bound. */
  public static boolean magnitudeBelow(long low, long high, long boundLow, long boundHigh) {
    return compareUnsigned(absLow(low, high), absHigh(low, high), boundLow, boundHigh) < 0;
  }

  /** The exponent {@code e} of {@code 10^e}, or -1 when the value is no power of ten. */
  public static int powerOfTenExponent(long low, long high) {
    for (int exponent = 0; exponent <= MAX_POWER_OF_TEN; exponent++) {
      if (POW10_LOW[exponent] == low && POW10_HIGH[exponent] == high) {
        return exponent;
      }
    }
    return -1;
  }

  // Floating conversions

  /**
   * Native's {@code INT128} to {@code DOUBLE} ({@code CastInt128ToFloating}, {@code int128_t.cpp}):
   * {@code high · 2^64 + low} with each step rounded, which can differ from the correctly rounded
   * value; a high word of -1 converts {@code -(2^64 - 1 - low) - 1}.
   */
  public static double toDouble(long low, long high) {
    if (high == -1) {
      return -unsignedLongToDouble(~low) - 1;
    }
    return (double) high * 0x1p64 + unsignedLongToDouble(low);
  }

  /** Native's {@code UINT128} to {@code DOUBLE}: {@code high · 2^64 + low}, each step rounded. */
  public static double unsignedToDouble(long low, long high) {
    return unsignedLongToDouble(high) * 0x1p64 + unsignedLongToDouble(low);
  }

  /** The correctly rounded {@code double} of an unsigned 64-bit value. */
  public static double unsignedLongToDouble(long value) {
    return value >= 0 ? (double) value : (double) ((value >>> 1) | (value & 1)) * 2;
  }

  /**
   * The low word of a finite {@code value} truncated toward zero, {@code -2^127 <= value < 2^127}.
   */
  public static long fromDoubleLow(double value) {
    return value < 0 ? negateLow(truncatedLow(-value)) : truncatedLow(value);
  }

  /** The high word of {@link #fromDoubleLow}. */
  public static long fromDoubleHigh(double value) {
    return value < 0
        ? negateHigh(truncatedLow(-value), truncatedHigh(-value))
        : truncatedHigh(value);
  }

  /** The low word of a finite {@code value} truncated toward zero, {@code 0 <= value < 2^128}. */
  public static long fromUnsignedDoubleLow(double value) {
    return truncatedLow(value);
  }

  /** The high word of {@link #fromUnsignedDoubleLow}. */
  public static long fromUnsignedDoubleHigh(double value) {
    return truncatedHigh(value);
  }

  // Text, for results at API boundaries and for failure messages.

  /** The signed decimal text. */
  public static String toString(long low, long high) {
    byte[] out = new byte[MAX_DECIMAL_TEXT_BYTES];
    return ascii(out, writeSigned(low, high, out, 0));
  }

  /** The unsigned decimal text. */
  public static String toUnsignedString(long low, long high) {
    byte[] out = new byte[MAX_DECIMAL_TEXT_BYTES];
    return ascii(out, writeUnsigned(low, high, out, 0));
  }

  /**
   * Native {@code DecimalType::insertDecimalPoint} of a signed scaled integer: scale 0 gives the
   * integer, otherwise a point {@code scale} digits from the end, padded with leading zeros.
   */
  public static String toDecimalString(long low, long high, int scale) {
    byte[] out = new byte[MAX_DECIMAL_TEXT_BYTES];
    return ascii(out, writeDecimal(low, high, scale, out, 0));
  }

  /**
   * The most bytes {@link #writeSigned}, {@link #writeUnsigned} and {@link #writeDecimal} write: a
   * sign, 39 digits, a point and a leading zero.
   */
  public static final int MAX_DECIMAL_TEXT_BYTES = 42;

  /**
   * Writes the signed decimal digits of the 128-bit value as ASCII at {@code position} and returns
   * the position after them; allocates nothing. {@code out} needs {@link #MAX_DECIMAL_TEXT_BYTES}
   * bytes from {@code position}.
   */
  public static int writeSigned(long low, long high, byte[] out, int position) {
    if (high < 0) {
      out[position++] = '-';
      return writeUnsigned(negateLow(low), negateHigh(low, high), out, position);
    }
    return writeUnsigned(low, high, out, position);
  }

  /** Writes the unsigned decimal digits, as {@link #writeSigned} does. */
  public static int writeUnsigned(long low, long high, byte[] out, int position) {
    if (high == 0) {
      return writeUnsignedWord(low, out, position, 1);
    }
    // value = top·10^36 + middle·10^18 + bottom; top < 2^128 / 10^36 < 341.
    long quotientLow = divideWord(Long.remainderUnsigned(high, TEN_TO_18), low, TEN_TO_18);
    long quotientHigh = Long.divideUnsigned(high, TEN_TO_18);
    long bottom = low - quotientLow * TEN_TO_18;
    if (quotientHigh == 0) {
      position = writeUnsignedWord(quotientLow, out, position, 1);
    } else {
      long top = divideWord(quotientHigh, quotientLow, TEN_TO_18);
      long middle = quotientLow - top * TEN_TO_18;
      position = writeUnsignedWord(top, out, position, 1);
      position = writeUnsignedWord(middle, out, position, 18);
    }
    return writeUnsignedWord(bottom, out, position, 18);
  }

  /**
   * Writes native {@code DecimalType::insertDecimalPoint} of a signed scaled integer, as {@link
   * #toDecimalString} returns it, at {@code position}; allocates nothing.
   */
  public static int writeDecimal(long low, long high, int scale, byte[] out, int position) {
    if (high < 0) {
      out[position++] = '-';
      long magnitudeLow = negateLow(low);
      high = negateHigh(low, high);
      low = magnitudeLow;
    }
    int start = position;
    int end = writeUnsigned(low, high, out, position);
    if (scale == 0) {
      return end;
    }
    int digits = end - start;
    if (digits <= scale) {
      // 0.<zeros><digits>
      int shift = scale - digits + 2;
      System.arraycopy(out, start, out, start + shift, digits);
      out[start] = '0';
      out[start + 1] = '.';
      for (int i = start + 2; i < start + shift; i++) {
        out[i] = '0';
      }
      return end + shift;
    }
    int point = end - scale;
    System.arraycopy(out, point, out, point + 1, scale);
    out[point] = '.';
    return end + 1;
  }

  /**
   * Writes the unsigned decimal digits of one word, at least {@code minimumDigits} of them with
   * leading zeros, and returns the position after them.
   */
  public static int writeUnsignedWord(long value, byte[] out, int position, int minimumDigits) {
    int digits;
    if (value < 0) {
      // At least 2^63: 19 digits below 10^19, else 20.
      digits = Long.compareUnsigned(value, TEN_TO_19) >= 0 ? 20 : 19;
    } else {
      digits = 1;
      while (digits < 19 && value >= POWERS_OF_TEN[digits]) {
        digits++;
      }
    }
    if (digits < minimumDigits) {
      digits = minimumDigits;
    }
    int i = position + digits;
    long remaining = value;
    if (remaining < 0) {
      // One unsigned step brings the value below 2^63, where signed division by a constant is a
      // multiplication.
      long quotient = Long.divideUnsigned(remaining, 10);
      out[--i] = (byte) ('0' + (remaining - quotient * 10));
      remaining = quotient;
    }
    while (i - position >= 2) {
      long quotient = remaining / 100;
      int pair = (int) (remaining - quotient * 100);
      out[--i] = (byte) ('0' + pair % 10);
      out[--i] = (byte) ('0' + pair / 10);
      remaining = quotient;
    }
    if (i > position) {
      out[--i] = (byte) ('0' + remaining);
    }
    return position + digits;
  }

  private static long[] powersOfTen() {
    long[] powers = new long[19];
    powers[0] = 1;
    for (int i = 1; i < powers.length; i++) {
      powers[i] = powers[i - 1] * 10;
    }
    return powers;
  }

  private static String ascii(byte[] out, int length) {
    return new String(out, 0, length, java.nio.charset.StandardCharsets.US_ASCII);
  }

  private static long carry(long leftLow, long rightLow) {
    return Long.compareUnsigned(leftLow + rightLow, leftLow) < 0 ? 1 : 0;
  }

  // A magnitude of at least 2^64 is an integer-valued double, so its scaled high part and the
  // remainder below 2^64 are exact.
  private static long truncatedHigh(double magnitude) {
    return unsignedLongFromDouble(Math.floor(magnitude * 0x1p-64));
  }

  private static long truncatedLow(double magnitude) {
    return unsignedLongFromDouble(magnitude - Math.floor(magnitude * 0x1p-64) * 0x1p64);
  }

  /** The truncated unsigned 64-bit value of {@code 0 <= value < 2^64}. */
  private static long unsignedLongFromDouble(double value) {
    return value < 0x1p63 ? (long) value : (long) (value - 0x1p63) ^ Long.MIN_VALUE;
  }

  private static long absLow(long low, long high) {
    return high < 0 ? negateLow(low) : low;
  }

  private static long absHigh(long low, long high) {
    return high < 0 ? negateHigh(low, high) : high;
  }

  /**
   * The quotient of the unsigned {@code (high, low)} by {@code divisor}, {@code high < divisor}:
   * Knuth's algorithm D over 32-bit digits (Hacker's Delight {@code divlu}).
   */
  private static long divideWord(long high, long low, long divisor) {
    final long base = 1L << 32;
    int shift = Long.numberOfLeadingZeros(divisor);
    long normalized = divisor << shift;
    long divisorHigh = normalized >>> 32;
    long divisorLow = normalized & 0xFFFF_FFFFL;
    long top = (high << shift) | (shift == 0 ? 0 : low >>> (64 - shift));
    long shiftedLow = low << shift;
    long digit1 = shiftedLow >>> 32;
    long digit0 = shiftedLow & 0xFFFF_FFFFL;

    long quotient1 = Long.divideUnsigned(top, divisorHigh);
    long remainder = top - quotient1 * divisorHigh;
    while (Long.compareUnsigned(quotient1, base) >= 0
        || Long.compareUnsigned(quotient1 * divisorLow, (remainder << 32) + digit1) > 0) {
      quotient1--;
      remainder += divisorHigh;
      if (Long.compareUnsigned(remainder, base) >= 0) {
        break;
      }
    }
    long middle = (top << 32) + digit1 - quotient1 * normalized;
    long quotient0 = Long.divideUnsigned(middle, divisorHigh);
    remainder = middle - quotient0 * divisorHigh;
    while (Long.compareUnsigned(quotient0, base) >= 0
        || Long.compareUnsigned(quotient0 * divisorLow, (remainder << 32) + digit0) > 0) {
      quotient0--;
      remainder += divisorHigh;
      if (Long.compareUnsigned(remainder, base) >= 0) {
        break;
      }
    }
    return (quotient1 << 32) + quotient0;
  }

  /**
   * The quotient of an unsigned 128-bit dividend by a divisor with a non-zero high word, which fits
   * a word (Hacker's Delight {@code divuu}).
   */
  private static long divideWide(
      long dividendLow, long dividendHigh, long divisorLow, long divisorHigh) {
    int shift = Long.numberOfLeadingZeros(divisorHigh);
    long divisorTop =
        shift == 0 ? divisorHigh : (divisorHigh << shift) | (divisorLow >>> (64 - shift));
    // Halve the dividend so that its high word is below the normalized divisor's top word.
    long halfHigh = dividendHigh >>> 1;
    long halfLow = (dividendLow >>> 1) | (dividendHigh << 63);
    long estimate = divideWord(halfHigh, halfLow, divisorTop) >>> (63 - shift);
    if (estimate != 0) {
      estimate--;
    }
    long productLow = multiplyLow(estimate, divisorLow);
    long productHigh = multiplyHigh(estimate, 0, divisorLow, divisorHigh);
    long remainderLow = subtractLow(dividendLow, productLow);
    long remainderHigh = subtractHigh(dividendLow, dividendHigh, productLow, productHigh);
    if (compareUnsigned(remainderLow, remainderHigh, divisorLow, divisorHigh) >= 0) {
      estimate++;
    }
    return estimate;
  }
}
