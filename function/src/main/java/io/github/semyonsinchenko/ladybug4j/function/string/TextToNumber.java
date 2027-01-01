package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DecimalText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

/**
 * Native {@code CastString} of a {@code STRING} to a number or {@code BOOL} ({@code
 * cast_string_non_nested_functions.h/.cpp} at {@code v0.22.1}) over a checked byte range. Leading
 * and trailing C whitespace (space, {@code \t}, {@code \n}, {@code \v}, {@code \f}, {@code \r}) is
 * ignored; failure messages quote the untrimmed text. Parsing allocates nothing, except the
 * floating fallback described at {@link #toDouble}.
 *
 * <p>Integers: {@code -?[0-9]+}, leading zeros allowed, checked digit by digit against the target's
 * range; an unsigned target accepts {@code -} only before zeros. Floating: native's {@code
 * fast_float} grammar without a leading {@code +} or a leading zero before a digit, and the
 * case-insensitive {@code inf}, {@code infinity} and {@code nan}, correctly rounded straight to the
 * target width; out of range gives an infinity or zero, never an error. Decimal: {@code
 * -?digits[.digits]} with at least one digit, extra fraction digits rounded half away from zero,
 * failing at {@code 10^p}. {@code BOOL}: {@code true}, {@code t}, {@code 1}, {@code false}, {@code
 * f}, {@code 0}, case-insensitive. The decimal grammar and the leading-zero check after a sign are
 * stricter than native's; {@code upstream-defects.md} records native's.
 */
public final class TextToNumber {

  private TextToNumber() {}

  // Integers up to 64 bits.

  /**
   * The signed integer in {@code [min, max]}; fails the sink on text outside the grammar or range.
   */
  public static long toSigned(
      MemorySegment data, long offset, int length, long min, long max, ErrorSink errors) {
    long start = trimStart(data, offset, length);
    long end = trimEnd(data, start, offset + length);
    boolean negative = start < end && byteAt(data, start) == '-';
    if (negative) {
      start++;
    }
    if (start == end) {
      errors.fail();
      return 0;
    }
    // Accumulate the negated magnitude, so the minimum's magnitude fits.
    long limit = negative ? min : -max;
    long accumulated = 0;
    for (long i = start; i < end; i++) {
      int digit = byteAt(data, i) - '0';
      if (digit < 0 || digit > 9 || accumulated < limit / 10) {
        errors.fail();
        return 0;
      }
      // accumulated >= limit / 10, so the product does not overflow, nor limit + digit.
      long scaled = accumulated * 10;
      if (scaled < limit + digit) {
        errors.fail();
        return 0;
      }
      accumulated = scaled - digit;
    }
    return negative ? accumulated : -accumulated;
  }

  /**
   * The unsigned integer at most {@code max}, both read as unsigned; fails the sink on text outside
   * the grammar or range.
   */
  public static long toUnsigned(
      MemorySegment data, long offset, int length, long max, ErrorSink errors) {
    long start = trimStart(data, offset, length);
    long end = trimEnd(data, start, offset + length);
    boolean negative = start < end && byteAt(data, start) == '-';
    if (negative) {
      start++;
    }
    if (start == end) {
      errors.fail();
      return 0;
    }
    long quotientLimit = Long.divideUnsigned(max, 10);
    long accumulated = 0;
    for (long i = start; i < end; i++) {
      int digit = byteAt(data, i) - '0';
      if (digit < 0 || digit > 9 || (negative && digit != 0)) {
        errors.fail();
        return 0;
      }
      if (Long.compareUnsigned(accumulated, quotientLimit) > 0) {
        errors.fail();
        return 0;
      }
      long scaled = accumulated * 10;
      if (Long.compareUnsigned(scaled, max - digit) > 0) {
        errors.fail();
        return 0;
      }
      accumulated = scaled + digit;
    }
    return accumulated;
  }

  // 128-bit integers: each word is a separate definition, so each parses the text.

  /** The low word of the {@code INT128} ({@code signed}) or {@code UINT128} value. */
  public static long to128Low(MemorySegment data, long offset, int length, boolean signed) {
    return parse128(data, offset, length, signed, false, null);
  }

  /** The high word of the value; fails the sink on text outside the grammar or range. */
  public static long to128High(
      MemorySegment data, long offset, int length, boolean signed, ErrorSink errors) {
    return parse128(data, offset, length, signed, true, errors);
  }

