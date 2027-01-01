package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.regex.Pattern;

/**
 * The row oracle's casts from and to {@code STRING}, computed with regular expressions, {@link
 * BigInteger}, {@link BigDecimal}, the JDK floating parsers and {@code java.time}: no text cast
 * definition, number or date writer, or text parser of the engine.
 */
final class TextReference {

  /** The trimmed text of a number: native trims the C whitespace {@code isspace} accepts. */
  private static final Pattern SPACE =
      Pattern.compile("^[ \\t\\n\\x0B\\f\\r]+|[ \\t\\n\\x0B\\f\\r]+$");

  private static final Pattern INTEGER = Pattern.compile("-?[0-9]+");
  private static final Pattern DECIMAL = Pattern.compile("-?([0-9]+\\.?[0-9]*|\\.[0-9]+)");

  /** fast_float's grammar as native calls it: no {@code +}, and no leading zero before a digit. */
  private static final Pattern FLOATING =
      Pattern.compile("-?(?!0[0-9])([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?");

  private static final Pattern INFINITY = Pattern.compile("(?i)-?(inf|infinity)");
  private static final Pattern NAN = Pattern.compile("(?i)-?nan(\\([0-9A-Za-z_]*\\))?");

  private TextReference() {}

  /** The value of {@code text} cast to {@code target}, in the oracle's representation. */
  static Object parse(RowReferenceEvaluator.Str text, LogicalType target) {
    String raw = new String(text.bytes(), StandardCharsets.UTF_8);
    String trimmed = SPACE.matcher(raw).replaceAll("");
    LogicalTypeId type = target.id();
    return switch (type) {
      case BOOL -> parseBool(raw, trimmed);
      case DOUBLE, FLOAT -> parseFloating(raw, trimmed, type);
      case DECIMAL -> parseDecimal(raw, trimmed, target);
      default -> parseInteger(raw, trimmed, type);
    };
  }

  private static Object parseInteger(String raw, String trimmed, LogicalTypeId type) {
    if (INTEGER.matcher(trimmed).matches()) {
      BigInteger value = new BigInteger(trimmed);
      if (RowReferenceEvaluator.inRange(type, value)) {
        return RowReferenceEvaluator.integer(type, value);
      }
    }
    throw FunctionValueException.conversion(
        "Cast failed. Could not convert \""
            + raw
            + "\" to "
            + RowReferenceEvaluator.rangeName(type)
            + ".");
  }

  private static Object parseBool(String raw, String trimmed) {
    String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
    switch (lower) {
      case "t", "true", "1" -> {
        return true;
      }
      case "f", "false", "0" -> {
        return false;
      }
      default ->
          throw FunctionValueException.conversion("Value " + raw + " is not a valid boolean");
    }
  }

  private static Object parseFloating(String raw, String trimmed, LogicalTypeId type) {
    boolean negative = trimmed.startsWith("-");
    double value;
    if (FLOATING.matcher(trimmed).matches()) {
      // The JDK parsers round correctly, to the target width directly.
      return type == LogicalTypeId.FLOAT
          ? (Object) Float.parseFloat(trimmed)
          : (Object) Double.parseDouble(trimmed);
    } else if (INFINITY.matcher(trimmed).matches()) {
      value = negative ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
    } else if (NAN.matcher(trimmed).matches()) {
      // The quiet NaN without payload, its sign as written.
      value = Double.longBitsToDouble((negative ? 1L << 63 : 0) | 0x7FF8_0000_0000_0000L);
      if (type == LogicalTypeId.FLOAT) {
        return Float.intBitsToFloat((negative ? 1 << 31 : 0) | 0x7FC0_0000);
      }
    } else {
      throw FunctionValueException.conversion(
          "Cast failed. " + raw + " is not in " + type.name() + " range.");
    }
    return type == LogicalTypeId.FLOAT ? (Object) (float) value : (Object) value;
  }

