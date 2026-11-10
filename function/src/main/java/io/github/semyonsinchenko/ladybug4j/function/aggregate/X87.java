package io.github.semyonsinchenko.ladybug4j.function.aggregate;

/**
 * The x87 80-bit {@code long double} arithmetic native {@code AVG} finalization performs on x86-64
 * Linux, on primitives: one accumulator holding a sign, a 64-bit significand, and an exponent, with
 * each operation rounded to 64 significant bits, nearest-even, and the final conversion to {@code
 * double} rounded again to 53 bits, nearest-even. Native counterparts: {@code AvgState::finalize}
 * in {@code src/include/function/aggregate/avg.h} and {@code CastInt128ToFloating} in {@code
 * src/common/types/int128_t.cpp}.
 *
 * <p>Only the finite, normal values {@code AVG} produces occur: integers below {@code 2^128} and
 * their quotients by a positive count. There is no exponent overflow, underflow, or subnormal.
 *
 * <p>Lifetime: one per worker, reused for every group; single-threaded.
 */
public final class X87 {

  /** The accumulator: {@code (negative ? -1 : 1) * significand * 2^exponent}; zero is 0. */
  private long significand;

  private int exponent;
  private boolean negative;

  /**
   * Native {@code AVG} of an {@code int128} sum and its count: {@code Int128_t::cast<long double>}
   * of both, their quotient, then the {@code double}. The count's cast is exact.
   */
  public double average(long sumLow, long sumHigh, long count) {
    loadInt128(sumLow, sumHigh);
    divideUnsigned(count);
    return toDouble();
  }

  /**
   * Native {@code AVG} of a {@code uint128} sum and its count, for unsigned arguments: {@code
   * UInt128_t::cast<long double>} of both, their quotient, then the {@code double}. The count's
   * cast is exact.
   */
  public double averageUnsigned(long sumLow, long sumHigh, long count) {
    loadUInt128(sumLow, sumHigh);
    divideUnsigned(count);
    return toDouble();
  }

  /**
   * Native {@code CastUint128ToFloating<long double>} in {@code src/common/types/uint128_t.cpp}:
   * {@code high * UINT64_MAX + low}, both words unsigned, multiplying by {@code 2^64 - 1} as native
   * does.
   */
  public void loadUInt128(long low, long high) {
    loadUnsigned(high);
    multiplyUnsigned(-1L);
    addUnsigned(low);
  }

  /**
   * Native {@code CastInt128ToFloating<long double>}: {@code -(UINT64_MAX - low) - 1} when {@code
   * high} is -1, otherwise {@code high * UINT64_MAX + low}. The second form multiplies by {@code
   * 2^64 - 1}, not {@code 2^64}, as native does.
   */
  public void loadInt128(long low, long high) {
    if (high == -1) {
      loadUnsigned(~low);
      negate();
      addSigned(-1);
    } else {
      loadSigned(high);
      multiplyUnsigned(-1L);
      addUnsigned(low);
    }
  }

  /** The accumulator becomes the signed {@code value}, exactly. */
  public void loadSigned(long value) {
    negative = value < 0;
    loadMagnitude(negative ? -value : value);
  }

  /** The accumulator becomes the unsigned {@code value}, exactly. */
  public void loadUnsigned(long value) {
    negative = false;
    loadMagnitude(value);
  }

  /** {@code magnitude} is unsigned; {@code Long.MIN_VALUE} stands for {@code 2^63}. */
  private void loadMagnitude(long magnitude) {
    if (magnitude == 0) {
      significand = 0;
      exponent = 0;
      negative = false;
      return;
    }
    int shift = Long.numberOfLeadingZeros(magnitude);
    significand = magnitude << shift;
    exponent = -shift;
  }

  public void negate() {
    if (significand != 0) {
      negative = !negative;
    }
  }

  /** The accumulator times the unsigned {@code factor}, rounded to 64 bits. */
  public void multiplyUnsigned(long factor) {
    if (significand == 0 || factor == 0) {
      loadUnsigned(0);
      return;
    }
    int shift = Long.numberOfLeadingZeros(factor);
    long other = factor << shift;
    long high = Math.unsignedMultiplyHigh(significand, other);
    long low = significand * other;
    roundPack(high, low, false, exponent - shift, negative);
  }

  /** The accumulator plus the signed {@code addend}, rounded to 64 bits. */
  public void addSigned(long addend) {
    boolean addendNegative = addend < 0;
    add(addendNegative ? -addend : addend, addendNegative);
  }

  /** The accumulator plus the unsigned {@code addend}, rounded to 64 bits. */
  public void addUnsigned(long addend) {
    add(addend, false);
  }