  private static long parse128(
      MemorySegment data, long offset, int length, boolean signed, boolean high, ErrorSink errors) {
    long start = trimStart(data, offset, length);
    long end = trimEnd(data, start, offset + length);
    boolean negative = start < end && byteAt(data, start) == '-';
    if (negative) {
      start++;
    }
    if (start == end) {
      return fail128(errors);
    }
    long low = 0;
    long top = 0;
    for (long i = start; i < end; i++) {
      int digit = byteAt(data, i) - '0';
      if (digit < 0 || digit > 9 || (negative && !signed && digit != 0)) {
        return fail128(errors);
      }
      // magnitude · 10 overflows 128 bits once the high word passes (2^64 - 1) / 10.
      if (Long.compareUnsigned(top, 0x1999_9999_9999_9999L) > 0) {
        return fail128(errors);
      }
      long carry = Math.unsignedMultiplyHigh(low, 10);
      long nextTop = top * 10 + carry;
      if (Long.compareUnsigned(nextTop, top * 10) < 0) {
        return fail128(errors);
      }
      long nextLow = low * 10 + digit;
      if (Long.compareUnsigned(nextLow, low * 10) < 0) {
        nextTop++;
        if (nextTop == 0) {
          return fail128(errors);
        }
      }
      low = nextLow;
      top = nextTop;
      // A signed magnitude is at most 2^127, and 2^127 only when negative.
      if (signed && top < 0 && (top != Long.MIN_VALUE || low != 0 || !negative)) {
        return fail128(errors);
      }
    }
    if (negative && signed) {
      long negatedLow = -low;
      long negatedTop = ~top + (low == 0 ? 1 : 0);
      return high ? negatedTop : negatedLow;
    }
    return high ? top : low;
  }

  private static long fail128(ErrorSink errors) {
    if (errors != null) {
      errors.fail();
    }
    return 0;
  }

  /**
   * Native's failure of an integer cast: {@code Cast failed. Could not convert "<text>" to <type>.}
   */
  public static FunctionValueException integerFailure(
      MemorySegment data, long offset, int length, String type) {
    return FunctionValueException.conversion(
        "Cast failed. Could not convert \"" + text(data, offset, length) + "\" to " + type + ".");
  }

  // BOOL.

  /** The truth value; fails the sink on any other text. */
  public static boolean toBool(MemorySegment data, long offset, int length, ErrorSink errors) {
    long start = trimStart(data, offset, length);
    long end = trimEnd(data, start, offset + length);
    int size = (int) (end - start);
    if (size == 1) {
      int c = byteAt(data, start);
      if (c == '1' || (c | 0x20) == 't') {
        return true;
      }
      if (c == '0' || (c | 0x20) == 'f') {
        return false;
      }
    } else if (size == 4 && matchesLower(data, start, "true")) {
      return true;
    } else if (size == 5 && matchesLower(data, start, "false")) {
      return false;
    }
    errors.fail();
    return false;
  }

  /** Native's failure of a cast to {@code BOOL}: {@code Value <text> is not a valid boolean}. */
  public static FunctionValueException boolFailure(MemorySegment data, long offset, int length) {
    return FunctionValueException.conversion(
        "Value " + text(data, offset, length) + " is not a valid boolean");
  }

  // Decimals: the scaled integer value·10^s, s the number of trailing zeros of factor = 10^s.

  /**
   * The scaled value of a decimal at most 18 digits wide, below {@code bound = 10^p} in magnitude;
   * fails the sink otherwise.
   */
  public static long toDecimal64(
      MemorySegment data, long offset, int length, long factor, long bound, ErrorSink errors) {
    int scale = Long.numberOfTrailingZeros(factor);
    long start = trimStart(data, offset, length);
    long end = trimEnd(data, start, offset + length);
    boolean negative = start < end && byteAt(data, start) == '-';
    if (negative) {
      start++;
    }
    long magnitude = 0;
    int digits = 0;
    int fractionDigits = -1;
    boolean dropped = false;
    boolean roundUp = false;
    for (long i = start; i < end; i++) {
      int c = byteAt(data, i);
      if (c == '.' && fractionDigits < 0) {
        fractionDigits = 0;
        continue;
      }
      int digit = c - '0';
      if (digit < 0 || digit > 9) {
        errors.fail();
        return 0;
      }
      digits++;
      if (fractionDigits == scale) {
        // The first dropped digit rounds half away from zero; later ones are only checked.
        if (!dropped) {
          roundUp = digit >= 5;
          dropped = true;
        }
        continue;
      }
      if (fractionDigits >= 0) {
        fractionDigits++;
      }
      // bound = 10^p, so magnitude · 10 + digit reaches it exactly when magnitude reaches 10^(p-1);
      // comparing first keeps the product below 2^63.
      if (magnitude >= bound / 10) {
        errors.fail();
        return 0;
      }
      magnitude = magnitude * 10 + digit;
    }
    if (digits == 0) {
      errors.fail();
      return 0;
    }
    for (int i = Math.max(fractionDigits, 0); i < scale; i++) {
      if (magnitude >= bound / 10) {
        errors.fail();
        return 0;
      }
      magnitude *= 10;
    }
    if (roundUp && ++magnitude >= bound) {
      errors.fail();
      return 0;
    }
    return negative ? -magnitude : magnitude;
  }

