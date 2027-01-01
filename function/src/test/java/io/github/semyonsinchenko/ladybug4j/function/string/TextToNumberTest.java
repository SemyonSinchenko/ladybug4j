package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingText;
import java.lang.foreign.MemorySegment;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The text-to-number parsers against native's verified examples and, seeded, against the JDK's
 * correctly rounded parsers and {@link BigInteger}/{@link BigDecimal}; the byte writers of {@code
 * %f}, 128-bit integers and decimals against {@link BigDecimal} and {@link BigInteger}. Every text
 * is parsed at offset 3 of a larger segment.
 */
class TextToNumberTest {

  private static final long INVALID = Long.MIN_VALUE + 12_345;

  @Test
  void integersFollowNativeGrammarAndRanges() {
    assertEquals(12, signed(" 12 ", Long.MIN_VALUE, Long.MAX_VALUE));
    assertEquals(5, signed("\t5\n", Integer.MIN_VALUE, Integer.MAX_VALUE));
    assertEquals(7, signed("007", Long.MIN_VALUE, Long.MAX_VALUE));
    assertEquals(0, signed("-000", Long.MIN_VALUE, Long.MAX_VALUE));
    assertEquals(Long.MIN_VALUE, signed("-9223372036854775808", Long.MIN_VALUE, Long.MAX_VALUE));
    assertEquals(Long.MAX_VALUE, signed("9223372036854775807", Long.MIN_VALUE, Long.MAX_VALUE));
    assertEquals(127, signed("127", Byte.MIN_VALUE, Byte.MAX_VALUE));
    assertEquals(-128, signed("-128", Byte.MIN_VALUE, Byte.MAX_VALUE));
    for (String bad :
        new String[] {
          "+1", "1_000", "0x10", "1e3", "1.0", "", "-", "   ", "1 2", "128", "-129", "١"
        }) {
      assertEquals(INVALID, signed(bad, Byte.MIN_VALUE, Byte.MAX_VALUE), bad);
    }
    assertEquals(INVALID, signed("9223372036854775808", Long.MIN_VALUE, Long.MAX_VALUE));
    assertEquals(INVALID, signed("-9223372036854775809", Long.MIN_VALUE, Long.MAX_VALUE));
    assertEquals(INVALID, signed("99999999999999999999", Long.MIN_VALUE, Long.MAX_VALUE));
    assertEquals(-1L, unsigned("18446744073709551615", -1L));
    assertEquals(INVALID, unsigned("18446744073709551616", -1L));
    assertEquals(0, unsigned("-0", 255));
    assertEquals(INVALID, unsigned("-1", 255));
    assertEquals(255, unsigned("255", 255));
    assertEquals(INVALID, unsigned("256", 255));
  }

  @Test
  void integersMatchTheJdkOnRandomValues() {
    Random random = new Random(396_1);
    for (int i = 0; i < 20_000; i++) {
      long value = random.nextLong() >> random.nextInt(64);
      String text = Long.toString(value);
      assertEquals(value, signed(text, Long.MIN_VALUE, Long.MAX_VALUE), text);
      boolean fitsInt = value == (int) value;
      assertEquals(
          fitsInt ? value : INVALID, signed(text, Integer.MIN_VALUE, Integer.MAX_VALUE), text);
      String unsignedText = Long.toUnsignedString(value);
      assertEquals(value, unsigned(unsignedText, -1L), unsignedText);
    }
  }