  /** Adds {@code magnitude} (unsigned) with sign {@code addendNegative}. */
  private void add(long magnitude, boolean addendNegative) {
    if (magnitude == 0) {
      return;
    }
    int shift = Long.numberOfLeadingZeros(magnitude);
    long otherSignificand = magnitude << shift;
    int otherExponent = -shift;
    if (significand == 0) {
      significand = otherSignificand;
      exponent = otherExponent;
      negative = addendNegative;
      return;
    }
    // x is the operand of larger magnitude; y is aligned to it in a 128-bit window whose high
    // word holds x's significand, and bits shifted past the window are kept as a sticky bit.
    boolean otherLarger =
        otherExponent > exponent
            || (otherExponent == exponent
                && Long.compareUnsigned(otherSignificand, significand) > 0);
    long xSignificand = otherLarger ? otherSignificand : significand;
    int xExponent = otherLarger ? otherExponent : exponent;
    boolean xNegative = otherLarger ? addendNegative : negative;
    long ySignificand = otherLarger ? significand : otherSignificand;
    int distance = xExponent - (otherLarger ? exponent : otherExponent);
    boolean subtract = negative != addendNegative;
    long yHigh;
    long yLow;
    boolean sticky = false;
    if (distance == 0) {
      yHigh = ySignificand;
      yLow = 0;
    } else if (distance < 64) {
      yHigh = ySignificand >>> distance;
      yLow = ySignificand << (64 - distance);
    } else if (distance < 128) {
      yHigh = 0;
      yLow = distance == 64 ? ySignificand : ySignificand >>> (distance - 64);
      sticky = distance > 64 && (ySignificand << (128 - distance)) != 0;
    } else {
      yHigh = 0;
      yLow = 0;
      sticky = true;
    }
    // The window's least significant bit has exponent xExponent - 64.
    int lowExponent = xExponent - 64;
    if (!subtract) {
      long low = yLow;
      long high = xSignificand + yHigh;
      boolean carry = Long.compareUnsigned(high, xSignificand) < 0;
      if (carry) {
        sticky |= (low & 1) != 0;
        low = (low >>> 1) | (high << 63);
        high = (high >>> 1) | Long.MIN_VALUE;
        lowExponent++;
      }
      roundPack(high, low, sticky, lowExponent, xNegative);
      return;
    }
    // x - y, with a sticky y treated as one more unit just below the window: the result lies
    // strictly between the window values, which is all rounding needs.
    long low = -yLow;
    long borrow = yLow != 0 ? 1 : 0;
    long high = xSignificand - yHigh - borrow;
    if (sticky) {
      // Subtract one unit at the window's last place and keep the sticky bit.
      long before = low;
      low--;
      if (before == 0) {
        high--;
      }
    }
    if (high == 0 && low == 0 && !sticky) {
      loadUnsigned(0);
      return;
    }
    roundPack(high, low, sticky, lowExponent, xNegative);
  }

  /** The accumulator divided by the unsigned, non-zero {@code divisor}, rounded to 64 bits. */
  public void divideUnsigned(long divisor) {
    if (divisor == 0) {
      throw new ArithmeticException("division by zero");
    }
    if (significand == 0) {
      return;
    }
    int shift = Long.numberOfLeadingZeros(divisor);
    long normalized = divisor << shift;
    // Long division: q0 = floor(significand / normalized), then 65 more quotient bits.
    long remainder = significand;
    long quotientHigh = 0;
    long quotientLow = 0;
    if (Long.compareUnsigned(remainder, normalized) >= 0) {
      quotientLow = 1;
      remainder -= normalized;
    }
    for (int bit = 0; bit < 65; bit++) {
      boolean carry = remainder < 0;
      remainder <<= 1;
      boolean one = carry || Long.compareUnsigned(remainder, normalized) >= 0;
      if (one) {
        remainder -= normalized;
      }
      quotientHigh = (quotientHigh << 1) | (quotientLow >>> 63);
      quotientLow = (quotientLow << 1) | (one ? 1 : 0);
    }
    // value = quotient * 2^(exponent - (-shift) - 65)
    roundPack(quotientHigh, quotientLow, remainder != 0, exponent + shift - 65, negative);
  }

  /**
   * Rounds the unsigned 128-bit {@code (high, low)} plus a sticky fraction below it, times {@code
   * 2^lowExponent}, to a 64-bit significand, nearest-even, into the accumulator.
   */
  private void roundPack(long high, long low, boolean sticky, int lowExponent, boolean sign) {
    if (high == 0) {
      if (low == 0) {
        // Only a sticky remainder below the window: rounding to 64 bits cannot happen here, as
        // every operand is at least one window wide.
        throw new IllegalStateException("x87 result below the 128-bit window");
      }
      high = low;
      low = 0;
      lowExponent -= 64;
    }
    int shift = Long.numberOfLeadingZeros(high);
    if (shift > 0) {
      high = (high << shift) | (low >>> (64 - shift));
      low <<= shift;
      lowExponent -= shift;
    }
    boolean round = low < 0;
    boolean rest = (low << 1) != 0 || sticky;
    if (round && (rest || (high & 1) != 0)) {
      high++;
      if (high == 0) {
        high = Long.MIN_VALUE;
        lowExponent++;
      }
    }
    significand = high;
    exponent = lowExponent + 64;
    negative = sign;
  }

  /** The accumulator rounded to {@code double}, nearest-even. */
  public double toDouble() {
    if (significand == 0) {
      return 0.0;
    }
    long kept = significand >>> 11;
    boolean round = ((significand >>> 10) & 1) != 0;
    boolean rest = (significand & 0x3FF) != 0;
    int scale = exponent + 11;
    if (round && (rest || (kept & 1) != 0)) {
      kept++;
      if (kept == 1L << 53) {
        kept >>>= 1;
        scale++;
      }
    }
    double magnitude = Math.scalb((double) kept, scale);
    return negative ? -magnitude : magnitude;
  }

  /** The accumulator's significand: its top bit is set unless the value is zero. */
  public long significand() {
    return significand;
  }

  /** The power of two the significand is scaled by. */
  public int exponent() {
    return exponent;
  }

  public boolean negative() {
    return negative;
  }
}