  /** The low word of the scaled value of a decimal 19 to 38 digits wide. */
  public static long toDecimal128Low(
      MemorySegment data,
      long offset,
      int length,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh) {
    return decimal128(
        data, offset, length, factorLow, factorHigh, boundLow, boundHigh, false, null);
  }

  /** The high word of the scaled value; fails the sink on text outside the grammar or range. */
  public static long toDecimal128High(
      MemorySegment data,
      long offset,
      int length,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    return decimal128(
        data, offset, length, factorLow, factorHigh, boundLow, boundHigh, true, errors);
  }

  private static long decimal128(
      MemorySegment data,
      long offset,
      int length,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      boolean high,
      ErrorSink errors) {
    int scale =
        factorLow != 0
            ? Long.numberOfTrailingZeros(factorLow)
            : 64 + Long.numberOfTrailingZeros(factorHigh);
    long start = trimStart(data, offset, length);
    long end = trimEnd(data, start, offset + length);
    boolean negative = start < end && byteAt(data, start) == '-';
    if (negative) {
      start++;
    }
    long low = 0;
    long top = 0;
    int digits = 0;
    int fractionDigits = -1;
    boolean dropped = false;
    boolean roundUp = false;
    for (long i = start; i < end; i++) {
      int c = byteAt(data, i);
      if (c == '.' && fractionDigits < 0) {
        fractionDigits = 0;
        continue;
      }
      int digit = c - '0';
      if (digit < 0 || digit > 9) {
        return fail128(errors);
      }
      digits++;
      if (fractionDigits == scale) {
        if (!dropped) {
          roundUp = digit >= 5;
          dropped = true;
        }
        continue;
      }
      if (fractionDigits >= 0) {
        fractionDigits++;
      }
      // magnitude · 10 would pass 2^128, and so the bound, once the high word passes this.
      if (Long.compareUnsigned(top, 0x1999_9999_9999_9999L) > 0) {
        return fail128(errors);
      }
      long carry = Math.unsignedMultiplyHigh(low, 10);
      long nextLow = low * 10 + digit;
      top = top * 10 + carry + (Long.compareUnsigned(nextLow, low * 10) < 0 ? 1 : 0);
      low = nextLow;
      if (!below(low, top, boundLow, boundHigh)) {
        return fail128(errors);
      }
    }
    if (digits == 0) {
      return fail128(errors);
    }
    for (int i = Math.max(fractionDigits, 0); i < scale; i++) {
      if (Long.compareUnsigned(top, 0x1999_9999_9999_9999L) > 0) {
        return fail128(errors);
      }
      long carry = Math.unsignedMultiplyHigh(low, 10);
      top = top * 10 + carry;
      low *= 10;
      if (!below(low, top, boundLow, boundHigh)) {
        return fail128(errors);
      }
    }
    if (roundUp) {
      low++;
      if (low == 0) {
        top++;
      }
      if (!below(low, top, boundLow, boundHigh)) {
        return fail128(errors);
      }
    }
    if (negative) {
      long negatedLow = -low;
      long negatedTop = ~top + (low == 0 ? 1 : 0);
      return high ? negatedTop : negatedLow;
    }
    return high ? top : low;
  }

  private static boolean below(long low, long top, long boundLow, long boundHigh) {
    return top != boundHigh
        ? Long.compareUnsigned(top, boundHigh) < 0
        : Long.compareUnsigned(low, boundLow) < 0;
  }

