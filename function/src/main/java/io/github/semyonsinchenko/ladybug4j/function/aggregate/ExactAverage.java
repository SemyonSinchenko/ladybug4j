package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;

/**
 * {@code AVG} finalization. Over integers: the exact quotient of a 128-bit sum by a positive {@code
 * int64} count, rounded once to the nearest {@code double}, ties to even. Native rounds three times
 * through x87 80-bit {@code long double} arithmetic; this is the correctly rounded value, which
 * agrees with native except where native's intermediate roundings move the last bit.
 *
 * <p>Allocates nothing: a sum and a count that are both exact {@code double}s divide in one IEEE
 * division; any other quotient is computed as a 128-bit integer with at least 55 significant bits
 * and a sticky remainder, then rounded. Over decimals ({@link #decimalLow}): the exact quotient at
 * a scale up to six digits above the sum's, rounded half away from zero.
 *
 * <p>Lifetime: stateless.
 */
public final class ExactAverage {

  private static final long EXACT_DOUBLE_LIMIT = 1L << 53;

  private ExactAverage() {}

  /** The average of a signed {@code int128} sum ({@code low}, {@code high}) over {@code count}. */
  public static double signed(long low, long high, long count) {
    if (high >= 0) {
      return quotient(false, high, low, count);
    }
    long magnitudeLow = -low;
    long magnitudeHigh = ~high + (low == 0 ? 1 : 0);
    return quotient(true, magnitudeHigh, magnitudeLow, count);
  }

  /**
   * The average of an unsigned {@code uint128} sum ({@code low}, {@code high}) over {@code count}.
   */
  public static double unsigned(long low, long high, long count) {
    return quotient(false, high, low, count);
  }

  /**
   * The low word of the average of the signed unscaled decimal sum ({@code low}, {@code high}) over
   * {@code count}, scaled by {@code factor = 10^k} ({@code k <= 6}) and rounded half away from
   * zero: {@code q * factor + round(r * factor / count)} for the truncated quotient {@code q} and
   * remainder {@code r} of the sum by the count. {@code |r| < count < 2^63}, so {@code r * factor}
   * and its quotient by the count fit 128 bits and one word; the caller's bound on {@code |q|}
   * keeps {@code q * factor} within 128 bits.
   */
  public static long decimalLow(long low, long high, long count, long factor) {
    long quotientLow = Int128Math.divideLow(low, high, count, 0);
    long digits = roundedDigits(low, high, count, factor);
    long scaledLow = Int128Math.multiplyLow(quotientLow, factor);
    return Int128Math.addLow(scaledLow, digits);
  }

  /** The high word of the same average. */
  public static long decimalHigh(long low, long high, long count, long factor) {
    long quotientLow = Int128Math.divideLow(low, high, count, 0);
    long quotientHigh = Int128Math.divideHigh(low, high, count, 0);
    long digits = roundedDigits(low, high, count, factor);
    long scaledLow = Int128Math.multiplyLow(quotientLow, factor);
    long scaledHigh = Int128Math.multiplyHigh(quotientLow, quotientHigh, factor, 0);
    return Int128Math.addHigh(scaledLow, scaledHigh, digits, digits >> 63);
  }

  /** {@code round(r * factor / count)} of the signed remainder {@code r}, half away from zero. */
  private static long roundedDigits(long low, long high, long count, long factor) {
    long remainder = Int128Math.remainderLow(low, high, count, 0);
    long scaledLow = remainder * factor;
    long scaledHigh = Math.multiplyHigh(remainder, factor);
    long digits = Int128Math.divideLow(scaledLow, scaledHigh, count, 0);
    long rest = Math.abs(Int128Math.remainderLow(scaledLow, scaledHigh, count, 0));
    boolean up = rest >= count - rest;
    return up ? digits + Long.signum(remainder) : digits;
  }

  /** {@code (negative ? -1 : 1) * (high:low) / count}, rounded once; {@code count > 0}. */
  private static double quotient(boolean negative, long high, long low, long count) {
    if (count <= 0) {
      throw new IllegalArgumentException("average over a non-positive count " + count);
    }
    if (high == 0 && low >= 0 && low < EXACT_DOUBLE_LIMIT && count < EXACT_DOUBLE_LIMIT) {
      double exact = (double) low / (double) count;
      return negative ? -exact : exact;
    }
    int sumBits =
        high != 0 ? 128 - Long.numberOfLeadingZeros(high) : 64 - Long.numberOfLeadingZeros(low);
    int countBits = 64 - Long.numberOfLeadingZeros(count);
    // Shift the sum so the integer quotient has at least 55 bits: 53 kept, a round bit, and one
    // more so the sticky remainder decides ties. The shifted sum stays below 2^128.
    int shift = Math.max(0, 55 + countBits - sumBits);
    long shiftedHigh = shiftLeftHigh(high, low, shift);
    long shiftedLow = shift >= 64 ? 0 : low << shift;
    long quotientHigh = Long.divideUnsigned(shiftedHigh, count);
    long remainder = Long.remainderUnsigned(shiftedHigh, count);
    long quotientLow = 0;
    // remainder < count < 2^63, so remainder << 1 | bit stays below 2^64.
    for (int bit = 63; bit >= 0; bit--) {
      remainder = (remainder << 1) | ((shiftedLow >>> bit) & 1);
      if (Long.compareUnsigned(remainder, count) >= 0) {
        remainder -= count;
        quotientLow |= 1L << bit;
      }
    }
    double value = round(quotientHigh, quotientLow, remainder != 0, -shift);
    return negative ? -value : value;
  }

  /** The high word of {@code (high:low) << shift}, {@code 0 <= shift < 128}. */
  private static long shiftLeftHigh(long high, long low, int shift) {
    if (shift == 0) {
      return high;
    }
    if (shift >= 64) {
      return low << (shift - 64);
    }
    return (high << shift) | (low >>> (64 - shift));
  }

  /**
   * {@code (high:low) * 2^scale} rounded to a {@code double}, nearest-even, where {@code sticky}
   * says that a nonzero fraction below the lowest bit was dropped. The value has at least 55 bits.
   */
  private static double round(long high, long low, boolean sticky, int scale) {
    int bits =
        high != 0 ? 128 - Long.numberOfLeadingZeros(high) : 64 - Long.numberOfLeadingZeros(low);
    int drop = bits - 53;
    long mantissa = shiftRight(high, low, drop);
    boolean roundBit = (shiftRight(high, low, drop - 1) & 1) != 0;
    boolean below = sticky || lowBitsNonZero(high, low, drop - 1);
    if (roundBit && (below || (mantissa & 1) != 0)) {
      mantissa++;
      if (mantissa == EXACT_DOUBLE_LIMIT) {
        mantissa >>>= 1;
        drop++;
      }
    }
    return Math.scalb((double) mantissa, drop + scale);
  }

  /** The low word of {@code (high:low) >>> shift}, {@code 0 <= shift < 128}. */
  private static long shiftRight(long high, long low, int shift) {
    if (shift == 0) {
      return low;
    }
    if (shift >= 64) {
      return high >>> (shift - 64);
    }
    return (low >>> shift) | (high << (64 - shift));
  }

  /** Whether any of the lowest {@code count} bits of {@code (high:low)} is set. */
  private static boolean lowBitsNonZero(long high, long low, int count) {
    if (count <= 0) {
      return false;
    }
    if (count < 64) {
      return (low & ((1L << count) - 1)) != 0;
    }
    if (low != 0) {
      return true;
    }
    int highCount = count - 64;
    return highCount > 0 && (highCount >= 64 ? high != 0 : (high & ((1L << highCount) - 1)) != 0);
  }
}
