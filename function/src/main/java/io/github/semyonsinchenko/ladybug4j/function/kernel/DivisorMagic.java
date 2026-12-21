package io.github.semyonsinchenko.ladybug4j.function.kernel;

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