  /**
   * Native's failure of a cast to a decimal: {@code Cast failed. <text> is not in DECIMAL(p, s)
   * range.}
   */
  public static FunctionValueException decimalFailure(
      MemorySegment data,
      long offset,
      int length,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh) {
    return FunctionValueException.conversion(
        "Cast failed. "
            + text(data, offset, length)
            + " is not in "
            + DecimalText.typeName(boundLow, boundHigh, factorLow, factorHigh)
            + " range.");
  }

  // Floating.

  /**
   * The correctly rounded {@code DOUBLE}; fails the sink on text outside the grammar. Up to 19
   * significant digits the Eisel-Lemire algorithm decides without allocating; a longer mantissa is
   * decided from its first 19 digits and their successor when both round alike, and otherwise, as
   * for no realistic input, by {@link Double#parseDouble} over the text.
   */
  public static double toDouble(MemorySegment data, long offset, int length, ErrorSink errors) {
    long bits = parseFloating(data, offset, length, DOUBLE);
    if (bits == INVALID) {
      errors.fail();
      return 0;
    }
    return Double.longBitsToDouble(bits);
  }

  /** The correctly rounded {@code FLOAT}, as {@link #toDouble} parses. */
  public static float toFloat(MemorySegment data, long offset, int length, ErrorSink errors) {
    long bits = parseFloating(data, offset, length, FLOAT);
    if (bits == INVALID) {
      errors.fail();
      return 0;
    }
    return Float.intBitsToFloat((int) bits);
  }

  /**
   * Native's failure of a floating cast: {@code Cast failed. <text> is not in <type> range.}, the
   * text unquoted.
   */
  public static FunctionValueException floatingFailure(
      MemorySegment data, long offset, int length, String type) {
    return FunctionValueException.conversion(
        "Cast failed. " + text(data, offset, length) + " is not in " + type + " range.");
  }

  /**
   * The bit pattern no parse returns: a signaling NaN, where a parsed NaN is always quiet without
   * payload, and outside the 32 bits of a {@code FLOAT}.
   */
  private static final long INVALID = 0x7FF0_0000_0000_0001L;

  /** The parameters of one IEEE 754 binary format. */
  private record Format(
      int mantissaBits,
      int minimumExponent,
      int infinitePower,
      int smallestPowerOfTen,
      int largestPowerOfTen,
      int minimumRoundToEven,
      int maximumRoundToEven) {}

  private static final Format DOUBLE = new Format(52, -1023, 0x7FF, -342, 308, -4, 23);
  private static final Format FLOAT = new Format(23, -127, 0xFF, -64, 38, -17, 10);

  private static final int MAX_DIGITS = 19;

  private static long parseFloating(MemorySegment data, long offset, int length, Format format) {
    long start = trimStart(data, offset, length);
    long end = trimEnd(data, start, offset + length);
    boolean negative = start < end && byteAt(data, start) == '-';
    long i = negative ? start + 1 : start;
    if (i == end) {
      return INVALID;
    }
    int first = byteAt(data, i);
    if (first != '.' && (first < '0' || first > '9')) {
      return special(data, i, end, negative, format);
    }
    // Native rejects a leading zero followed by a digit (checked here after the sign as well).
    if (first == '0' && i + 1 < end && isDigit(byteAt(data, i + 1))) {
      return INVALID;
    }
    long mantissa = 0;
    int significant = 0;
    int exponent = 0;
    boolean truncated = false;
    boolean anyDigit = false;
    boolean afterPoint = false;
    for (; i < end; i++) {
      int c = byteAt(data, i);
      if (c == '.') {
        if (afterPoint) {
          return INVALID;
        }
        afterPoint = true;
        continue;
      }
      if (!isDigit(c)) {
        break;
      }
      anyDigit = true;
      int digit = c - '0';
      if (significant == 0 && digit == 0) {
        if (afterPoint) {
          exponent--;
        }
        continue;
      }
      if (significant < MAX_DIGITS) {
        mantissa = mantissa * 10 + digit;
        significant++;
        if (afterPoint) {
          exponent--;
        }
      } else {
        truncated |= digit != 0;
        if (!afterPoint) {
          exponent++;
        }
      }
    }
    if (!anyDigit) {
      return INVALID;
    }
    if (i < end) {
      int c = byteAt(data, i) | 0x20;
      if (c != 'e') {
        return INVALID;
      }
      i++;
      boolean negativeExponent = false;
      if (i < end && (byteAt(data, i) == '-' || byteAt(data, i) == '+')) {
        negativeExponent = byteAt(data, i) == '-';
        i++;
      }
      if (i == end) {
        return INVALID;
      }
      int written = 0;
      for (; i < end; i++) {
        int digit = byteAt(data, i) - '0';
        if (digit < 0 || digit > 9) {
          return INVALID;
        }
        // Past 2^16 every result is zero or infinite already.
        if (written < 0x10000) {
          written = written * 10 + digit;
        }
      }
      exponent += negativeExponent ? -written : written;
    }
    long sign = negative ? 1L << (format.mantissaBits() + bitsOfExponent(format)) : 0;
    if (mantissa == 0) {
      return sign;
    }
    long bits = eiselLemire(mantissa, exponent, format);
    if (truncated && bits != eiselLemire(mantissa + 1, exponent, format)) {
      return fallback(data, start, end, format);
    }
    return bits | sign;
  }

