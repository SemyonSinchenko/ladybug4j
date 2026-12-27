package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/**
 * {@link ExactAverage} against the exact quotient rounded once to {@code double}, nearest-even:
 * small and wide sums, both signs, counts up to {@code Long.MAX_VALUE}, and seeded random words.
 */
class ExactAverageTest {

  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);

  /** The exact quotient rounded once: enough digits that the decimal rounding cannot matter. */
  private static double expected(BigInteger sum, long count) {
    BigDecimal quotient =
        new BigDecimal(sum)
            .divide(BigDecimal.valueOf(count), new MathContext(80, RoundingMode.HALF_EVEN));
    return quotient.doubleValue();
  }

  private static BigInteger signed(long low, long high) {
    return BigInteger.valueOf(high).shiftLeft(64).add(new BigInteger(Long.toUnsignedString(low)));
  }

  private static BigInteger unsigned(long low, long high) {
    return new BigInteger(Long.toUnsignedString(high))
        .multiply(TWO_64)
        .add(new BigInteger(Long.toUnsignedString(low)));
  }

  private static void check(long low, long high, long count) {
    assertEquals(
        expected(signed(low, high), count),
        ExactAverage.signed(low, high, count),
        "signed " + signed(low, high) + " / " + count);
    assertEquals(
        expected(unsigned(low, high), count),
        ExactAverage.unsigned(low, high, count),
        "unsigned " + unsigned(low, high) + " / " + count);
  }

  @Test
  void edgeSumsAndCounts() {
    long[] lows = {0, 1, -1, 3, Long.MAX_VALUE, Long.MIN_VALUE, (1L << 53) + 1, 0x123456789abcdefL};
    long[] highs = {0, -1, 1, Long.MAX_VALUE, Long.MIN_VALUE, 12345};
    long[] counts = {1, 2, 3, 7, 10, (1L << 53) + 1, Long.MAX_VALUE};
    for (long low : lows) {
      for (long high : highs) {
        for (long count : counts) {
          check(low, high, count);
        }
      }
    }
  }

  @Test
  void seededRandomWords() {
    SplittableRandom random = new SplittableRandom(366);
    for (int i = 0; i < 20_000; i++) {
      long low = random.nextLong();
      long high =
          random.nextInt(4) == 0 ? random.nextLong() : random.nextLong() >> random.nextInt(64);
      long count = Math.max(1, random.nextLong() >>> random.nextInt(64));
      check(low, high, count);
    }
  }

  @Test
  void exactAndTiedQuotients() {
    assertEquals(2.5, ExactAverage.signed(5, 0, 2));
    assertEquals(-2.5, ExactAverage.signed(-5, -1, 2));
    // 2^54 + 2 over 2 is 2^53 + 1, a tie between 2^53 and 2^53 + 2: even wins.
    assertEquals(9007199254740992.0, ExactAverage.signed((1L << 54) + 2, 0, 2));
    assertEquals(-0x1p127, ExactAverage.signed(0, Long.MIN_VALUE, 1));
  }
}
