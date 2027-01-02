package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LowWordSink;

/**
 * The multiply-shift reciprocal of a signed divisor (Hacker's Delight, section 10-1, 64-bit): for a
 * divisor {@code d} with {@code 2 <= |d| < 2^63}, a magic number {@code M} and a shift {@code s}
 * such that {@link #quotient} of any {@code long} dividend by {@code (M, s)} equals the dividend
 * divided by {@code |d|}, truncated toward zero. The {@code ByMagic} definitions of {@link
 * ArithmeticDefinitions} take the pair as two extra operands, computed once when a fused stage's
 * constants are bound or once per interpreter batch from a flat divisor, so a row costs a high
 * multiply instead of a hardware division. Neither method allocates.
 *
 * <p>The divisors 0, 1, -1 and {@code Long.MIN_VALUE} have no reciprocal: {@link #magic} returns 0
 * for them, which no other divisor yields, and the definitions then fall back to their plain
 * overload, so the failures of a zero divisor and of the minimum over -1 stay where they were.
 */
public final class DivisorMagic {

  private DivisorMagic() {}

  /** The magic number of {@code divisor}, or 0 when it has none. */
  public static long magic(long divisor) {
    if (!reducible(divisor)) {
      return 0;
    }
    return compute(Math.abs(divisor), false);
  }

  /** The shift of {@code divisor}; 0 when it has no magic number. */
  public static int shift(long divisor) {
    if (!reducible(divisor)) {
      return 0;
    }
    return (int) compute(Math.abs(divisor), true);
  }

  /**
   * The dividend divided by the divisor whose magic number and shift these are, as a magnitude:
   * truncated toward zero, the sign of the dividend.
   */
  public static long quotient(long dividend, long magic, int shift) {
    long high = Math.multiplyHigh(dividend, magic);
    // A magic number at or above 2^63 reads as negative; the product then lacks one dividend.
    high += dividend & (magic >> 63);
    return (high >> shift) - (dividend >> 63);
  }

  /**
   * {@code dividend / factor}, truncated toward zero, for a positive {@code factor} whose {@link
   * #magic} and {@link #shift} these are, or by a hardware division when {@code magic} is 0 (the
   * factor 1). The decimal definitions that divide by the power of ten {@code 10^k} take the pair
   * as kernel constants: a fused stage inlines all three as literals, so the JIT drops the branch
   * and the magic number's sign test, and the interpreter reads them once per batch.
   */
  public static long divideByFactor(long dividend, long factor, long magic, long shift) {
    return magic == 0 ? dividend / factor : quotient(dividend, magic, (int) shift);
  }

  /**
   * The low word of {@code (dividendLow, dividendHigh) / (factorLow, factorHigh)}, truncated toward
   * zero, for a positive factor whose {@link #int128Reciprocal} and {@link #int128Shift} these are,
   * or by {@link Int128Math#divideLow} when {@code reciprocal} is 0 (the factor 1, or a factor of
   * 2^63 or more).
   */
  public static long divideByFactorLow(
      long dividendLow,
      long dividendHigh,
      long factorLow,
      long factorHigh,
      long reciprocal,
      long shift) {
    return reciprocal == 0
        ? Int128Math.divideLow(dividendLow, dividendHigh, factorLow, factorHigh)
        : int128QuotientLow(dividendLow, dividendHigh, factorLow, reciprocal, (int) shift);
  }

  /** The high word of the same quotient. */
  public static long divideByFactorHigh(
      long dividendLow,
      long dividendHigh,
      long factorLow,
      long factorHigh,
      long reciprocal,
      long shift) {
    return reciprocal == 0
        ? Int128Math.divideHigh(dividendLow, dividendHigh, factorLow, factorHigh)
        : int128QuotientHigh(dividendLow, dividendHigh, factorLow, reciprocal, (int) shift);
  }

