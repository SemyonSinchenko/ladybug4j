package io.github.semyonsinchenko.ladybug4j.common.types.internal;

/**
 * The quotient of two unscaled decimals, {@code left * 10^exponent / right}, rounded half away from
 * zero and bounded by a power of ten, without forming the product: {@code left} and {@code right}
 * are below {@code 10^38} in magnitude, but the scaled dividend may need 273 bits. The quotient is
 * computed by decimal long division: the integer quotient and remainder of the magnitudes, then,
 * for each chunk of at most 18 digits of the exponent, the quotient times {@code 10^k} plus the
 * remainder times {@code 10^k} divided by the divisor. That step's quotient is below {@code 10^k},
 * one word; when the divisor fits one word the scaled remainder fits two and {@link Int128Math}
 * divides it, otherwise one step of Knuth's algorithm D divides the three-word scaled remainder by
 * the normalized two-word divisor.
 *
 * <p>The methods return the quotient's magnitude; the caller applies the sign, which is negative
 * when exactly one operand is. A magnitude at or above the bound, or a zero divisor, is a failure:
 * every method then returns -1, which is no high word of a magnitude below {@code 10^38} (below
 * 2^63) and no magnitude below {@code 10^18}. A two-word magnitude is computed once: {@link
 * #magnitudeHigh} returns its high word and hands the low word to a {@link LowWordSink}. Nothing
 * allocates.
 *
 * <p>{@link #remainderWord} and {@link #remainderHigh} give the magnitude of the truncated
 * remainder of two decimals at the larger of their scales with the same chunked steps, keeping only
 * the remainder.
 */
public final class DecimalDivision {

  /** The failure result of {@link #magnitudeHigh} and {@link #magnitudeWord}. */
  public static final long FAILED = -1;

  /** The largest chunk of the exponent one step multiplies by: {@code 10^18 < 2^60}. */
  private static final int CHUNK_DIGITS = 18;

  private DecimalDivision() {}

  /**
   * The high word of the quotient's magnitude, or {@link #FAILED}; the low word goes to {@code
   * low}, and is unspecified on failure.
   */
  public static long magnitudeHigh(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long exponent,
      long boundLow,
      long boundHigh,
      LowWordSink low) {
    return magnitude(leftLow, leftHigh, rightLow, rightHigh, exponent, boundLow, boundHigh, low);
  }

  /**
   * The quotient's magnitude for a bound of at most {@code 10^18}, whose magnitudes fit a word, or
   * {@link #FAILED}.
   */
  public static long magnitudeWord(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long exponent, long bound) {
    // Every failure returns FAILED whichever word is asked for, and a magnitude below 10^18 is
    // its own low word.
    return magnitude(leftLow, leftHigh, rightLow, rightHigh, exponent, bound, 0, null);
  }

  /** Whether the quotient of the signed operands is negative or a negative zero's sign. */
  public static boolean negative(long leftHigh, long rightHigh) {
    return (leftHigh < 0) != (rightHigh < 0);
  }