  private static Object parseDecimal(String raw, String trimmed, LogicalType target) {
    LogicalType.DecimalTypeInfo info = (LogicalType.DecimalTypeInfo) target.extraTypeInfo();
    if (DECIMAL.matcher(trimmed).matches()) {
      String digits = trimmed.endsWith(".") ? trimmed + "0" : trimmed;
      digits = digits.startsWith("-.") ? "-0" + digits.substring(1) : digits;
      digits = digits.startsWith(".") ? "0" + digits : digits;
      // Rounding by the first dropped digit, half away from zero, is HALF_UP on the exact value.
      BigDecimal value = new BigDecimal(digits).setScale(info.scale(), RoundingMode.HALF_UP);
      if (value.unscaledValue().abs().compareTo(BigInteger.TEN.pow(info.precision())) < 0) {
        return value;
      }
    }
    throw FunctionValueException.conversion(
        "Cast failed. "
            + raw
            + " is not in DECIMAL("
            + info.precision()
            + ", "
            + info.scale()
            + ") range.");
  }

  /** Native's text of {@code value}. */
  static RowReferenceEvaluator.Str render(Object value) {
    String text =
        switch (value) {
          case Boolean bool -> bool ? "True" : "False";
          case Double floating -> fixed(floating);
          case Float floating -> fixed(floating);
          case BigDecimal decimal -> decimal.toPlainString();
          case RowReferenceEvaluator.Date date -> date(LocalDate.ofEpochDay(date.days()));
          case RowReferenceEvaluator.Timestamp timestamp -> timestamp(timestamp);
          default -> RowReferenceEvaluator.exact(value).toString();
        };
    return new RowReferenceEvaluator.Str(text.getBytes(StandardCharsets.US_ASCII));
  }

  /** {@code %f}: the exact binary value rounded half-even to six places, the sign always kept. */
  private static String fixed(double value) {
    boolean negative = (Double.doubleToRawLongBits(value) & (1L << 63)) != 0;
    if (Double.isNaN(value)) {
      return negative ? "-nan" : "nan";
    }
    if (Double.isInfinite(value)) {
      return negative ? "-inf" : "inf";
    }
    String digits =
        new BigDecimal(Math.abs(value)).setScale(6, RoundingMode.HALF_EVEN).toPlainString();
    return negative ? "-" + digits : digits;
  }

  /** {@code YYYY-MM-DD}, the year at least four digits, a year up to 0 as {@code 1 - y (BC)}. */
  private static String date(LocalDate date) {
    int year = date.getYear();
    boolean bc = year <= 0;
    return String.format(
        "%04d-%02d-%02d%s",
        bc ? 1 - year : year, date.getMonthValue(), date.getDayOfMonth(), bc ? " (BC)" : "");
  }

  /**
   * The date, the time, a fraction of µs without trailing zeros, and {@code +00} for {@code
   * TIMESTAMP_TZ}. Native converts to µs first: ns by truncation, ms and s by a wrapping
   * multiplication.
   */
  private static String timestamp(RowReferenceEvaluator.Timestamp timestamp) {
    long value = timestamp.value();
    long micros =
        switch (timestamp.type()) {
          case TIMESTAMP_NS -> value / 1000;
          case TIMESTAMP_MS -> value * 1000;
          case TIMESTAMP_SEC -> value * 1_000_000;
          default -> value;
        };
    long seconds = Math.floorDiv(micros, 1_000_000L);
    int fraction = (int) Math.floorMod(micros, 1_000_000L);
    LocalDateTime time = LocalDateTime.ofEpochSecond(seconds, 0, ZoneOffset.UTC);
    StringBuilder text =
        new StringBuilder(date(time.toLocalDate()))
            .append(
                String.format(
                    " %02d:%02d:%02d", time.getHour(), time.getMinute(), time.getSecond()));
    if (fraction != 0) {
      text.append('.').append(String.format("%06d", fraction).replaceAll("0+$", ""));
    }
    if (timestamp.type() == LogicalTypeId.TIMESTAMP_TZ) {
      text.append("+00");
    }
    return text.toString();
  }
}
