package io.github.semyonsinchenko.ladybug4j.common.types.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class DecimalDivisionTest {

  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);

  @Test
  void smallQuotientsRoundHalfAwayFromZero() {
    assertQuotient(100, 300, 5, 7);
    assertQuotient(200, 300, 5, 7);
    assertQuotient(-200, 300, 5, 7);
    assertQuotient(5, 2, 5, 7);
    assertQuotient(-5, 2, 0, 7);
    assertQuotient(5, -2, 0, 7);
    assertQuotient(-5, -2, 0, 7);
    assertQuotient(1, 3, 0, 7);
    assertQuotient(0, -3, 6, 7);
  }

  @Test
  void zeroDivisorFails() {
    assertEquals(DecimalDivision.FAILED, DecimalDivision.magnitudeHigh(1, 0, 0, 0, 6, 1000, 0));
    assertEquals(DecimalDivision.FAILED, DecimalDivision.magnitudeWord(1, 0, 0, 0, 6, 1000));
  }

  @Test
  void boundFails() {
    // 10^37 / 10^-10 at scale 6 needs 48 integer digits.
    BigInteger left = BigInteger.TEN.pow(37);
    assertFailure(left, BigInteger.ONE, 16, BigInteger.TEN.pow(38));
    // Exactly the bound after rounding: 99.5 rounds to 100 against a bound of 100.
    assertFailure(BigInteger.valueOf(995), BigInteger.TEN, 0, BigInteger.valueOf(100));
    assertQuotient(BigInteger.valueOf(994), BigInteger.TEN, 0, BigInteger.valueOf(100));
  }

  @Test
  void seededOperandsAgreeWithBigDecimal() {
    SplittableRandom random = new SplittableRandom(365);
    BigInteger limit = BigInteger.TEN.pow(38);
    for (int i = 0; i < 200_000; i++) {
      BigInteger left = operand(random, limit);
      BigInteger right = operand(random, limit);
      if (right.signum() == 0) {
        continue;
      }
      int exponent = random.nextInt(80);
      int precision = 1 + random.nextInt(38);
      assertCase(left, right, exponent, BigInteger.TEN.pow(precision));
    }
  }

  @Test
  void divisorsAroundTwoTo64() {
    SplittableRandom random = new SplittableRandom(2064);
    BigInteger limit = BigInteger.TEN.pow(38);
    for (int i = 0; i < 50_000; i++) {
      BigInteger right = TWO_64.add(BigInteger.valueOf(random.nextLong(-1000, 1000)));
      if (random.nextBoolean()) {
        right = right.negate();
      }
      BigInteger left = operand(random, limit);
      assertCase(left, right, random.nextInt(60), limit);
    }
  }

  private static BigInteger operand(SplittableRandom random, BigInteger limit) {
    int digits = random.nextInt(39);
    BigInteger value = new BigInteger(130, new java.util.Random(random.nextLong()));
    value = value.mod(BigInteger.TEN.pow(digits).max(BigInteger.ONE));
    value = value.min(limit.subtract(BigInteger.ONE));
    return random.nextBoolean() ? value.negate() : value;
  }

  private static void assertQuotient(long left, long right, int exponent, int precision) {
    assertCase(
        BigInteger.valueOf(left),
        BigInteger.valueOf(right),
        exponent,
        BigInteger.TEN.pow(precision));
  }

  private static void assertQuotient(
      BigInteger left, BigInteger right, int exponent, BigInteger bound) {
    assertCase(left, right, exponent, bound);
  }

  private static void assertFailure(
      BigInteger left, BigInteger right, int exponent, BigInteger bound) {
    assertEquals(
        DecimalDivision.FAILED,
        DecimalDivision.magnitudeHigh(
            left.longValue(),
            left.shiftRight(64).longValue(),
            right.longValue(),
            right.shiftRight(64).longValue(),
            exponent,
            bound.longValue(),
            bound.shiftRight(64).longValue()));
  }

  private static void assertCase(
      BigInteger left, BigInteger right, int exponent, BigInteger bound) {
    BigInteger expected =
        new BigDecimal(left)
            .multiply(BigDecimal.TEN.pow(exponent))
            .divide(new BigDecimal(right), 0, RoundingMode.HALF_UP)
            .toBigIntegerExact()
            .abs();
    long leftLow = left.longValue();
    long leftHigh = left.shiftRight(64).longValue();
    long rightLow = right.longValue();
    long rightHigh = right.shiftRight(64).longValue();
    long boundLow = bound.longValue();
    long boundHigh = bound.shiftRight(64).longValue();
    long high =
        DecimalDivision.magnitudeHigh(
            leftLow, leftHigh, rightLow, rightHigh, exponent, boundLow, boundHigh);
    String context = left + " * 10^" + exponent + " / " + right + " < " + bound;
    if (expected.compareTo(bound) >= 0) {
      assertEquals(DecimalDivision.FAILED, high, context);
      return;
    }
    long low =
        DecimalDivision.magnitudeLow(
            leftLow, leftHigh, rightLow, rightHigh, exponent, boundLow, boundHigh);
    BigInteger actual = BigInteger.valueOf(high).shiftLeft(64).add(unsigned(low));
    assertEquals(expected, actual, context);
    if (bound.compareTo(BigInteger.TEN.pow(18)) <= 0) {
      assertEquals(
          expected.longValueExact(),
          DecimalDivision.magnitudeWord(leftLow, leftHigh, rightLow, rightHigh, exponent, boundLow),
          context);
    }
  }

  private static BigInteger unsigned(long word) {
    return BigInteger.valueOf(word).and(TWO_64.subtract(BigInteger.ONE));
  }
}