  /**
   * The same quotient computed once: returns its high word and hands its low word to {@code low}.
   */
  public static long divideByFactorWide(
      long dividendLow,
      long dividendHigh,
      long factorLow,
      long factorHigh,
      long reciprocal,
      long shift,
      LowWordSink low) {
    return reciprocal == 0
        ? Int128Math.divide(dividendLow, dividendHigh, factorLow, factorHigh, low)
        : int128Quotient(dividendLow, dividendHigh, factorLow, reciprocal, (int) shift, low);
  }

  /**
   * Whether dividing {@code (valueLow, valueHigh)} by the factor leaves a remainder, given the low
   * word of the truncated quotient: with a reciprocal the factor is below 2^63, so the remainder
   * fits one word and is zero exactly when {@code valueLow - quotientLow * factorLow} is, modulo
   * 2^64; without one, {@link Int128Math#hasRemainder} divides.
   */
  public static boolean hasRemainderByFactor(
      long valueLow,
      long valueHigh,
      long quotientLow,
      long factorLow,
      long factorHigh,
      long reciprocal) {
    return reciprocal == 0
        ? Int128Math.hasRemainder(valueLow, valueHigh, factorLow, factorHigh)
        : valueLow - quotientLow * factorLow != 0;
  }

  /**
   * The reciprocal of an {@code INT128} divisor {@code (low, high)} whose magnitude {@code d} is in
   * {@code [2, 2^63)}: {@code floor((2^128 - 1) / n) - 2^64} for the normalized divisor {@code n =
   * d << int128Shift}, the {@code v} of Möller and Granlund's "Improved division by invariant
   * integers" (2011). It is never 0 for such a divisor, so 0 marks every other divisor (zero, ±1,
   * and magnitudes of 2^63 or more), for which the {@code ByMagic} definitions of {@link
   * Int128Definitions} run their plain overload.
   */
  public static long int128Reciprocal(long low, long high) {
    if (!int128Reducible(low, high)) {
      return 0;
    }
    long normalized = Math.abs(low) << Long.numberOfLeadingZeros(Math.abs(low));
    // (~n, ~0) / n is (2^128 - 1 - n * 2^64) / n, the reciprocal without its leading 2^64.
    return Int128Math.divideUnsignedLow(-1L, ~normalized, normalized, 0);
  }

  /** The normalizing shift of an {@code INT128} divisor; 0 when it has no reciprocal. */
  public static int int128Shift(long low, long high) {
    return int128Reducible(low, high) ? Long.numberOfLeadingZeros(Math.abs(low)) : 0;
  }

  /**
   * The low word of the signed {@code INT128} quotient of {@code (dividendLow, dividendHigh)} by
   * the divisor whose low word is {@code divisorLow} and whose {@link #int128Reciprocal} (non-zero)
   * and {@link #int128Shift} these are; truncated toward zero, as {@code Int128Math.divideLow}.
   */
  public static long int128QuotientLow(
      long dividendLow, long dividendHigh, long divisorLow, long reciprocal, int shift) {
    boolean negative = dividendHigh < 0;
    long low = negative ? Int128Math.negateLow(dividendLow) : dividendLow;
    long high = negative ? Int128Math.negateHigh(dividendLow, dividendHigh) : dividendHigh;
    long quotient = unsignedQuotientLow(low, high, Math.abs(divisorLow), reciprocal, shift);
    return negative != divisorLow < 0 ? Int128Math.negateLow(quotient) : quotient;
  }

  /** The high word of the same signed quotient, as {@code Int128Math.divideHigh}. */
  public static long int128QuotientHigh(
      long dividendLow, long dividendHigh, long divisorLow, long reciprocal, int shift) {
    boolean negative = dividendHigh < 0;
    long low = negative ? Int128Math.negateLow(dividendLow) : dividendLow;
    long high = negative ? Int128Math.negateHigh(dividendLow, dividendHigh) : dividendHigh;
    long divisor = Math.abs(divisorLow);
    long quotientHigh = unsignedQuotientHigh(low, high, divisor, reciprocal, shift);
    if (negative == divisorLow < 0) {
      return quotientHigh;
    }
    long quotientLow = unsignedQuotientLow(low, high, divisor, reciprocal, shift);
    return Int128Math.negateHigh(quotientLow, quotientHigh);
  }