  private static long magnitude(
      long leftLow,
      long leftHigh,
      long rightLow,
      long rightHigh,
      long exponent,
      long boundLow,
      long boundHigh,
      LowWordSink low) {
    if ((rightLow | rightHigh) == 0) {
      return FAILED;
    }
    long dividendLow = leftHigh < 0 ? Int128Math.negateLow(leftLow) : leftLow;
    long dividendHigh = leftHigh < 0 ? Int128Math.negateHigh(leftLow, leftHigh) : leftHigh;
    long divisorLow = rightHigh < 0 ? Int128Math.negateLow(rightLow) : rightLow;
    long divisorHigh = rightHigh < 0 ? Int128Math.negateHigh(rightLow, rightHigh) : rightHigh;
    long quotientLow =
        Int128Math.divideUnsignedLow(dividendLow, dividendHigh, divisorLow, divisorHigh);
    long quotientHigh = Int128Math.divideUnsignedHigh(dividendHigh, divisorLow, divisorHigh);
    long productLow = Int128Math.multiplyLow(quotientLow, divisorLow);
    long productHigh = Int128Math.multiplyHigh(quotientLow, quotientHigh, divisorLow, divisorHigh);
    long remainderLow = dividendLow - productLow;
    long remainderHigh =
        Int128Math.subtractHigh(dividendLow, dividendHigh, productLow, productHigh);
    if (Int128Math.compareUnsigned(quotientLow, quotientHigh, boundLow, boundHigh) >= 0) {
      return FAILED;
    }
    int shift = divisorHigh == 0 ? 0 : Long.numberOfLeadingZeros(divisorHigh);
    long normalizedHigh = shiftLeftHigh(divisorLow, divisorHigh, shift);
    long normalizedLow = divisorLow << shift;
    for (int remaining = (int) exponent; remaining > 0; remaining -= CHUNK_DIGITS) {
      long factor = Int128Math.pow10Low(Math.min(remaining, CHUNK_DIGITS));
      if (Int128Math.unsignedMultiplyOverflows(quotientLow, quotientHigh, factor, 0)) {
        return FAILED;
      }
      long scaledLow = quotientLow * factor;
      long scaledHigh = Int128Math.multiplyHigh(quotientLow, quotientHigh, factor, 0);
      long digits;
      if (divisorHigh == 0) {
        // remainder < divisor < 2^64, so remainder * factor < 2^124.
        long productWordLow = remainderLow * factor;
        long productWordHigh = Math.unsignedMultiplyHigh(remainderLow, factor);
        digits = Int128Math.divideUnsignedLow(productWordLow, productWordHigh, divisorLow, 0);
        remainderLow = productWordLow - digits * divisorLow;
      } else {
        digits =
            stepQuotient(remainderLow, remainderHigh, factor, normalizedLow, normalizedHigh, shift);
        // The remainder is below the divisor: its high word follows from the low words.
        long usedLow = digits * divisorLow;
        long usedHigh = Int128Math.multiplyHigh(digits, 0, divisorLow, divisorHigh);
        long scaledRemainderLow = remainderLow * factor;
        long scaledRemainderHigh = Int128Math.multiplyHigh(remainderLow, remainderHigh, factor, 0);
        remainderHigh =
            Int128Math.subtractHigh(scaledRemainderLow, scaledRemainderHigh, usedLow, usedHigh);
        remainderLow = scaledRemainderLow - usedLow;
      }
      quotientLow = scaledLow + digits;
      quotientHigh = scaledHigh + (Long.compareUnsigned(quotientLow, scaledLow) < 0 ? 1 : 0);
      if (Int128Math.compareUnsigned(quotientLow, quotientHigh, boundLow, boundHigh) >= 0) {
        return FAILED;
      }
    }
    // Half away from zero on the magnitude: up when remainder >= divisor - remainder.
    long restLow = divisorLow - remainderLow;
    long restHigh = Int128Math.subtractHigh(divisorLow, divisorHigh, remainderLow, remainderHigh);
    if (Int128Math.compareUnsigned(remainderLow, remainderHigh, restLow, restHigh) >= 0) {
      quotientLow++;
      quotientHigh += quotientLow == 0 ? 1 : 0;
      if (Int128Math.compareUnsigned(quotientLow, quotientHigh, boundLow, boundHigh) >= 0) {
        return FAILED;
      }
    }
    return words(quotientLow, quotientHigh, low);
  }

  /**
   * The magnitude of the truncated remainder of two unscaled decimals brought to their larger
   * scale, for a remainder below 2^64: {@code |left| * 10^exponent mod |right|} for an exponent of
   * at least 0 (the dividend has the smaller scale), else {@code |left| mod (|right| *
   * 10^-exponent)}, which is {@code |left|} when the scaled divisor passes 128 bits. The magnitude
   * is below the scaled divisor and at most the scaled dividend, so it never overflows. Unspecified
   * for a zero divisor, which the caller rejects.
   */
  public static long remainderWord(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long exponent) {
    return remainder(leftLow, leftHigh, rightLow, rightHigh, exponent, null);
  }

  /**
   * The high word of {@link #remainderWord}'s magnitude at any size; the low word goes to {@code
   * low}.
   */
  public static long remainderHigh(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long exponent, LowWordSink low) {
    return remainder(leftLow, leftHigh, rightLow, rightHigh, exponent, low);
  }