  private static int bitsOfExponent(Format format) {
    return format == DOUBLE ? 11 : 8;
  }

  /** {@code inf}, {@code infinity}, {@code nan} or {@code nan(<alphanumerics or _>)}. */
  private static long special(
      MemorySegment data, long i, long end, boolean negative, Format format) {
    long sign = negative ? 1L << (format.mantissaBits() + bitsOfExponent(format)) : 0;
    long exponentMask = (long) format.infinitePower() << format.mantissaBits();
    long size = end - i;
    if ((size == 3 && matchesLower(data, i, "inf"))
        || (size == 8 && matchesLower(data, i, "infinity"))) {
      return sign | exponentMask;
    }
    if (size >= 3 && matchesLower(data, i, "nan")) {
      long quietNan = exponentMask | (1L << (format.mantissaBits() - 1));
      if (size == 3) {
        return sign | quietNan;
      }
      if (byteAt(data, i + 3) != '(' || byteAt(data, end - 1) != ')') {
        return INVALID;
      }
      for (long j = i + 4; j < end - 1; j++) {
        int c = byteAt(data, j);
        boolean word = isDigit(c) || (c | 0x20) >= 'a' && (c | 0x20) <= 'z' || c == '_';
        if (!word) {
          return INVALID;
        }
      }
      return sign | quietNan;
    }
    return INVALID;
  }

  /**
   * The rare text whose first 19 significant digits do not decide the value: the JDK parser over
   * the already validated ASCII text (allocates).
   */
  private static long fallback(MemorySegment data, long start, long end, Format format) {
    String text =
        new String(
            data.asSlice(start, end - start).toArray(ValueLayout.JAVA_BYTE),
            StandardCharsets.US_ASCII);
    return format == DOUBLE
        ? Double.doubleToRawLongBits(Double.parseDouble(text))
        : Float.floatToRawIntBits(Float.parseFloat(text)) & 0xFFFF_FFFFL;
  }

  /**
   * Eisel-Lemire ({@code fast_float}'s {@code compute_float}): the bits of the nearest value of the
   * format to {@code w·10^q}, {@code w} non-zero, ties to even. The 128-bit truncated power of five
   * is always sufficient for {@code w < 2^64} (Mushtak and Lemire).
   */
  private static long eiselLemire(long w, int q, Format format) {
    if (q < format.smallestPowerOfTen()) {
      return 0;
    }
    if (q > format.largestPowerOfTen()) {
      return (long) format.infinitePower() << format.mantissaBits();
    }
    int leadingZeros = Long.numberOfLeadingZeros(w);
    long shifted = w << leadingZeros;
    int index = q - SMALLEST_POWER;
    long powerHigh = POWERS_OF_FIVE[2 * index];
    long powerLow = POWERS_OF_FIVE[2 * index + 1];
    long firstHigh = Math.unsignedMultiplyHigh(shifted, powerHigh);
    long firstLow = shifted * powerHigh;
    long precisionMask = -1L >>> (format.mantissaBits() + 3);
    if ((firstHigh & precisionMask) == precisionMask) {
      long secondHigh = Math.unsignedMultiplyHigh(shifted, powerLow);
      long sum = firstLow + secondHigh;
      if (Long.compareUnsigned(sum, firstLow) < 0) {
        firstHigh++;
      }
      firstLow = sum;
    }
    int upperBit = (int) (firstHigh >>> 63);
    int shift = upperBit + 64 - format.mantissaBits() - 3;
    long mantissa = firstHigh >>> shift;
    int power2 = power(q) + upperBit - leadingZeros - format.minimumExponent();
    if (power2 <= 0) {
      if (-power2 + 1 >= 64) {
        return 0;
      }
      mantissa >>>= -power2 + 1;
      mantissa += mantissa & 1;
      mantissa >>>= 1;
      power2 = mantissa < (1L << format.mantissaBits()) ? 0 : 1;
      return ((long) power2 << format.mantissaBits())
          | (mantissa & ((1L << format.mantissaBits()) - 1));
    }
    if (Long.compareUnsigned(firstLow, 1) <= 0
        && q >= format.minimumRoundToEven()
        && q <= format.maximumRoundToEven()
        && (mantissa & 3) == 1
        && (mantissa << shift) == firstHigh) {
      mantissa &= ~1L;
    }
    mantissa += mantissa & 1;
    mantissa >>>= 1;
    if (mantissa >= (2L << format.mantissaBits())) {
      mantissa = 1L << format.mantissaBits();
      power2++;
    }
    mantissa &= ~(1L << format.mantissaBits());
    if (power2 >= format.infinitePower()) {
      return (long) format.infinitePower() << format.mantissaBits();
    }
    return ((long) power2 << format.mantissaBits()) | mantissa;
  }