  /**
   * The same signed quotient computed once: returns its high word and hands its low word to {@code
   * low}. The high word's reciprocal step leaves the remainder the low word's step starts from.
   */
  public static long int128Quotient(
      long dividendLow,
      long dividendHigh,
      long divisorLow,
      long reciprocal,
      int shift,
      LowWordSink low) {
    if (dividendHigh == dividendLow >> 63) {
      // A dividend that fits one signed word: one hardware division is cheaper than the reciprocal
      // steps, and cannot overflow, since a divisor with a reciprocal is never -1.
      long quotient = dividendLow / divisorLow;
      low.carryLow(quotient);
      return quotient >> 63;
    }
    boolean negative = dividendHigh < 0;
    long magnitudeLow = negative ? Int128Math.negateLow(dividendLow) : dividendLow;
    long magnitudeHigh = negative ? Int128Math.negateHigh(dividendLow, dividendHigh) : dividendHigh;
    long normalized = Math.abs(divisorLow) << shift;
    long middle = (magnitudeHigh << shift) | (magnitudeLow >>> (64 - shift));
    long quotientHigh = 0;
    long rest = middle;
    if (magnitudeHigh != 0) {
      quotientHigh = quotientStep(magnitudeHigh >>> (64 - shift), middle, normalized, reciprocal);
      rest = middle - quotientHigh * normalized;
    }
    long quotientLow = quotientStep(rest, magnitudeLow << shift, normalized, reciprocal);
    boolean negate = negative != divisorLow < 0;
    low.carryLow(negate ? Int128Math.negateLow(quotientLow) : quotientLow);
    return negate ? Int128Math.negateHigh(quotientLow, quotientHigh) : quotientHigh;
  }

  /**
   * The signed remainder of the same division, which takes the dividend's sign; its magnitude is
   * below 2^63, so it is one word and the high word is its sign.
   */
  public static long int128RemainderLow(
      long dividendLow, long dividendHigh, long divisorLow, long reciprocal, int shift) {
    if (dividendHigh == dividendLow >> 63) {
      // A dividend that fits one signed word: the hardware remainder truncates and takes the
      // dividend's sign as INT128 does, and is cheaper than the reciprocal steps here.
      return dividendLow % divisorLow;
    }
    boolean negative = dividendHigh < 0;
    long low = negative ? Int128Math.negateLow(dividendLow) : dividendLow;
    long high = negative ? Int128Math.negateHigh(dividendLow, dividendHigh) : dividendHigh;
    long remainder = unsignedRemainder(low, high, Math.abs(divisorLow), reciprocal, shift);
    return negative ? -remainder : remainder;
  }

  /**
   * The same signed remainder as a two-word result: returns its high word, the sign of its low
   * word, and hands the low word to {@code low}.
   */
  public static long int128Remainder(
      long dividendLow,
      long dividendHigh,
      long divisorLow,
      long reciprocal,
      int shift,
      LowWordSink low) {
    long remainder = int128RemainderLow(dividendLow, dividendHigh, divisorLow, reciprocal, shift);
    low.carryLow(remainder);
    return remainder >> 63;
  }

  /**
   * The low word of the unsigned quotient of {@code (high, low)} by {@code divisor}, {@code 2 <=
   * divisor < 2^63}, whose {@link #int128Reciprocal} and {@link #int128Shift} these are. The
   * dividend shifted by {@code shift} spans three words; a dividend that fits one word (high word
   * zero) needs only the step of the low word.
   */
  public static long unsignedQuotientLow(
      long low, long high, long divisor, long reciprocal, int shift) {
    long normalized = divisor << shift;
    long middle = (high << shift) | (low >>> (64 - shift));
    return quotientStep(
        high == 0 ? middle : rest(high, middle, normalized, reciprocal, shift),
        low << shift,
        normalized,
        reciprocal);
  }

