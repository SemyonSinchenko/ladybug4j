package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.string.TextToNumber;
import io.github.semyonsinchenko.ladybug4j.function.string.ValueText;
import java.lang.foreign.MemorySegment;

/**
 * The per-value definitions of native's casts from {@code STRING} to the numeric types and {@code
 * BOOL} ({@link TextToNumber}), and of the casts of {@code BOOL}, floating, 128-bit, decimal,
 * {@code DATE} and timestamp values to {@code STRING} ({@link ValueText}). An unsigned integer is
 * held in the same-width primitive; a 128-bit value or decimal is its low and high words. A decimal
 * target takes its scale factor {@code 10^s} and precision bound {@code 10^p}, a decimal source its
 * scale. Constant folding calls the same definitions.
 *
 * <p>Shape rule: see {@link ComparisonDefinitions}.
 */
public final class TextCastDefinitions {

  private TextCastDefinitions() {}

  // STRING to the integers.

  public static byte castStringToInt8(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return (byte) TextToNumber.toSigned(data, offset, length, -128L, 127L, errors);
  }

  public static FunctionValueException castStringToInt8Failure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.integerFailure(data, offset, length, "INT8");
  }

  public static short castStringToInt16(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return (short) TextToNumber.toSigned(data, offset, length, -32_768L, 32_767L, errors);
  }

  public static FunctionValueException castStringToInt16Failure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.integerFailure(data, offset, length, "INT16");
  }

  public static int castStringToInt32(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return (int)
        TextToNumber.toSigned(data, offset, length, -2_147_483_648L, 2_147_483_647L, errors);
  }

  public static FunctionValueException castStringToInt32Failure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.integerFailure(data, offset, length, "INT32");
  }

  public static long castStringToInt64(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return TextToNumber.toSigned(
        data, offset, length, -9_223_372_036_854_775_808L, 9_223_372_036_854_775_807L, errors);
  }

  /** {@code SERIAL} shares the cast and native names it {@code INT64}. */
  public static FunctionValueException castStringToInt64Failure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.integerFailure(data, offset, length, "INT64");
  }

  public static byte castStringToUInt8(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return (byte) TextToNumber.toUnsigned(data, offset, length, 255L, errors);
  }

  public static FunctionValueException castStringToUInt8Failure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.integerFailure(data, offset, length, "UINT8");
  }

  public static short castStringToUInt16(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return (short) TextToNumber.toUnsigned(data, offset, length, 65_535L, errors);
  }

  public static FunctionValueException castStringToUInt16Failure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.integerFailure(data, offset, length, "UINT16");
  }

  public static int castStringToUInt32(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return (int) TextToNumber.toUnsigned(data, offset, length, 4_294_967_295L, errors);
  }

  public static FunctionValueException castStringToUInt32Failure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.integerFailure(data, offset, length, "UINT32");
  }

  public static long castStringToUInt64(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return TextToNumber.toUnsigned(data, offset, length, -1L, errors);
  }

  public static FunctionValueException castStringToUInt64Failure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.integerFailure(data, offset, length, "UINT64");
  }

  public static long castStringToInt128Low(MemorySegment data, long offset, int length) {
    return TextToNumber.to128Low(data, offset, length, true);
  }

  public static long castStringToInt128High(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return TextToNumber.to128High(data, offset, length, true, errors);
  }

  public static FunctionValueException castStringToInt128HighFailure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.integerFailure(data, offset, length, "INT128");
  }

  public static long castStringToUInt128Low(MemorySegment data, long offset, int length) {
    return TextToNumber.to128Low(data, offset, length, false);
  }

  public static long castStringToUInt128High(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return TextToNumber.to128High(data, offset, length, false, errors);
  }

  public static FunctionValueException castStringToUInt128HighFailure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.integerFailure(data, offset, length, "UINT128");
  }

  // STRING to the floating types and BOOL.

  public static double castStringToDouble(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return TextToNumber.toDouble(data, offset, length, errors);
  }

  public static FunctionValueException castStringToDoubleFailure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.floatingFailure(data, offset, length, "DOUBLE");
  }

  public static float castStringToFloat(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return TextToNumber.toFloat(data, offset, length, errors);
  }

  public static FunctionValueException castStringToFloatFailure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.floatingFailure(data, offset, length, "FLOAT");
  }

  public static boolean castStringToBool(
      MemorySegment data, long offset, int length, ErrorSink errors) {
    return TextToNumber.toBool(data, offset, length, errors);
  }

  public static FunctionValueException castStringToBoolFailure(
      MemorySegment data, long offset, int length) {
    return TextToNumber.boolFailure(data, offset, length);
  }

  // STRING to the decimals: one definition per physical width.

  public static short castStringToDecimal16(
      MemorySegment data, long offset, int length, long factor, long bound, ErrorSink errors) {
    return (short) TextToNumber.toDecimal64(data, offset, length, factor, bound, errors);
  }

  public static FunctionValueException castStringToDecimal16Failure(
      MemorySegment data, long offset, int length, long factor, long bound) {
    return TextToNumber.decimalFailure(data, offset, length, factor, 0L, bound, 0L);
  }

  public static int castStringToDecimal32(
      MemorySegment data, long offset, int length, long factor, long bound, ErrorSink errors) {
    return (int) TextToNumber.toDecimal64(data, offset, length, factor, bound, errors);
  }

  public static FunctionValueException castStringToDecimal32Failure(
      MemorySegment data, long offset, int length, long factor, long bound) {
    return TextToNumber.decimalFailure(data, offset, length, factor, 0L, bound, 0L);
  }

  public static long castStringToDecimal64(
      MemorySegment data, long offset, int length, long factor, long bound, ErrorSink errors) {
    return TextToNumber.toDecimal64(data, offset, length, factor, bound, errors);
  }

  public static FunctionValueException castStringToDecimal64Failure(
      MemorySegment data, long offset, int length, long factor, long bound) {
    return TextToNumber.decimalFailure(data, offset, length, factor, 0L, bound, 0L);
  }

  public static long castStringToDecimal128Low(
      MemorySegment data,
      long offset,
      int length,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh) {
    return TextToNumber.toDecimal128Low(
        data, offset, length, factorLow, factorHigh, boundLow, boundHigh);
  }

  public static long castStringToDecimal128High(
      MemorySegment data,
      long offset,
      int length,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh,
      ErrorSink errors) {
    return TextToNumber.toDecimal128High(
        data, offset, length, factorLow, factorHigh, boundLow, boundHigh, errors);
  }

  public static FunctionValueException castStringToDecimal128HighFailure(
      MemorySegment data,
      long offset,
      int length,
      long factorLow,
      long factorHigh,
      long boundLow,
      long boundHigh) {
    return TextToNumber.decimalFailure(
        data, offset, length, factorLow, factorHigh, boundLow, boundHigh);
  }

  // To STRING.

  public static boolean boolToText(boolean value, ValueWriter out, int position) {
    return ValueText.bool(value, out, position);
  }

  public static boolean floatToText(float value, ValueWriter out, int position) {
    return ValueText.fixed(value, out, position);
  }

  public static boolean doubleToText(double value, ValueWriter out, int position) {
    return ValueText.fixed(value, out, position);
  }

  public static boolean int128ToText(long low, long high, ValueWriter out, int position) {
    return ValueText.wide(low, high, true, out, position);
  }

  public static boolean uint128ToText(long low, long high, ValueWriter out, int position) {
    return ValueText.wide(low, high, false, out, position);
  }

  public static boolean decimal16ToText(short value, long scale, ValueWriter out, int position) {
    return ValueText.decimal(value, value >> 15, scale, out, position);
  }

  public static boolean decimal32ToText(int value, long scale, ValueWriter out, int position) {
    return ValueText.decimal(value, value >> 31, scale, out, position);
  }

  public static boolean decimal64ToText(long value, long scale, ValueWriter out, int position) {
    return ValueText.decimal(value, value >> 63, scale, out, position);
  }

  public static boolean decimal128ToText(
      long low, long high, long scale, ValueWriter out, int position) {
    return ValueText.decimal(low, high, scale, out, position);
  }

  public static boolean dateToText(int days, ValueWriter out, int position) {
    return ValueText.date(days, out, position);
  }

  public static boolean timestampToText(long micros, ValueWriter out, int position) {
    return ValueText.timestamp(micros, out, position);
  }

  public static boolean timestampTzToText(long micros, ValueWriter out, int position) {
    return ValueText.timestampTz(micros, out, position);
  }

  public static boolean timestampNsToText(long nanos, ValueWriter out, int position) {
    return ValueText.timestampNs(nanos, out, position);
  }

  public static boolean timestampMsToText(long millis, ValueWriter out, int position) {
    return ValueText.timestampMs(millis, out, position);
  }

  public static boolean timestampSecToText(long seconds, ValueWriter out, int position) {
    return ValueText.timestampSec(seconds, out, position);
  }
}
