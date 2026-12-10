package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.IntegerRanges;
import io.github.semyonsinchenko.ladybug4j.function.ListConstant;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Query parameter values by name: an untyped null, {@code BOOL}, an integer of any width from
 * {@code INT8} to {@code UINT64}, {@code INT128}, {@code DECIMAL(p, s)}, {@code DOUBLE}, {@code
 * FLOAT}, {@code DATE}, a timestamp type, {@code STRING}, {@code UUID}, {@code BLOB}, or a list
 * ({@link #withList}). Each {@code with} method returns a copy with one value set or replaced; a
 * name is the text after {@code $}, so {@code $`my p`} is named {@code `my p`} with its backquotes,
 * as native names it.
 *
 * <p>Values given to {@link Connection#prepare(String, QueryParameters)} bind the statement and are
 * its defaults; values given to {@link Connection#execute(PreparedStatement, QueryParameters)}
 * override them for that execution only. Values no parameter uses are ignored.
 *
 * <p>Lifetime: immutable; safe to share between threads.
 */
public final class QueryParameters {

  private static final QueryParameters EMPTY = new QueryParameters(Map.of());

  /**
   * Values as {@code null} (untyped null), {@code Boolean}, typed integers ({@code INT128} and
   * decimals as their bound values), typed floating values, dates, timestamps as their bound values
   * or strings.
   */
  private final Map<String, Object> values;

  private QueryParameters(Map<String, Object> values) {
    this.values = values;
  }

  /** No values. */
  public static QueryParameters empty() {
    return EMPTY;
  }

  /** A copy with {@code name} set to an untyped null. */
  public QueryParameters withNull(String name) {
    return with(name, null);
  }

  public QueryParameters withBool(String name, boolean value) {
    return with(name, value);
  }

  public QueryParameters withInt64(String name, long value) {
    return with(name, BoundValue.IntegerValue.int64(value));
  }

  /**
   * @throws IllegalArgumentException for a value outside the {@code INT32} range
   */
  public QueryParameters withInt32(String name, long value) {
    return withInteger(name, LogicalTypeId.INT32, value);
  }

  /**
   * @throws IllegalArgumentException for a value outside the {@code INT16} range
   */
  public QueryParameters withInt16(String name, long value) {
    return withInteger(name, LogicalTypeId.INT16, value);
  }

  /**
   * @throws IllegalArgumentException for a value outside the {@code INT8} range
   */
  public QueryParameters withInt8(String name, long value) {
    return withInteger(name, LogicalTypeId.INT8, value);
  }

  /** A {@code UINT64} value given as its 64 bits: {@code -1} is 2^64 − 1. */
  public QueryParameters withUInt64(String name, long bits) {
    return with(name, new BoundValue.IntegerValue(LogicalTypeId.UINT64, bits));
  }

  /**
   * @throws IllegalArgumentException for a value outside the {@code UINT32} range
   */
  public QueryParameters withUInt32(String name, long value) {
    return withInteger(name, LogicalTypeId.UINT32, value);
  }

  /**
   * @throws IllegalArgumentException for a value outside the {@code UINT16} range
   */
  public QueryParameters withUInt16(String name, long value) {
    return withInteger(name, LogicalTypeId.UINT16, value);
  }

  /**
   * @throws IllegalArgumentException for a value outside the {@code UINT8} range
   */
  public QueryParameters withUInt8(String name, long value) {
    return withInteger(name, LogicalTypeId.UINT8, value);
  }

  /**
   * A copy with {@code name} set to a {@code DOUBLE}; every value, NaN included, keeps its bits.
   */
  public QueryParameters withDouble(String name, double value) {
    return with(name, new BoundValue.DoubleValue(value));
  }

  /** A copy with {@code name} set to a {@code FLOAT}; every value, NaN included, keeps its bits. */
  public QueryParameters withFloat(String name, float value) {
    return with(name, new BoundValue.FloatValue(value));
  }

  /** A copy with {@code name} set to {@code value} as a {@code UUID} (change 158). */
  public QueryParameters withUuid(String name, java.util.UUID value) {
    Objects.requireNonNull(value, "value");
    // The stored form: the canonical value with its top bit flipped, as native stores it.
    return with(
        name,
        new BoundValue.UuidValue(
            value.getLeastSignificantBits(), value.getMostSignificantBits() ^ Long.MIN_VALUE));
  }

  /** A copy with {@code name} set to a copy of {@code value} as a {@code BLOB} (change 158). */
  public QueryParameters withBlob(String name, byte[] value) {
    Objects.requireNonNull(value, "value");
    return with(name, new BlobBytes(value.clone()));
  }

  /**
   * A copy with {@code name} set to a list of {@code values} (change 156.3): {@code null}, {@code
   * Boolean}, {@code Long}, {@code Integer}, {@code Short} or {@code Byte} as {@code INT64}, {@code
   * Double} or {@code Float} as {@code DOUBLE}, {@code String}, and nested lists; the element type
   * follows native's typing of a list parameter ({@link ListConstant}).
   *
   * @throws IllegalArgumentException for another element type or elements native cannot join
   */
  public QueryParameters withList(String name, java.util.List<?> values) {
    Objects.requireNonNull(values, "values");
    return with(name, ListConstant.of(values));
  }

  /** A copy with {@code name} set to the typed list {@code value} (change 156.3). */
  public QueryParameters withList(String name, ListConstant value) {
    Objects.requireNonNull(value, "value");
    return with(name, value);
  }

  /** The bytes of a {@code BLOB} parameter, encoded when the values are bound. */
  private record BlobBytes(byte[] bytes) {}

  /**
   * @throws IllegalArgumentException for a value outside the {@code INT128} range
   */
  public QueryParameters withInt128(String name, BigInteger value) {
    Objects.requireNonNull(value, "value");
    if (value.bitLength() > 127) {
      throw new IllegalArgumentException(
          "parameter " + name + ": " + value + " is outside the INT128 range");
    }
    return with(
        name, new BoundValue.Int128Value(value.longValue(), value.shiftRight(64).longValue()));
  }

  /**
   * A copy with {@code name} set to {@code value} as a {@code DECIMAL(p, s)}: {@code s} is {@code
   * max(scale, 0)} of {@code value}, and {@code p} is {@code max(digits, s, 1)}, where {@code
   * digits} counts the digits of the scaled integer at scale {@code s}. So {@code 12.340} is {@code
   * DECIMAL(5, 3)}, {@code 1E+3} is {@code DECIMAL(4, 0)}, and {@code 0.05} is {@code DECIMAL(2,
   * 2)}.
   *
   * @throws IllegalArgumentException for a value whose precision is above 38
   */
  public QueryParameters withDecimal(String name, BigDecimal value) {
    Objects.requireNonNull(value, "value");
    BigDecimal scaled = value.scale() < 0 ? value.setScale(0) : value;
    int scale = scaled.scale();
    int precision = Math.max(Math.max(scaled.precision(), scale), 1);
    if (precision > LogicalType.MAX_DECIMAL_PRECISION) {
      throw new IllegalArgumentException(
          "parameter "
              + name
              + ": "
              + value.toPlainString()
              + " needs precision "
              + precision
              + ", above "
              + LogicalType.MAX_DECIMAL_PRECISION);
    }
    return withDecimal(name, scaled.unscaledValue(), precision, scale);
  }

  /**
   * A copy with {@code name} set to the {@code DECIMAL(precision, scale)} whose scaled integer is
   * {@code unscaled}, so the value is {@code unscaled · 10^-scale}.
   *
   * @throws IllegalArgumentException for a precision outside 1 to 38, a scale outside 0 to the
   *     precision, or a scaled integer whose magnitude reaches {@code 10^precision}
   */
  public QueryParameters withDecimal(String name, BigInteger unscaled, int precision, int scale) {
    Objects.requireNonNull(unscaled, "unscaled");
    LogicalType type;
    try {
      type = LogicalType.decimal(precision, scale);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException("parameter " + name + ": " + invalid.getMessage());
    }
    if (unscaled.abs().compareTo(BigInteger.TEN.pow(precision)) >= 0) {
      throw new IllegalArgumentException(
          "parameter "
              + name
              + ": "
              + new BigDecimal(unscaled, scale).toPlainString()
              + " is outside the "
              + type
              + " range");
    }
    return with(
        name,
        new BoundValue.DecimalValue(
            unscaled.longValue(), unscaled.shiftRight(64).longValue(), type));
  }

  private QueryParameters withInteger(String name, LogicalTypeId type, long value) {
    if (!IntegerRanges.contains(type, BigInteger.valueOf(value))) {
      throw new IllegalArgumentException(
          "parameter " + name + ": " + value + " is outside the " + type + " range");
    }
    return with(name, new BoundValue.IntegerValue(type, value));
  }

  /**
   * @throws IllegalArgumentException for a date whose day count since 1970-01-01 is outside the
   *     {@code DATE} range
   */
  public QueryParameters withDate(String name, LocalDate value) {
    Objects.requireNonNull(value, "value");
    long days = value.toEpochDay();
    if (days < Integer.MIN_VALUE || days > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("date out of range: " + value);
    }
    return with(name, value);
  }

  /**
   * A copy with {@code name} set to a {@code TIMESTAMP}: {@code value}'s microseconds since
   * 1970-01-01 00:00:00.
   *
   * @throws IllegalArgumentException for a value with non-zero digits below a microsecond, or whose
   *     microsecond count leaves the {@code INT64} range
   */
  public QueryParameters withTimestamp(String name, LocalDateTime value) {
    return withTimestamp(name, LogicalTypeId.TIMESTAMP, value);
  }

  /**
   * A copy with {@code name} set to a {@code TIMESTAMP_SEC}: {@code value}'s seconds since
   * 1970-01-01 00:00:00.
   *
   * @throws IllegalArgumentException for a value with non-zero digits below a second
   */
  public QueryParameters withTimestampSec(String name, LocalDateTime value) {
    return withTimestamp(name, LogicalTypeId.TIMESTAMP_SEC, value);
  }

  /**
   * A copy with {@code name} set to a {@code TIMESTAMP_MS}: {@code value}'s milliseconds since
   * 1970-01-01 00:00:00.
   *
   * @throws IllegalArgumentException for a value with non-zero digits below a millisecond, or whose
   *     millisecond count leaves the {@code INT64} range
   */
  public QueryParameters withTimestampMs(String name, LocalDateTime value) {
    return withTimestamp(name, LogicalTypeId.TIMESTAMP_MS, value);
  }

  /**
   * A copy with {@code name} set to a {@code TIMESTAMP_NS}: {@code value}'s nanoseconds since
   * 1970-01-01 00:00:00.
   *
   * @throws IllegalArgumentException for a value whose nanosecond count leaves the {@code INT64}
   *     range, which covers 1677-09-21 to 2262-04-11
   */
  public QueryParameters withTimestampNs(String name, LocalDateTime value) {
    return withTimestamp(name, LogicalTypeId.TIMESTAMP_NS, value);
  }

  /**
   * A copy with {@code name} set to a {@code TIMESTAMP_TZ}: {@code value}'s microseconds since
   * 1970-01-01 00:00:00 UTC.
   *
   * @throws IllegalArgumentException for a value with non-zero digits below a microsecond, or whose
   *     microsecond count leaves the {@code INT64} range
   */
  public QueryParameters withTimestampTz(String name, Instant value) {
    Objects.requireNonNull(value, "value");
    return withTimestamp(
        name, LogicalTypeId.TIMESTAMP_TZ, value.getEpochSecond(), value.getNano(), value);
  }

  /**
   * A copy with {@code name} set to the timestamp {@code type} whose count since 1970-01-01
   * 00:00:00 (UTC for {@code TIMESTAMP_TZ}) in the type's unit is {@code value}: microseconds for
   * {@code TIMESTAMP} and {@code TIMESTAMP_TZ}, seconds, milliseconds or nanoseconds for {@code
   * TIMESTAMP_SEC}, {@code TIMESTAMP_MS} and {@code TIMESTAMP_NS}. Every {@code long} is a valid
   * count.
   *
   * @throws IllegalArgumentException if {@code type} is not one of the five timestamp types
   */
  public QueryParameters withTimestamp(String name, LogicalTypeId type, long value) {
    Objects.requireNonNull(type, "type");
    if (!TimestampText.isTimestamp(type)) {
      throw new IllegalArgumentException(
          "parameter " + name + ": " + type + " is not a timestamp type");
    }
    return with(name, new BoundValue.TimestampValue(type, value));
  }

  /** Sets {@code name} to an {@code INTERVAL} of the given months, days and microseconds. */
  public QueryParameters withInterval(String name, int months, int days, long micros) {
    return with(name, new BoundValue.IntervalValue(months, days, micros));
  }

  private QueryParameters withTimestamp(String name, LogicalTypeId type, LocalDateTime value) {
    Objects.requireNonNull(value, "value");
    return withTimestamp(name, type, value.toEpochSecond(ZoneOffset.UTC), value.getNano(), value);
  }

  /**
   * {@code seconds} and {@code nanos} (0 to 999,999,999) since the epoch as a count in {@code
   * type}'s unit, rejecting digits below the unit and counts outside {@code INT64} rather than
   * rounding or wrapping.
   */
  private QueryParameters withTimestamp(
      String name, LogicalTypeId type, long seconds, int nanos, Object shown) {
    long unitsPerSecond = unitsPerSecond(type);
    long nanosPerUnit = 1_000_000_000L / unitsPerSecond;
    if (nanos % nanosPerUnit != 0) {
      throw new IllegalArgumentException(
          "parameter " + name + ": " + shown + " has digits below the " + type + " unit");
    }
    long units = nanos / nanosPerUnit;
    long count;
    try {
      // A negative count with a fraction is reached from the next second up, so the smallest
      // count of each unit does not overflow on the way.
      count =
          seconds < 0 && units > 0
              ? Math.addExact(
                  Math.multiplyExact(seconds + 1, unitsPerSecond), units - unitsPerSecond)
              : Math.addExact(Math.multiplyExact(seconds, unitsPerSecond), units);
    } catch (ArithmeticException overflow) {
      throw new IllegalArgumentException(
          "parameter " + name + ": " + shown + " is outside the " + type + " range");
    }
    return with(name, new BoundValue.TimestampValue(type, count));
  }

  /** The units per second of one of the setters' timestamp types. */
  private static long unitsPerSecond(LogicalTypeId type) {
    if (type == LogicalTypeId.TIMESTAMP_SEC) {
      return 1;
    }
    if (type == LogicalTypeId.TIMESTAMP_MS) {
      return 1_000;
    }
    if (type == LogicalTypeId.TIMESTAMP_NS) {
      return 1_000_000_000;
    }
    return 1_000_000;
  }

  /**
   * @throws IllegalArgumentException for a string that is not valid UTF-16, such as one holding an
   *     unpaired surrogate, which has no UTF-8 encoding
   */
  public QueryParameters withString(String name, String value) {
    Objects.requireNonNull(value, "value");
    if (!isValidUtf16(value)) {
      throw new IllegalArgumentException("parameter " + name + " is not valid UTF-16");
    }
    return with(name, value);
  }

  /** Whether {@code name} has a value. */
  public boolean contains(String name) {
    return values.containsKey(name);
  }

  /** The parameter names, in the order they were first set. */
  public java.util.Set<String> names() {
    return values.keySet();
  }

  /** These values with every value of {@code overrides} set or replaced. */
  QueryParameters overriddenBy(QueryParameters overrides) {
    if (overrides.values.isEmpty()) {
      return this;
    }
    if (values.isEmpty()) {
      return overrides;
    }
    Map<String, Object> merged = new LinkedHashMap<>(values);
    merged.putAll(overrides.values);
    return new QueryParameters(Collections.unmodifiableMap(merged));
  }

  /**
   * The bound values, strings encoded to validated UTF-8 once, as one execution or bind needs them.
   */
  ParameterValues toParameterValues() {
    if (values.isEmpty()) {
      return ParameterValues.empty();
    }
    Map<String, BoundValue> bound = new LinkedHashMap<>();
    try (Utf8ConstantPool strings = new Utf8ConstantPool()) {
      for (Map.Entry<String, Object> entry : values.entrySet()) {
        bound.put(
            entry.getKey(),
            switch (entry.getValue()) {
              case null -> new BoundValue.NullValue();
              case Boolean b -> new BoundValue.BooleanValue(b);
              case BoundValue.IntegerValue integer -> integer;
              case BoundValue.Int128Value integer -> integer;
              case BoundValue.DecimalValue decimal -> decimal;
              case BoundValue.DoubleValue floating -> floating;
              case BoundValue.FloatValue floating -> floating;
              case LocalDate date -> new BoundValue.DateValue((int) date.toEpochDay());
              case BoundValue.TimestampValue timestamp -> timestamp;
              case BoundValue.IntervalValue interval -> interval;
              case String text -> new BoundValue.StringValue(strings.encode(text));
              case BoundValue.UuidValue uuid -> uuid;
              case BlobBytes blob -> new BoundValue.BlobValue(strings.encodeBytes(blob.bytes()));
              case ListConstant list -> new BoundValue.ListValue(list);
              default -> throw new IllegalStateException("parameter value " + entry.getValue());
            });
      }
    }
    return ParameterValues.of(bound);
  }

  private QueryParameters with(String name, Object value) {
    Objects.requireNonNull(name, "name");
    if (name.isEmpty()) {
      throw new IllegalArgumentException("a parameter name must not be empty");
    }
    Map<String, Object> copy = new LinkedHashMap<>(values);
    copy.put(name, value);
    return new QueryParameters(Collections.unmodifiableMap(copy));
  }

  /** Whether every surrogate of {@code text} is half of a pair. */
  static boolean isValidUtf16(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (Character.isHighSurrogate(c)) {
        if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
          return false;
        }
        i++;
      } else if (Character.isLowSurrogate(c)) {
        return false;
      }
    }
    return true;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof QueryParameters that && values.equals(that.values);
  }

  @Override
  public int hashCode() {
    return values.hashCode();
  }

  @Override
  public String toString() {
    return "QueryParameters" + values.keySet();
  }
}