  /** The high word of the same unsigned quotient. */
  public static long unsignedQuotientHigh(
      long low, long high, long divisor, long reciprocal, int shift) {
    if (high == 0) {
      return 0;
    }
    long normalized = divisor << shift;
    long middle = (high << shift) | (low >>> (64 - shift));
    return quotientStep(high >>> (64 - shift), middle, normalized, reciprocal);
  }

  /** The unsigned remainder of the same division; below {@code divisor}. */
  public static long unsignedRemainder(
      long low, long high, long divisor, long reciprocal, int shift) {
    long normalized = divisor << shift;
    long middle = (high << shift) | (low >>> (64 - shift));
    long rest = high == 0 ? middle : rest(high, middle, normalized, reciprocal, shift);
    long shiftedLow = low << shift;
    long quotientLow = quotientStep(rest, shiftedLow, normalized, reciprocal);
    return (shiftedLow - quotientLow * normalized) >>> shift;
  }

  /** The remainder of the top two words of the shifted dividend, the high word of the next step. */
  private static long rest(long high, long middle, long normalized, long reciprocal, int shift) {
    return middle
        - quotientStep(high >>> (64 - shift), middle, normalized, reciprocal) * normalized;
  }

  /**
   * The quotient of the unsigned {@code (high, low)} by a normalized divisor ({@code 2^63 <=
   * divisor}), {@code high < divisor}: Möller and Granlund's algorithm 4, two multiplies and two
   * corrections instead of a hardware division. The remainder is {@code low - quotient * divisor},
   * modulo 2^64.
   */
  private static long quotientStep(long high, long low, long divisor, long reciprocal) {
    long productLow = reciprocal * high;
    long quotient = Math.unsignedMultiplyHigh(reciprocal, high);
    long sumLow = productLow + low;
    quotient += high + (Long.compareUnsigned(sumLow, productLow) < 0 ? 1 : 0) + 1;
    long remainder = low - quotient * divisor;
    // The first correction is taken about half the time, so it is a mask rather than a branch; the
    // second is rare.
    long mask = Long.compareUnsigned(remainder, sumLow) > 0 ? -1L : 0L;
    quotient += mask;
    remainder += divisor & mask;
    if (Long.compareUnsigned(remainder, divisor) >= 0) {
      quotient++;
    }
    return quotient;
  }

  private static boolean int128Reducible(long low, long high) {
    // A magnitude below 2^63: the high word only extends the low word's sign.
    return high == (low >> 63) && low != Long.MIN_VALUE && low != 0 && low != 1 && low != -1;
  }

  private static boolean reducible(long divisor) {
    return divisor != 0 && divisor != 1 && divisor != -1 && divisor != Long.MIN_VALUE;
  }

  /**
   * The magic number of {@code d}, {@code 2 <= d < 2^63}, or its shift; returned one at a time so a
   * per-batch call allocates nothing.
   */
  private static long compute(long d, boolean shift) {
    final long two63 = Long.MIN_VALUE;
    long anc = two63 - 1 - Long.remainderUnsigned(two63, d);
    int p = 63;
    long q1 = Long.divideUnsigned(two63, anc);
    long r1 = two63 - q1 * anc;
    long q2 = Long.divideUnsigned(two63, d);
    long r2 = two63 - q2 * d;
    long delta;
    do {
      p++;
      q1 = 2 * q1;
      r1 = 2 * r1;
      if (Long.compareUnsigned(r1, anc) >= 0) {
        q1++;
        r1 -= anc;
      }
      q2 = 2 * q2;
      r2 = 2 * r2;
      if (Long.compareUnsigned(r2, d) >= 0) {
        q2++;
        r2 -= d;
      }
      delta = d - r2;
    } while (Long.compareUnsigned(q1, delta) < 0 || (q1 == delta && r1 == 0));
    return shift ? p - 64 : q2 + 1;
  }
}
