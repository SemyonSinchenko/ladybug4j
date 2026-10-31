package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/** Hand-checked x87 steps of change 43 design D8: each rounds to 64 bits, nearest-even. */
class X87Test {

  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);

  private final X87 x87 = new X87();

  /** The accumulator's exact value. */
  private BigDecimal value() {
    BigDecimal magnitude = new BigDecimal(new BigInteger(Long.toUnsignedString(x87.significand())));
    int exponent = x87.exponent();
    magnitude =
        exponent >= 0
            ? magnitude.multiply(new BigDecimal(BigInteger.ONE.shiftLeft(exponent)))
            : magnitude.divide(new BigDecimal(BigInteger.ONE.shiftLeft(-exponent)));
    return x87.negative() ? magnitude.negate() : magnitude;
  }

  private static BigDecimal integer(BigInteger value) {
    return new BigDecimal(value);
  }

  @Test
  void loadsAreExactAndNormalized() {
    x87.loadUnsigned(-1L);
    assertEquals(integer(TWO_64.subtract(BigInteger.ONE)), value());
    x87.loadSigned(Long.MIN_VALUE);
    assertEquals(integer(BigInteger.ONE.shiftLeft(63).negate()), value());
    assertEquals(Long.MIN_VALUE, x87.significand());
    x87.loadSigned(5);
    assertEquals(0xA000_0000_0000_0000L, x87.significand());
    assertEquals(-61, x87.exponent());
  }

  @Test
  void multiplyRoundsTo64BitsNearestEven() {
    // (2^64 - 1) * 3 = 3 * 2^64 - 3 needs 66 bits; the dropped .25 rounds down.
    x87.loadUnsigned(-1L);
    x87.multiplyUnsigned(3);
    assertEquals(
        integer(BigInteger.valueOf(3).shiftLeft(64).subtract(BigInteger.valueOf(4))), value());
    // (2^63 + 1) * 3 = 3 * 2^63 + 3 needs 65 bits; the dropped half ties to the even 3 * 2^63 + 4.
    x87.loadUnsigned(Long.MIN_VALUE + 1);
    x87.multiplyUnsigned(3);
    assertEquals(integer(BigInteger.valueOf(3).shiftLeft(63).add(BigInteger.valueOf(4))), value());
    // (2^63 + 3) * 2 is exact.
    x87.loadUnsigned(Long.MIN_VALUE + 3);
    x87.multiplyUnsigned(2);
    assertEquals(integer(BigInteger.ONE.shiftLeft(64).add(BigInteger.valueOf(6))), value());
  }

  @Test
  void addRoundsTo64BitsNearestEven() {
    // 2^64 + 1: the dropped half ties to the even 2^64.
    x87.loadUnsigned(-1L);
    x87.addUnsigned(2);
    assertEquals(integer(TWO_64), value());
    // 2^64 + 3: the dropped half ties up to the even 2^64 + 4.
    x87.loadUnsigned(-1L);
    x87.addUnsigned(4);
    assertEquals(integer(TWO_64.add(BigInteger.valueOf(4))), value());
    // A far smaller addend only sets the sticky bit: 2^100 + 1 rounds back to 2^100.
    x87.loadUnsigned(1L << 50);
    x87.multiplyUnsigned(1L << 50);
    x87.addUnsigned(1);
    assertEquals(integer(BigInteger.ONE.shiftLeft(100)), value());
    // Subtracting a far smaller value takes the sticky path: 2^100 - 1 rounds back up to 2^100.
    x87.addSigned(-1);
    assertEquals(integer(BigInteger.ONE.shiftLeft(100)), value());
    // Cancellation to zero gives +0.
    x87.loadSigned(-7);
    x87.addUnsigned(7);
    assertEquals(0, x87.significand());
    assertFalse(x87.negative());
    // Mixed signs: -5 + 3 = -2.
    x87.loadSigned(-5);
    x87.addUnsigned(3);
    assertEquals(BigDecimal.valueOf(-2), value().stripTrailingZeros());
  }

  @Test
  void divideRoundsTo64BitsNearestEven() {
    // 1/3 = 0.0101...: the first dropped bit is 1 and more follow, so 0xAAAA...AAAB * 2^-65.
    x87.loadUnsigned(1);
    x87.divideUnsigned(3);
    assertEquals(0xAAAA_AAAA_AAAA_AAABL, x87.significand());
    assertEquals(-65, x87.exponent());
    // 2/3: the same significand, one binade up.
    x87.loadUnsigned(2);
    x87.divideUnsigned(3);
    assertEquals(0xAAAA_AAAA_AAAA_AAABL, x87.significand());
    assertEquals(-64, x87.exponent());
    // 10/4 = 2.5 is exact.
    x87.loadUnsigned(10);
    x87.divideUnsigned(4);
    assertEquals(new BigDecimal("2.5"), value().stripTrailingZeros());
    // 5/3 = 1.1010...: 0xD555...5555 then 0101..., so rounds down.
    x87.loadUnsigned(5);
    x87.divideUnsigned(3);
    assertEquals(0xD555_5555_5555_5555L, x87.significand());
    // A negative dividend keeps its sign.
    x87.loadSigned(-9);
    x87.divideUnsigned(2);
    assertEquals(new BigDecimal("-4.5"), value().stripTrailingZeros());
  }

  @Test
  void toDoubleRoundsTo53BitsNearestEven() {
    // 2^53 + 1 ties to the even 2^53; 2^53 + 3 ties up to 2^53 + 4.
    x87.loadUnsigned((1L << 53) + 1);
    assertEquals(0x1p53, x87.toDouble());
    x87.loadUnsigned((1L << 53) + 3);
    assertEquals(0x1p53 + 4, x87.toDouble());
    x87.loadSigned(-((1L << 53) + 3));
    assertEquals(-(0x1p53 + 4), x87.toDouble());
    // Rounding up across the binade: 2^64 - 1 becomes 2^64.
    x87.loadUnsigned(-1L);
    assertEquals(0x1p64, x87.toDouble());
    x87.loadUnsigned(0);
    assertEquals(0.0, x87.toDouble());
  }

  @Test
  void castInt128ToLongDoubleTakesBothNativeBranches() {
    // high = -1: -(UINT64_MAX - low) - 1, exact.
    x87.loadInt128(0, -1);
    assertEquals(integer(TWO_64.negate()), value());
    x87.loadInt128(-1, -1);
    assertEquals(BigDecimal.valueOf(-1), value().stripTrailingZeros());
    // Otherwise high * (2^64 - 1) + low: 2^64 converts to 2^64 - 1, as native does.
    x87.loadInt128(0, 1);
    assertEquals(integer(TWO_64.subtract(BigInteger.ONE)), value());
    // 2 * (2^64 - 1) + 5 = 2^65 + 3 needs 66 bits; the dropped .75 rounds up to 2^65 + 4.
    x87.loadInt128(5, 2);
    assertEquals(integer(BigInteger.ONE.shiftLeft(65).add(BigInteger.valueOf(4))), value());
    // -2^65 converts to -2 * (2^64 - 1) = -(2^65 - 2), exact.
    x87.loadInt128(0, -2);
    assertEquals(integer(BigInteger.ONE.shiftLeft(65).subtract(BigInteger.TWO).negate()), value());
    // A small sum: high 0 converts exactly.
    x87.loadInt128(7, 0);
    assertEquals(BigDecimal.valueOf(7), value().stripTrailingZeros());
  }

  @Test
  void averageMatchesNativeForASmallSum() {
    assertEquals(0x4002aaaaaaaaaaabL, Double.doubleToRawLongBits(x87.average(7, 0, 3)));
    assertEquals(-0.5, x87.average(-1, -1, 2));
    assertTrue(Double.isFinite(x87.average(-1, Long.MAX_VALUE, 1)));
  }
}
