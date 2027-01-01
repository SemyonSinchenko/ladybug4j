package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;

/**
 * Native {@code CastToString} ({@code TypeUtils::toString}) of a {@code BOOL}, floating, 128-bit,
 * decimal, {@code DATE} or timestamp value, written into the borrowed writer through the byte
 * writers that also give constants their names; allocates nothing.
 */
public final class ValueText {

  private ValueText() {}

  /** {@code True} or {@code False}. */
  public static boolean bool(boolean value, ValueWriter out, int position) {
    out.beginText();
    byte[] bytes = out.reserveText(5);
    int at = out.textEnd();
    if (value) {
      bytes[at] = 'T';
      bytes[at + 1] = 'r';
      bytes[at + 2] = 'u';
      bytes[at + 3] = 'e';
      out.commitText(at + 4);
    } else {
      bytes[at] = 'F';
      bytes[at + 1] = 'a';
      bytes[at + 2] = 'l';
      bytes[at + 3] = 's';
      bytes[at + 4] = 'e';
      out.commitText(at + 5);
    }
    out.endText(position);
    return true;
  }

  /** {@code %f} of the value; a {@code FLOAT} is widened first, as native promotes it. */
  public static boolean fixed(double value, ValueWriter out, int position) {
    out.beginText();
    byte[] bytes = out.reserveText(FloatingText.MAX_FIXED_BYTES);
    out.commitText(FloatingText.writeFixed(value, bytes, out.textEnd()));
    out.endText(position);
    return true;
  }

  /** The digits of an {@code INT128} ({@code signed}) or {@code UINT128} value. */
  public static boolean wide(long low, long high, boolean signed, ValueWriter out, int position) {
    out.beginText();
    byte[] bytes = out.reserveText(Int128Math.MAX_DECIMAL_TEXT_BYTES);
    int at = out.textEnd();
    out.commitText(
        signed
            ? Int128Math.writeSigned(low, high, bytes, at)
            : Int128Math.writeUnsigned(low, high, bytes, at));
    out.endText(position);
    return true;
  }

  /** A decimal's scaled integer with the point {@code scale} digits from the end. */
  public static boolean decimal(long low, long high, long scale, ValueWriter out, int position) {
    out.beginText();
    byte[] bytes = out.reserveText(Int128Math.MAX_DECIMAL_TEXT_BYTES);
    out.commitText(Int128Math.writeDecimal(low, high, (int) scale, bytes, out.textEnd()));
    out.endText(position);
    return true;
  }

  /** {@code YYYY-MM-DD}, with {@code (BC)} for years up to 0. */
  public static boolean date(int days, ValueWriter out, int position) {
    out.beginText();
    byte[] bytes = out.reserveText(DateParser.MAX_TEXT_BYTES);
    out.commitText(DateParser.formatTo(days, bytes, out.textEnd()));
    out.endText(position);
    return true;
  }

  /** The text of a {@code TIMESTAMP}. */
  public static boolean timestamp(long micros, ValueWriter out, int position) {
    return timestamp(LogicalTypeId.TIMESTAMP, micros, out, position);
  }

  /** The UTC text of a {@code TIMESTAMP_TZ} with {@code +00}. */
  public static boolean timestampTz(long micros, ValueWriter out, int position) {
    return timestamp(LogicalTypeId.TIMESTAMP_TZ, micros, out, position);
  }

  /** The text of a {@code TIMESTAMP_NS}, truncated toward zero to µs. */
  public static boolean timestampNs(long nanos, ValueWriter out, int position) {
    return timestamp(LogicalTypeId.TIMESTAMP_NS, nanos, out, position);
  }

  /** The text of a {@code TIMESTAMP_MS}. */
  public static boolean timestampMs(long millis, ValueWriter out, int position) {
    return timestamp(LogicalTypeId.TIMESTAMP_MS, millis, out, position);
  }

  /** The text of a {@code TIMESTAMP_SEC}. */
  public static boolean timestampSec(long seconds, ValueWriter out, int position) {
    return timestamp(LogicalTypeId.TIMESTAMP_SEC, seconds, out, position);
  }

  /** The text of a {@code type} timestamp, which converts to µs as native's text does. */
  private static boolean timestamp(LogicalTypeId type, long value, ValueWriter out, int position) {
    out.beginText();
    byte[] bytes = out.reserveText(TimestampText.MAX_TEXT_BYTES);
    out.commitText(TimestampText.formatTo(type, value, bytes, out.textEnd()));
    out.endText(position);
    return true;
  }
}