  /** {@code ⌊log2(10^q)⌋ + 63}, as {@code fast_float}'s {@code power}. */
  private static int power(int q) {
    return (((152_170 + 65_536) * q) >> 16) + 63;
  }

  private static final int SMALLEST_POWER = -342;
  private static final int LARGEST_POWER = 308;

  /**
   * The 128-bit truncated, normalized powers of five {@code 5^q} for {@code q} in {@code [-342,
   * 308]}, high word then low word, as {@code fast_float}'s table generator computes them; computed
   * once.
   */
  private static final long[] POWERS_OF_FIVE = powersOfFive();

  private static long[] powersOfFive() {
    long[] table = new long[2 * (LARGEST_POWER - SMALLEST_POWER + 1)];
    BigInteger two128 = BigInteger.ONE.shiftLeft(128);
    BigInteger two127 = BigInteger.ONE.shiftLeft(127);
    for (int q = SMALLEST_POWER; q <= LARGEST_POWER; q++) {
      BigInteger value;
      if (q < 0) {
        BigInteger power5 = BigInteger.valueOf(5).pow(-q);
        int z = power5.subtract(BigInteger.ONE).bitLength();
        int b = q >= -27 ? z + 127 : 2 * z + 2 * 64;
        value = BigInteger.ONE.shiftLeft(b).divide(power5).add(BigInteger.ONE);
        while (value.compareTo(two128) >= 0) {
          value = value.shiftRight(1);
        }
      } else {
        value = BigInteger.valueOf(5).pow(q);
        while (value.compareTo(two127) < 0) {
          value = value.shiftLeft(1);
        }
        while (value.compareTo(two128) >= 0) {
          value = value.shiftRight(1);
        }
      }
      int index = 2 * (q - SMALLEST_POWER);
      table[index] = value.shiftRight(64).longValue();
      table[index + 1] = value.longValue();
    }
    return table;
  }

  // Shared helpers.

  private static long trimStart(MemorySegment data, long offset, int length) {
    long start = offset;
    long end = offset + length;
    while (start < end && isSpace(byteAt(data, start))) {
      start++;
    }
    return start;
  }

  private static long trimEnd(MemorySegment data, long start, long end) {
    while (end > start && isSpace(byteAt(data, end - 1))) {
      end--;
    }
    return end;
  }

  private static boolean isSpace(int c) {
    return c == ' ' || (c >= '\t' && c <= '\r');
  }

  private static boolean isDigit(int c) {
    return c >= '0' && c <= '9';
  }

  private static int byteAt(MemorySegment data, long index) {
    return data.get(ValueLayout.JAVA_BYTE, index);
  }

  /** Whether the bytes at {@code start} are {@code lower} in any ASCII case. */
  private static boolean matchesLower(MemorySegment data, long start, String lower) {
    for (int i = 0; i < lower.length(); i++) {
      if ((byteAt(data, start + i) | 0x20) != lower.charAt(i)) {
        return false;
      }
    }
    return true;
  }

  private static String text(MemorySegment data, long offset, int length) {
    return new String(
        data.asSlice(offset, length).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8);
  }
}