  @Test
  void wideIntegersMatchBigInteger() {
    Random random = new Random(396_2);
    BigInteger int128Max = BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
    BigInteger int128Min = BigInteger.ONE.shiftLeft(127).negate();
    BigInteger uint128Max = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE);
    BigInteger[] edges = {
      int128Max,
      int128Min,
      int128Max.add(BigInteger.ONE),
      int128Min.subtract(BigInteger.ONE),
      uint128Max,
      uint128Max.add(BigInteger.ONE),
      BigInteger.ZERO,
      BigInteger.TEN.pow(38),
      BigInteger.ONE.shiftLeft(64)
    };
    for (BigInteger edge : edges) {
      checkWide(edge, int128Min, int128Max, uint128Max);
    }
    for (int i = 0; i < 20_000; i++) {
      BigInteger value = new BigInteger(1 + random.nextInt(129), random);
      checkWide(random.nextBoolean() ? value.negate() : value, int128Min, int128Max, uint128Max);
    }
    assertEquals(BigInteger.ONE, wide("000000000000000000000000000000000000000000001", true));
    assertEquals(BigInteger.ZERO, wide("-0", false));
    assertEquals(null, wide("-1", false));
    assertEquals(null, wide("+1", true));
  }

  private static void checkWide(
      BigInteger value, BigInteger int128Min, BigInteger int128Max, BigInteger uint128Max) {
    String text = value.toString();
    boolean signedFits = value.compareTo(int128Min) >= 0 && value.compareTo(int128Max) <= 0;
    boolean unsignedFits = value.signum() >= 0 && value.compareTo(uint128Max) <= 0;
    assertEquals(signedFits ? value : null, wide(text, true), text);
    assertEquals(unsignedFits ? value : null, wide(text, false), text);
    if (signedFits) {
      assertEquals(
          text, Int128Math.toString(value.longValue(), value.shiftRight(64).longValue()), text);
    }
    if (unsignedFits) {
      assertEquals(
          text,
          Int128Math.toUnsignedString(value.longValue(), value.shiftRight(64).longValue()),
          text);
    }
  }

  @Test
  void boolsAcceptNativeWords() {
    for (String text : new String[] {"t", "T", "true", " TRUE ", "1", "tRuE"}) {
      assertEquals(Boolean.TRUE, bool(text), text);
    }
    for (String text : new String[] {"f", "F", "false", "\tFalse\n", "0"}) {
      assertEquals(Boolean.FALSE, bool(text), text);
    }
    for (String text : new String[] {"yes", "on", "2", "", " ", "tru", "\u0011", "\u0010"}) {
      assertEquals(null, bool(text), text);
    }
  }

  @Test
  void doublesAcceptNativeGrammar() {
    assertEquals(1.5, dbl("1.5"));
    assertEquals(0.5, dbl(".5"));
    assertEquals(5.0, dbl("5."));
    assertEquals(-0.5, dbl("-.5"));
    assertEquals(1000.0, dbl("1E+3"));
    assertEquals(0.001, dbl("1e-3"));
    assertEquals(Double.doubleToRawLongBits(-0.0), Double.doubleToRawLongBits(dbl("-0")));
    assertEquals(0.0, dbl("0e5"));
    assertEquals(Double.POSITIVE_INFINITY, dbl("inf"));
    assertEquals(Double.NEGATIVE_INFINITY, dbl("-Infinity"));
    assertTrue(Double.isNaN(dbl("NaN")));
    assertTrue(Double.isNaN(dbl("nan(1_a)")));
    assertTrue(Double.doubleToRawLongBits(dbl("-nan")) < 0);
    assertEquals(Double.POSITIVE_INFINITY, dbl("1e400"));
    assertEquals(0.0, dbl("1e-400"));
    assertEquals(Double.MIN_VALUE, dbl("4.9e-324"));
    assertEquals(1.0, dbl("1.00000000000000011102230246251565404236316680908203125"));
    assertEquals(
        1.0000000000000002, dbl("1.00000000000000011102230246251565404236316680908203126"));
    assertEquals(9007199254740992.0, dbl("9007199254740993"));
    for (String bad :
        new String[] {
          "+1.5",
          "+inf",
          "01.5",
          "-01.5",
          "00",
          "1e",
          "1e+",
          "0x1p3",
          "1_0",
          "1,5",
          "1.5f",
          "infin",
          "",
          "   ",
          ".",
          "-",
          "1.5.",
          "nan(",
          "nan(a-b)",
          "e5"
        }) {
      assertTrue(dblInvalid(bad), bad);
    }
  }

  @Test
  void floatsRoundStraightToFloat() {
    assertEquals(0.1f, flt("0.1"));
    assertEquals(Float.POSITIVE_INFINITY, flt("1e40"));
    assertEquals(Float.POSITIVE_INFINITY, flt("3.4028236e38"));
    assertEquals(Float.MIN_VALUE, flt("1.4e-45"));
  }

  @Test
  void floatingMatchesTheJdkOnRandomText() {
    floatingDifferential(396_3, 30_000);
  }

  @Tag("slow")
  @Test
  void floatingMatchesTheJdkOnManyRandomTexts() {
    floatingDifferential(396_4, 2_000_000);
  }

  private static void floatingDifferential(long seed, int count) {
    Random random = new Random(seed);
    for (int i = 0; i < count; i++) {
      String text = randomFloatingText(random);
      assertEquals(
          Double.doubleToRawLongBits(Double.parseDouble(text)),
          Double.doubleToRawLongBits(dbl(text)),
          text);
      assertEquals(
          Float.floatToRawIntBits(Float.parseFloat(text)),
          Float.floatToRawIntBits(flt(text)),
          text);
    }
  }

  /**
   * Digits around the binary halfway points and the format limits: the shortest text of a random
   * double or float, that text with digits appended, or random digit strings with an exponent.
   */
  private static String randomFloatingText(Random random) {
    switch (random.nextInt(4)) {
      case 0 -> {
        double value = Double.longBitsToDouble(random.nextLong() & Long.MAX_VALUE);
        if (!Double.isFinite(value)) {
          value = 1.0;
        }
        return Double.toString(value).replace("E", "e");
      }
      case 1 -> {
        // The exact midpoint between two adjacent doubles, possibly perturbed in the last digit.
        double value = Double.longBitsToDouble(random.nextLong() >>> 2);
        BigDecimal low = new BigDecimal(value);
        BigDecimal high = new BigDecimal(Math.nextUp(value));
        String mid = low.add(high).divide(BigDecimal.valueOf(2)).toPlainString();
        int tweak = random.nextInt(3);
        if (tweak == 1) {
          mid = mid + "1";
        } else if (tweak == 2 && mid.endsWith("5")) {
          mid = mid.substring(0, mid.length() - 1) + "4" + "9".repeat(random.nextInt(30));
        }
        return mid;
      }
      case 2 -> {
        float value = Float.intBitsToFloat(random.nextInt() & Integer.MAX_VALUE);
        if (!Float.isFinite(value)) {
          value = 1.0f;
        }
        BigDecimal low = new BigDecimal(value);
        BigDecimal high = new BigDecimal(Math.nextUp(value));
        return random.nextBoolean()
            ? low.add(high).divide(BigDecimal.valueOf(2)).toPlainString()
            : Float.toString(value).replace("E", "e");
      }
      default -> {
        StringBuilder text = new StringBuilder();
        int digits = 1 + random.nextInt(25);
        for (int d = 0; d < digits; d++) {
          text.append((char) ('0' + (d == 0 ? 1 + random.nextInt(9) : random.nextInt(10))));
        }
        if (random.nextBoolean()) {
          text.insert(random.nextInt(text.length() + 1), '.');
          if (text.charAt(0) == '.' && random.nextBoolean()) {
            text.insert(0, '0');
          }
        }
        text.append('e').append(random.nextInt(700) - 350);
        return text.toString();
      }
    }
  }

  @Test
  void decimalsRoundByTheFirstDroppedDigit() {
    long factor = 100;
    long bound = 100_000;
    assertEquals(123, dec("1.234", factor, bound));
    assertEquals(124, dec("1.235", factor, bound));
    assertEquals(123, dec("1.2349", factor, bound));
    assertEquals(-124, dec("-1.235", factor, bound));
    assertEquals(13, dec("12.5", 1, 100_000));
    assertEquals(-13, dec("-12.5", 1, 100_000));
    assertEquals(-1, dec("-0.005", factor, bound));
    assertEquals(314, dec(" 3.14 ", factor, bound));
    assertEquals(750, dec("007.5", factor, bound));
    assertEquals(50, dec(".5", factor, bound));
    assertEquals(500, dec("5.", factor, bound));
    assertEquals(0, dec("-0.004", factor, bound));
    assertEquals(INVALID, dec("999.995", factor, bound));
    assertEquals(100, dec("0.995", factor, 1_000));
    assertEquals(INVALID, dec("0.995", factor, 100));
    assertEquals(INVALID, dec("10", factor, 100));
    for (String bad : new String[] {"-", ".", "1.2.3", "1.234x", "1.23x", "+1", "1e2", "", " "}) {
      assertEquals(INVALID, dec(bad, factor, bound), bad);
    }
    assertEquals(
        new BigInteger("123456789012345679"),
        dec128("123456789012345678.5", BigInteger.ONE, BigInteger.TEN.pow(18)));
  }

  @Test
  void decimalsMatchBigDecimal() {
    Random random = new Random(396_5);
    for (int i = 0; i < 20_000; i++) {
      int precision = 1 + random.nextInt(38);
      int scale = random.nextInt(precision + 1);
      BigDecimal value =
          new BigDecimal(new BigInteger(1 + random.nextInt(130), random), random.nextInt(45) - 3);
      if (random.nextBoolean()) {
        value = value.negate();
      }
      String text = value.toPlainString();
      BigDecimal rounded = value.setScale(scale, RoundingMode.HALF_UP);
      BigInteger scaled = rounded.unscaledValue();
      boolean fits = scaled.abs().compareTo(BigInteger.TEN.pow(precision)) < 0;
      BigInteger factor = BigInteger.TEN.pow(scale);
      BigInteger bound = BigInteger.TEN.pow(precision);
      if (precision <= 18) {
        long parsed = dec(text, factor.longValueExact(), bound.longValueExact());
        assertEquals(fits ? scaled.longValueExact() : INVALID, parsed, text + " " + precision);
      }
      assertEquals(fits ? scaled : null, dec128(text, factor, bound), text + " " + precision);
      if (fits) {
        String written =
            Int128Math.toDecimalString(
                scaled.longValue(), scaled.shiftRight(64).longValue(), scale);
        assertEquals(
            rounded.signum() == 0 ? rounded.abs().toPlainString() : rounded.toPlainString(),
            written);
      }
    }
  }

  @Test
  void fixedTextMatchesBigDecimal() {
    fixedDifferential(396_6, 30_000);
    for (int exponent = -1074; exponent <= 1023; exponent++) {
      double power = Math.scalb(1.0, exponent);
      assertEquals(oracleFixed(power), FloatingText.fixed(power), "2^" + exponent);
      assertEquals(oracleFixed(-power), FloatingText.fixed(-power), "-2^" + exponent);
    }
    assertEquals("1.500000", FloatingText.fixed(1.5));
    assertEquals("0.100000", FloatingText.fixed(0.1));
    assertEquals("100000000000000000000.000000", FloatingText.fixed(1e20));
    assertEquals("0.000000", FloatingText.fixed(1e-7));
    assertEquals("-0.000000", FloatingText.fixed(-1e-7));
    assertEquals("-0.000000", FloatingText.fixed(-0.0));
    assertEquals("0.000000", FloatingText.fixed(0.0000005));
    assertEquals("0.000003", FloatingText.fixed(2.5e-6));
    assertEquals("0.000002", FloatingText.fixed(1.5e-6));
    assertEquals("1.000001", FloatingText.fixed(1.0000005));
    assertEquals("nan", FloatingText.fixed(Double.NaN));
    assertEquals("-inf", FloatingText.fixed(Double.NEGATIVE_INFINITY));
    assertEquals("1000000015047466219876688855040.000000", FloatingText.fixed(1e30f));
  }

  @Tag("slow")
  @Test
  void fixedTextMatchesBigDecimalOnManyValues() {
    fixedDifferential(396_7, 1_000_000);
  }

  private static void fixedDifferential(long seed, int count) {
    Random random = new Random(seed);
    for (int i = 0; i < count; i++) {
      double value = Double.longBitsToDouble(random.nextLong());
      if (!Double.isFinite(value)) {
        continue;
      }
      if (random.nextBoolean()) {
        // Values near the six-place rounding boundary.
        value = Math.scalb(value, -Math.getExponent(value) + random.nextInt(60) - 30);
      }
      assertEquals(oracleFixed(value), FloatingText.fixed(value), Double.toString(value));
    }
  }

  private static String oracleFixed(double value) {
    String digits =
        new BigDecimal(Math.abs(value)).setScale(6, RoundingMode.HALF_EVEN).toPlainString();
    return (Double.doubleToRawLongBits(value) < 0 ? "-" : "") + digits;
  }

  // Parsing at offset 3 of a larger segment.

  private static MemorySegment segment(String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    byte[] padded = new byte[bytes.length + 6];
    System.arraycopy(bytes, 0, padded, 3, bytes.length);
    padded[0] = '9';
    padded[bytes.length + 3] = '9';
    return MemorySegment.ofArray(padded);
  }

  private static int length(String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }

  private static long signed(String text, long min, long max) {
    ErrorSink errors = new ErrorSink();
    long value = TextToNumber.toSigned(segment(text), 3, length(text), min, max, errors);
    return errors.takeFailure() ? INVALID : value;
  }

  private static long unsigned(String text, long max) {
    ErrorSink errors = new ErrorSink();
    long value = TextToNumber.toUnsigned(segment(text), 3, length(text), max, errors);
    return errors.takeFailure() ? INVALID : value;
  }

  private static BigInteger wide(String text, boolean signed) {
    ErrorSink errors = new ErrorSink();
    MemorySegment data = segment(text);
    long low = TextToNumber.to128Low(data, 3, length(text), signed);
    long high = TextToNumber.to128High(data, 3, length(text), signed, errors);
    if (errors.takeFailure()) {
      return null;
    }
    BigInteger value =
        BigInteger.valueOf(high)
            .shiftLeft(64)
            .or(BigInteger.valueOf(low).and(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)));
    return signed || value.signum() >= 0 ? value : value.add(BigInteger.ONE.shiftLeft(128));
  }

  private static Boolean bool(String text) {
    ErrorSink errors = new ErrorSink();
    boolean value = TextToNumber.toBool(segment(text), 3, length(text), errors);
    return errors.takeFailure() ? null : value;
  }

  private static double dbl(String text) {
    ErrorSink errors = new ErrorSink();
    double value = TextToNumber.toDouble(segment(text), 3, length(text), errors);
    assertFalse(errors.takeFailure(), text);
    return value;
  }

  private static boolean dblInvalid(String text) {
    ErrorSink errors = new ErrorSink();
    TextToNumber.toDouble(segment(text), 3, length(text), errors);
    boolean doubleFails = errors.takeFailure();
    TextToNumber.toFloat(segment(text), 3, length(text), errors);
    return doubleFails && errors.takeFailure();
  }

  private static float flt(String text) {
    ErrorSink errors = new ErrorSink();
    float value = TextToNumber.toFloat(segment(text), 3, length(text), errors);
    assertFalse(errors.takeFailure(), text);
    return value;
  }

  private static long dec(String text, long factor, long bound) {
    ErrorSink errors = new ErrorSink();
    long value = TextToNumber.toDecimal64(segment(text), 3, length(text), factor, bound, errors);
    return errors.takeFailure() ? INVALID : value;
  }

  private static BigInteger dec128(String text, BigInteger factor, BigInteger bound) {
    ErrorSink errors = new ErrorSink();
    MemorySegment data = segment(text);
    long factorLow = factor.longValue();
    long factorHigh = factor.shiftRight(64).longValue();
    long boundLow = bound.longValue();
    long boundHigh = bound.shiftRight(64).longValue();
    long low =
        TextToNumber.toDecimal128Low(
            data, 3, length(text), factorLow, factorHigh, boundLow, boundHigh);
    long high =
        TextToNumber.toDecimal128High(
            data, 3, length(text), factorLow, factorHigh, boundLow, boundHigh, errors);
    if (errors.takeFailure()) {
      return null;
    }
    return BigInteger.valueOf(high)
        .shiftLeft(64)
        .or(BigInteger.valueOf(low).and(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)));
  }
}
