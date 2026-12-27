package io.github.semyonsinchenko.ladybug4j.common.types;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

class Int128MathTest {

  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);
  private static final BigInteger INT128_MIN = BigInteger.ONE.shiftLeft(127).negate();
  private static final BigInteger INT128_MAX =
      BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
  private static final BigInteger MASK_64 = TWO_64.subtract(BigInteger.ONE);

  // Escaping sink so the JIT cannot drop the measured calls.
  static volatile long sink;

  /** Boundary words: carries between the words, extremes, small values and divisor widths. */
  private static List<BigInteger> samples() {
    List<BigInteger> values = new ArrayList<>();
    for (String text :
        new String[] {
          "0",
          "1",
          "-1",
          "2",
          "-2",
          "7",
          "-7",
          "10",
          "9223372036854775807",
          "9223372036854775808",
          "-9223372036854775808",
          "-9223372036854775809",
          "18446744073709551615",
          "18446744073709551616",
          "-18446744073709551616",
          "18446744073709551617",
          "4294967295",
          "4294967296",
          "340282366920938463463374607431768211455",
          "170141183460469231731687303715884105727",
          "-170141183460469231731687303715884105728",
          "170141183460469231731687303715884105728",
          "99999999999999999999999999999999999999",
          "1000000000000000000000000000000000000",
          "79228162514264337593543950336",
          "-79228162514264337593543950335",
          "36893488147419103232"
        }) {
      values.add(new BigInteger(text));
    }
    SplittableRandom random = new SplittableRandom(123);
    for (int i = 0; i < 300; i++) {
      int bits = 1 + random.nextInt(127);
      BigInteger value = new BigInteger(bits, new java.util.Random(random.nextLong()));
      values.add(random.nextBoolean() ? value : value.negate());
    }
    return values;
  }

  private static long low(BigInteger value) {
    return value.and(MASK_64).longValue();
  }

  private static long high(BigInteger value) {
    return value.shiftRight(64).and(MASK_64).longValue();
  }

  private static BigInteger signed(long low, long high) {
    return BigInteger.valueOf(high).shiftLeft(64).add(new BigInteger(Long.toUnsignedString(low)));
  }

  private static BigInteger unsigned(long low, long high) {
    return signed(low, high).mod(TWO_128);
  }

  private static boolean inSigned(BigInteger value) {
    return value.compareTo(INT128_MIN) >= 0 && value.compareTo(INT128_MAX) <= 0;
  }

  private static boolean inUnsigned(BigInteger value) {
    return value.signum() >= 0 && value.compareTo(TWO_128) < 0;
  }

  @Test
  void signedWordsAgreeWithTheReference() {
    List<BigInteger> values = new ArrayList<>();
    for (BigInteger value : samples()) {
      if (inSigned(value)) {
        values.add(value);
      }
    }
    for (BigInteger left : values) {
      long ll = low(left);
      long lh = high(left);
      assertEquals(left, signed(ll, lh));
      assertEquals(left.toString(), Int128Math.toString(ll, lh));
      assertEquals(
          left.negate().mod(TWO_128),
          unsigned(Int128Math.negateLow(ll), Int128Math.negateHigh(ll, lh)));
      assertEquals(
          left.compareTo(BigInteger.valueOf(left.longValue())) == 0,
          Int128Math.fitsInLong(ll, lh),
          left.toString());
      for (BigInteger right : values) {
        long rl = low(right);
        long rh = high(right);
        String pair = left + " " + right;
        assertEquals(
            Integer.signum(left.compareTo(right)),
            Integer.signum(Int128Math.compare(ll, lh, rl, rh)),
            pair);
        BigInteger sum = left.add(right);
        assertEquals(
            sum.mod(TWO_128),
            unsigned(Int128Math.addLow(ll, rl), Int128Math.addHigh(ll, lh, rl, rh)),
            pair);
        assertEquals(!inSigned(sum), Int128Math.addOverflows(ll, lh, rl, rh), pair);
        BigInteger difference = left.subtract(right);
        assertEquals(
            difference.mod(TWO_128),
            unsigned(Int128Math.subtractLow(ll, rl), Int128Math.subtractHigh(ll, lh, rl, rh)),
            pair);
        assertEquals(!inSigned(difference), Int128Math.subtractOverflows(ll, lh, rl, rh), pair);
        BigInteger product = left.multiply(right);
        assertEquals(
            product.mod(TWO_128),
            unsigned(Int128Math.multiplyLow(ll, rl), Int128Math.multiplyHigh(ll, lh, rl, rh)),
            pair);
        assertEquals(!inSigned(product), Int128Math.multiplyOverflows(ll, lh, rl, rh), pair);
        if (right.signum() != 0) {
          BigInteger quotient = left.divide(right);
          BigInteger remainder = left.remainder(right);
          assertEquals(
              quotient.mod(TWO_128),
              unsigned(Int128Math.divideLow(ll, lh, rl, rh), Int128Math.divideHigh(ll, lh, rl, rh)),
              pair);
          assertEquals(
              remainder,
              signed(
                  Int128Math.remainderLow(ll, lh, rl, rh),
                  Int128Math.remainderHigh(ll, lh, rl, rh)),
              pair);
        }
      }
    }
  }

  @Test
  void unsignedWordsAgreeWithTheReference() {
    List<BigInteger> values = new ArrayList<>();
    for (BigInteger value : samples()) {
      values.add(value.mod(TWO_128));
    }
    for (BigInteger left : values) {
      long ll = low(left);
      long lh = high(left);
      assertEquals(left.toString(), Int128Math.toUnsignedString(ll, lh));
      for (BigInteger right : values) {
        long rl = low(right);
        long rh = high(right);
        String pair = left + " " + right;
        assertEquals(
            Integer.signum(left.compareTo(right)),
            Integer.signum(Int128Math.compareUnsigned(ll, lh, rl, rh)),
            pair);
        assertEquals(
            !inUnsigned(left.add(right)), Int128Math.unsignedAddOverflows(ll, lh, rl, rh), pair);
        assertEquals(
            !inUnsigned(left.subtract(right)),
            Int128Math.unsignedSubtractOverflows(ll, lh, rl, rh),
            pair);
        assertEquals(
            !inUnsigned(left.multiply(right)),
            Int128Math.unsignedMultiplyOverflows(ll, lh, rl, rh),
            pair);
        if (right.signum() != 0) {
          BigInteger[] division = left.divideAndRemainder(right);
          assertEquals(
              division[0],
              unsigned(
                  Int128Math.divideUnsignedLow(ll, lh, rl, rh),
                  Int128Math.divideUnsignedHigh(lh, rl, rh)),
              pair);
          assertEquals(
              division[1],
              unsigned(
                  Int128Math.remainderUnsignedLow(ll, lh, rl, rh),
                  Int128Math.remainderUnsignedHigh(ll, lh, rl, rh)),
              pair);
        }
      }
    }
  }

  /**
   * {@code compareScaled} against BigInteger over signed and unsigned operands of the boundary
   * samples, unscaled and with either side scaled by every power of ten up to 10^38.
   */
  @Test
  void scaledComparisonsAgreeWithTheReference() {
    List<BigInteger> values = new ArrayList<>();
    for (BigInteger value : samples().subList(0, 80)) {
      if (inSigned(value)) {
        values.add(value);
      }
    }
    values.add(BigInteger.TEN.pow(38).subtract(BigInteger.ONE).negate());
    values.add(TWO_128.subtract(BigInteger.ONE));
    values.add(BigInteger.ONE.shiftLeft(127));
    int[] exponents = {0, 1, 2, 18, 19, 20, 37, 38};
    for (BigInteger left : values) {
      for (BigInteger right : values) {
        for (boolean leftSigned : new boolean[] {true, false}) {
          for (boolean rightSigned : new boolean[] {true, false}) {
            BigInteger l = leftSigned ? toSigned(left) : left.mod(TWO_128);
            BigInteger r = rightSigned ? toSigned(right) : right.mod(TWO_128);
            for (int exponent : exponents) {
              BigInteger factor = BigInteger.TEN.pow(exponent);
              long fl = low(factor);
              long fh = high(factor);
              String pair = l + " " + r + " 10^" + exponent;
              assertEquals(
                  Integer.signum(l.multiply(factor).compareTo(r)),
                  Integer.signum(
                      Int128Math.compareScaled(
                          low(l), high(l), leftSigned, fl, fh, low(r), high(r), rightSigned, 1, 0)),
                  "left scaled " + pair);
              assertEquals(
                  Integer.signum(l.compareTo(r.multiply(factor))),
                  Integer.signum(
                      Int128Math.compareScaled(
                          low(l), high(l), leftSigned, 1, 0, low(r), high(r), rightSigned, fl, fh)),
                  "right scaled " + pair);
            }
          }
        }
      }
    }
  }

  private static BigInteger toSigned(BigInteger value) {
    BigInteger unsigned = value.mod(TWO_128);
    return unsigned.compareTo(INT128_MAX) > 0 ? unsigned.subtract(TWO_128) : unsigned;
  }

  @Test
  void divisionCoversEveryDivisorWidth() {
    SplittableRandom random = new SplittableRandom(7);
    for (int i = 0; i < 20_000; i++) {
      BigInteger dividend = new BigInteger(128, new java.util.Random(random.nextLong()));
      int divisorBits = 1 + random.nextInt(128);
      BigInteger divisor = new BigInteger(divisorBits, new java.util.Random(random.nextLong()));
      if (divisor.signum() == 0) {
        continue;
      }
      long nl = low(dividend);
      long nh = high(dividend);
      long dl = low(divisor);
      long dh = high(divisor);
      BigInteger[] division = dividend.divideAndRemainder(divisor);
      String pair = dividend + " / " + divisor;
      assertEquals(
          division[0],
          unsigned(
              Int128Math.divideUnsignedLow(nl, nh, dl, dh),
              Int128Math.divideUnsignedHigh(nh, dl, dh)),
          pair);
      assertEquals(
          division[1],
          unsigned(
              Int128Math.remainderUnsignedLow(nl, nh, dl, dh),
              Int128Math.remainderUnsignedHigh(nl, nh, dl, dh)),
          pair);
    }
  }

  @Test
  void powersOfTenAndDecimalText() {
    for (int exponent = 0; exponent <= Int128Math.MAX_POWER_OF_TEN; exponent++) {
      assertEquals(
          BigInteger.TEN.pow(exponent),
          unsigned(Int128Math.pow10Low(exponent), Int128Math.pow10High(exponent)));
    }
    BigInteger largest = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    assertEquals(
        "9999999999999999999999999999.9999999999",
        Int128Math.toDecimalString(low(largest), high(largest), 10));
    assertEquals("-0.005", Int128Math.toDecimalString(-5, -1, 3));
    assertEquals("0.05", Int128Math.toDecimalString(5, 0, 2));
    assertEquals("-1.10", Int128Math.toDecimalString(-110, -1, 2));
    assertEquals("12", Int128Math.toDecimalString(12, 0, 0));
    assertEquals(
        "-1.0000000000000000000000000000000000000",
        Int128Math.toDecimalString(
            low(BigInteger.TEN.pow(37).negate()), high(BigInteger.TEN.pow(37).negate()), 37));
  }

  @Test
  void doubleConversionsFollowNativeAndTruncate() {
    // Native converts high · 2^64 + low with each step rounded.
    for (BigInteger value : samples()) {
      if (!inSigned(value)) {
        continue;
      }
      long low = low(value);
      long high = high(value);
      double expected =
          high == -1
              ? -new BigDecimal(MASK_64.subtract(new BigInteger(Long.toUnsignedString(low))))
                      .doubleValue()
                  - 1
              : (double) high * 0x1p64 + new BigDecimal(Long.toUnsignedString(low)).doubleValue();
      assertEquals(expected, Int128Math.toDouble(low, high), value.toString());
      BigInteger unsigned = value.mod(TWO_128);
      assertEquals(
          new BigDecimal(unsigned.shiftRight(64)).doubleValue() * 0x1p64
              + new BigDecimal(unsigned.and(MASK_64)).doubleValue(),
          Int128Math.unsignedToDouble(low(unsigned), high(unsigned)),
          unsigned.toString());
    }
    double[] doubles = {
      0.0,
      -0.0,
      0.5,
      -0.5,
      1.5,
      -2.75,
      0x1p63,
      -0x1p63,
      0x1p64,
      0x1p64 + 0x1p12,
      -0x1p100 - 0x1p48,
      1e38,
      -1e38,
      0x1p127 - 0x1p74,
      -0x1p127,
      9.5e18,
      123456789.987
    };
    for (double value : doubles) {
      BigInteger truncated = new BigDecimal(value).toBigInteger();
      assertEquals(
          truncated.mod(TWO_128),
          unsigned(Int128Math.fromDoubleLow(value), Int128Math.fromDoubleHigh(value)),
          Double.toString(value));
      if (value >= 0) {
        assertEquals(
            truncated,
            unsigned(
                Int128Math.fromUnsignedDoubleLow(value), Int128Math.fromUnsignedDoubleHigh(value)),
            Double.toString(value));
      }
    }
    double top = 0x1p128 - 0x1p75;
    assertEquals(
        new BigDecimal(top).toBigInteger(),
        unsigned(Int128Math.fromUnsignedDoubleLow(top), Int128Math.fromUnsignedDoubleHigh(top)));
  }

  @Test
  void magnitudeBoundsAndExponents() {
    BigInteger bound = BigInteger.TEN.pow(38);
    for (BigInteger value : samples()) {
      if (inSigned(value)) {
        assertEquals(
            value.abs().compareTo(bound) < 0,
            Int128Math.magnitudeBelow(low(value), high(value), low(bound), high(bound)),
            value.toString());
      }
    }
    for (int exponent = 0; exponent <= Int128Math.MAX_POWER_OF_TEN; exponent++) {
      assertEquals(
          exponent,
          Int128Math.powerOfTenExponent(
              Int128Math.pow10Low(exponent), Int128Math.pow10High(exponent)));
    }
    assertEquals(-1, Int128Math.powerOfTenExponent(7, 0));
  }

  @Tag("allocation")
  @Test
  void steadyStateCallsAllocateNothing() {
    long[] words = {-1, 5, 123_456_789_123L, 0x7fff_ffff_ffff_ffffL, 99, -42, 3, 1L << 40};
    AllocationBudget.assertAtMost(
        "Int128Math arithmetic",
        0,
        () -> {
          long total = 0;
          for (int i = 0; i + 3 < words.length; i++) {
            long ll = words[i];
            long lh = words[i + 1];
            long rl = words[i + 2] | 1;
            long rh = words[i + 3];
            total += Int128Math.addHigh(ll, lh, rl, rh) + Int128Math.subtractHigh(ll, lh, rl, rh);
            total += Int128Math.multiplyHigh(ll, lh, rl, rh);
            total += Int128Math.multiplyOverflows(ll, lh, rl, rh) ? 1 : 0;
            total += Int128Math.divideLow(ll, lh, rl, rh) + Int128Math.divideHigh(ll, lh, rl, rh);
            total += Int128Math.remainderLow(ll, lh, rl, 0) + Int128Math.compare(ll, lh, rl, rh);
            total += Int128Math.compareScaled(ll, lh, true, 1, 0, rl, rh, false, rl, 0);
          }
          sink += total;
        });
  }
}
