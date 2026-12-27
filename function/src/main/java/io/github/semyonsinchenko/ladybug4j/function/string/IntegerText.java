package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;

/**
 * Native {@code CastToString} of an 8- to 64-bit integer: its decimal digits, with a leading {@code
 * -} for a negative signed value. Writes byte by byte into the borrowed writer, allocating nothing.
 */
public final class IntegerText {

  private IntegerText() {}

  /** The digits of a signed value. */
  public static boolean signed(long value, ValueWriter out, int position) {
    out.beginText();
    if (value < 0) {
      out.appendByte((byte) '-');
    }
    // The magnitude of Long.MIN_VALUE is 2^63, which the unsigned reading of -value gives.
    appendUnsigned(value < 0 ? -value : value, out);
    out.endText(position);
    return true;
  }

  /** The digits of {@code value} read as an unsigned 64-bit integer. */
  public static boolean unsigned(long value, ValueWriter out, int position) {
    out.beginText();
    appendUnsigned(value, out);
    out.endText(position);
    return true;
  }

  private static void appendUnsigned(long value, ValueWriter out) {
    long rest = value;
    if (rest < 0) {
      long high = Long.divideUnsigned(rest, 10);
      appendPositive(high, out);
      out.appendByte((byte) ('0' + (rest - high * 10)));
      return;
    }
    appendPositive(rest, out);
  }

  /** The digits of a value in {@code [0, Long.MAX_VALUE]}. */
  private static void appendPositive(long value, ValueWriter out) {
    long power = 1;
    while (power <= value / 10) {
      power *= 10;
    }
    long rest = value;
    while (power > 0) {
      long digit = rest / power;
      out.appendByte((byte) ('0' + digit));
      rest -= digit * power;
      power /= 10;
    }
  }
}
