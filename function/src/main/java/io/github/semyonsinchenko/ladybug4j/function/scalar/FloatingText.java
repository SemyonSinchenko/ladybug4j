package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import java.nio.charset.StandardCharsets;

/**
 * Native's text of a floating value: C++ {@code std::to_string(double)}, that is {@code %f} (
 * {@code src/include/common/type_utils.h} at {@code v0.22.1}), used by value text, literal names,
 * and cast failure messages. A {@code FLOAT} is widened to {@code double} first, exactly, as native
 * promotes it.
 *
 * <p>The digits are the exact binary value rounded half-even to six places, the sign kept for
 * values that round to zero and for {@code -0.0}, and {@code inf}, {@code -inf}, {@code nan} or
 * {@code -nan} (sign bit set) for non-finite values. {@code String.format("%f")} differs: it rounds
 * the shortest decimal representation half-up, so it prints {@code 5e-7} as {@code 0.000001} and
 * {@code 1e23} as {@code 100000000000000000000000.000000}.
 */
public final class FloatingText {

  /**
   * The most bytes {@link #writeFixed} writes: a sign, 309 integer digits, a point and six digits,
   * with room for its in-place digit work.
   */
  public static final int MAX_FIXED_BYTES = 320;

  private static final long MILLION = 1_000_000L;

  private FloatingText() {}

  /** The native {@code %f} text of {@code value}. */
  public static String fixed(double value) {
    byte[] out = new byte[MAX_FIXED_BYTES];
    return new String(out, 0, writeFixed(value, out, 0), StandardCharsets.US_ASCII);
  }

  /** Appends the native {@code %f} text of {@code value}. */
  public static void appendFixed(StringBuilder out, double value) {
    out.append(fixed(value));
  }

  /**
   * Writes the native {@code %f} text of {@code value} as ASCII at {@code position} and returns the
   * position after it; allocates nothing. {@code out} needs {@link #MAX_FIXED_BYTES} bytes from
   * {@code position}.
   *
   * <p>The value is {@code m·2^e} exactly. With {@code e >= 0} it is an integer, written from its
   * 128-bit form up to {@code 2^127} and above that by repeated multiplication of its decimal
   * digits in {@code out}. With {@code e < 0} the six-place result is {@code ⌊m·10^6 / 2^-e⌋},
   * rounded half to even by the remainder: {@code m·10^6 < 2^73}, so the quotient is 0 and the
   * remainder below half once {@code -e >= 74}.
   */
  public static int writeFixed(double value, byte[] out, int position) {
    long bits = Double.doubleToRawLongBits(value);
    if (bits < 0) {
      out[position++] = '-';
    }
    int biased = (int) ((bits >>> 52) & 0x7FF);
    long fraction = bits & 0xF_FFFF_FFFF_FFFFL;
    if (biased == 0x7FF) {
      return fraction == 0
          ? writeAscii(out, position, 'i', 'n', 'f')
          : writeAscii(out, position, 'n', 'a', 'n');
    }
    long mantissa = biased == 0 ? fraction : fraction | (1L << 52);
    int exponent = biased == 0 ? -1074 : biased - 1075;
    if (mantissa == 0) {
      return writeScaled(0, 0, out, position);
    }
    if (exponent >= 0) {
      return writeInteger(mantissa, exponent, out, position);
    }
    int shift = -exponent;
    if (shift >= 74) {
      return writeScaled(0, 0, out, position);
    }
    long productLow = mantissa * MILLION;
    long productHigh = Math.multiplyHigh(mantissa, MILLION);
    long quotientLow;
    long quotientHigh;
    int roundUp;
    if (shift < 64) {
      quotientLow = (productLow >>> shift) | (productHigh << (64 - shift));
      quotientHigh = productHigh >>> shift;
      long remainder = productLow & ((1L << shift) - 1);
      long half = 1L << (shift - 1);
      roundUp = remainder > half ? 1 : remainder == half ? (int) (quotientLow & 1) : 0;
    } else {
      int highShift = shift - 64;
      quotientLow = productHigh >>> highShift;
      quotientHigh = 0;
      long remainderHigh = highShift == 0 ? 0 : productHigh & ((1L << highShift) - 1);
      // half = 2^(shift - 1), compared word by word.
      long halfHigh = highShift == 0 ? 0 : 1L << (highShift - 1);
      long halfLow = highShift == 0 ? Long.MIN_VALUE : 0;
      int order =
          remainderHigh != halfHigh
              ? Long.compare(remainderHigh, halfHigh)
              : Long.compareUnsigned(productLow, halfLow);
      roundUp = order > 0 ? 1 : order == 0 ? (int) (quotientLow & 1) : 0;
    }
    long roundedLow = quotientLow + roundUp;
    long roundedHigh = quotientHigh + (roundUp == 1 && roundedLow == 0 ? 1 : 0);
    return writeScaled(roundedLow, roundedHigh, out, position);
  }

  /** Writes {@code m·2^e}, {@code e >= 0}, and a zero fraction. */
  private static int writeInteger(long mantissa, int exponent, byte[] out, int position) {
    int end;
    if (exponent <= 74) {
      // m < 2^53, so m·2^74 < 2^127.
      long low = exponent >= 64 ? 0 : mantissa << exponent;
      long high =
          exponent == 0
              ? 0
              : exponent >= 64 ? mantissa << (exponent - 64) : mantissa >>> (64 - exponent);
      end = Int128Math.writeUnsigned(low, high, out, position);
    } else {
      end = writeLargeInteger(mantissa, exponent, out, position);
    }
    out[end] = '.';
    for (int i = 1; i <= 6; i++) {
      out[end + i] = '0';
    }
    return end + 7;
  }

  /**
   * Writes the digits of {@code m·2^e} for a large {@code e}: the digits of {@code m}, least
   * significant first, multiplied by {@code 2^28} per pass in place, then reversed.
   */
  private static int writeLargeInteger(long mantissa, int exponent, byte[] out, int position) {
    int count = 0;
    long rest = mantissa;
    while (rest != 0) {
      out[position + count++] = (byte) (rest % 10);
      rest /= 10;
    }
    int remaining = exponent;
    while (remaining > 0) {
      int step = Math.min(remaining, 28);
      long multiplier = 1L << step;
      long carry = 0;
      for (int i = 0; i < count; i++) {
        long digit = out[position + i] * multiplier + carry;
        carry = digit / 10;
        out[position + i] = (byte) (digit - carry * 10);
      }
      while (carry != 0) {
        long next = carry / 10;
        out[position + count++] = (byte) (carry - next * 10);
        carry = next;
      }
      remaining -= step;
    }
    for (int i = 0, j = count - 1; i < j; i++, j--) {
      byte swap = out[position + i];
      out[position + i] = out[position + j];
      out[position + j] = swap;
    }
    for (int i = 0; i < count; i++) {
      out[position + i] += '0';
    }
    return position + count;
  }

  /** Writes the 128-bit count of millionths with at least one integer digit and six decimals. */
  private static int writeScaled(long low, long high, byte[] out, int position) {
    int end =
        high == 0
            ? Int128Math.writeUnsignedWord(low, out, position, 7)
            : Int128Math.writeUnsigned(low, high, out, position);
    System.arraycopy(out, end - 6, out, end - 5, 6);
    out[end - 6] = '.';
    return end + 1;
  }

  private static int writeAscii(byte[] out, int position, char first, char second, char third) {
    out[position] = (byte) first;
    out[position + 1] = (byte) second;
    out[position + 2] = (byte) third;
    return position + 3;
  }
}