  private static long remainder(
      long leftLow, long leftHigh, long rightLow, long rightHigh, long exponent, LowWordSink low) {
    if ((rightLow | rightHigh) == 0) {
      return 0;
    }
    long dividendLow = leftHigh < 0 ? Int128Math.negateLow(leftLow) : leftLow;
    long dividendHigh = leftHigh < 0 ? Int128Math.negateHigh(leftLow, leftHigh) : leftHigh;
    long divisorLow = rightHigh < 0 ? Int128Math.negateLow(rightLow) : rightLow;
    long divisorHigh = rightHigh < 0 ? Int128Math.negateHigh(rightLow, rightHigh) : rightHigh;
    if (exponent < 0) {
      int digits = (int) -exponent;
      long factorLow = Int128Math.pow10Low(digits);
      long factorHigh = Int128Math.pow10High(digits);
      if (Int128Math.unsignedMultiplyOverflows(divisorLow, divisorHigh, factorLow, factorHigh)) {
        // The scaled divisor is at least 2^128, above every dividend below 10^38.
        return words(dividendLow, dividendHigh, low);
      }
      long scaledLow = Int128Math.multiplyLow(divisorLow, factorLow);
      long scaledHigh = Int128Math.multiplyHigh(divisorLow, divisorHigh, factorLow, factorHigh);
      return words(
          Int128Math.remainderUnsignedLow(dividendLow, dividendHigh, scaledLow, scaledHigh),
          Int128Math.remainderUnsignedHigh(dividendLow, dividendHigh, scaledLow, scaledHigh),
          low);
    }
    // (a * 10^k) mod d = ((a mod d) * 10^k) mod d, one chunk of the exponent at a time.
    long remainderLow =
        Int128Math.remainderUnsignedLow(dividendLow, dividendHigh, divisorLow, divisorHigh);
    long remainderHigh =
        Int128Math.remainderUnsignedHigh(dividendLow, dividendHigh, divisorLow, divisorHigh);
    int shift = divisorHigh == 0 ? 0 : Long.numberOfLeadingZeros(divisorHigh);
    long normalizedHigh = shiftLeftHigh(divisorLow, divisorHigh, shift);
    long normalizedLow = divisorLow << shift;
    for (int remaining = (int) exponent; remaining > 0; remaining -= CHUNK_DIGITS) {
      long factor = Int128Math.pow10Low(Math.min(remaining, CHUNK_DIGITS));
      if (divisorHigh == 0) {
        // remainder < divisor < 2^64, so remainder * factor < 2^124.
        long productLow = remainderLow * factor;
        long productHigh = Math.unsignedMultiplyHigh(remainderLow, factor);
        remainderLow = Int128Math.remainderUnsignedLow(productLow, productHigh, divisorLow, 0);
      } else {
        long digits =
            stepQuotient(remainderLow, remainderHigh, factor, normalizedLow, normalizedHigh, shift);
        long usedLow = digits * divisorLow;
        long usedHigh = Int128Math.multiplyHigh(digits, 0, divisorLow, divisorHigh);
        long scaledRemainderLow = remainderLow * factor;
        long scaledRemainderHigh = Int128Math.multiplyHigh(remainderLow, remainderHigh, factor, 0);
        remainderHigh =
            Int128Math.subtractHigh(scaledRemainderLow, scaledRemainderHigh, usedLow, usedHigh);
        remainderLow = scaledRemainderLow - usedLow;
      }
    }
    return words(remainderLow, remainderHigh, low);
  }

  /** The low word without a sink, else the high word after handing the low word to {@code low}. */
  private static long words(long lowWord, long highWord, LowWordSink low) {
    if (low == null) {
      return lowWord;
    }
    low.carryLow(lowWord);
    return highWord;
  }

  /**
   * The one-word quotient of {@code remainder * factor} by the divisor whose normalized words
   * ({@code divisor << shift}, top bit set) these are, for {@code remainder < divisor} and a
   * divisor of at least 2^64: Knuth's algorithm D, estimating from the top two words of the
   * normalized three-word dividend by the divisor's top word and correcting at most twice.
   */
  private static long stepQuotient(
      long remainderLow,
      long remainderHigh,
      long factor,
      long normalizedLow,
      long normalizedHigh,
      int shift) {
    long word0 = remainderLow * factor;
    long carry = Math.unsignedMultiplyHigh(remainderLow, factor);
    long middle = remainderHigh * factor;
    long word1 = middle + carry;
    long word2 =
        Math.unsignedMultiplyHigh(remainderHigh, factor)
            + (Long.compareUnsigned(word1, middle) < 0 ? 1 : 0);
    // remainder * factor < divisor * 2^60, so the shifted dividend fits three words and its top
    // word is below the normalized divisor's top word.
    long top2 = shiftLeftHigh(word1, word2, shift);
    long top1 = shiftLeftHigh(word0, word1, shift);
    long top0 = word0 << shift;
    long estimate = Int128Math.divideUnsignedLow(top1, top2, normalizedHigh, 0);
    long product0 = estimate * normalizedLow;
    long productCarry = Math.unsignedMultiplyHigh(estimate, normalizedLow);
    long productMiddle = estimate * normalizedHigh;
    long product1 = productMiddle + productCarry;
    long product2 =
        Math.unsignedMultiplyHigh(estimate, normalizedHigh)
            + (Long.compareUnsigned(product1, productMiddle) < 0 ? 1 : 0);
    while (compareUnsigned(product2, product1, product0, top2, top1, top0) > 0) {
      estimate--;
      long borrow0 = Long.compareUnsigned(product0, normalizedLow) < 0 ? 1 : 0;
      product0 -= normalizedLow;
      long lowered1 = product1 - normalizedHigh;
      long borrow1 =
          (Long.compareUnsigned(product1, normalizedHigh) < 0 ? 1 : 0)
              | (Long.compareUnsigned(lowered1, borrow0) < 0 ? 1 : 0);
      product1 = lowered1 - borrow0;
      product2 -= borrow1;
    }
    return estimate;
  }

  /** The high word of {@code (high, low) << shift}, {@code 0 <= shift < 64}. */
  private static long shiftLeftHigh(long low, long high, int shift) {
    return shift == 0 ? high : (high << shift) | (low >>> (64 - shift));
  }

  private static int compareUnsigned(
      long left2, long left1, long left0, long right2, long right1, long right0) {
    if (left2 != right2) {
      return Long.compareUnsigned(left2, right2);
    }
    if (left1 != right1) {
      return Long.compareUnsigned(left1, right1);
    }
    return Long.compareUnsigned(left0, right0);
  }
}
