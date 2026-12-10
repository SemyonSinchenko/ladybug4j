package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.Int128Math;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.ListConstant;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.function.string.BlobUuidText;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/**
 * A typed constant of a bound literal, in its physical form: integers as a typed {@code long},
 * {@code INT128}, {@code UINT128} and decimals as two {@code long} words, {@code DOUBLE} and {@code
 * FLOAT} as their exact bits, {@code DATE} as {@code int} days since 1970-01-01, a timestamp as its
 * {@code long} count in the type's unit, {@code BOOL} as {@code boolean}, and strings as validated
 * immutable UTF-8 constants. No variant holds a {@link String} value.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public sealed interface BoundValue {

  /** Native {@code Value::toString}: the rendering used in unique names and column names. */
  String render();

  /** The SQL {@code NULL} of any type; native renders it as the empty string. */
  record NullValue() implements BoundValue {
    @Override
    public String render() {
      return "";
    }
  }

  /** A {@code BOOL} constant; native renders {@code True} and {@code False}. */
  record BooleanValue(boolean value) implements BoundValue {
    @Override
    public String render() {
      return value ? "True" : "False";
    }
  }

  /**
   * A constant of an integer type from {@code INT8} to {@code UINT64}, or {@code SERIAL}. The value
   * is widened to {@code long}: sign-extended for signed types, zero-extended for narrow unsigned
   * types, and the unsigned bit pattern for {@code UINT64}. {@code INT128} has its own variant.
   */
  record IntegerValue(LogicalTypeId type, long value) implements BoundValue {
    public IntegerValue {
      Objects.requireNonNull(type, "type");
      if (type.physicalType() == null
          || type.physicalType().width() > Long.BYTES
          || type == LogicalTypeId.BOOL
          || type == LogicalTypeId.DATE
          || TimestampText.isTimestamp(type)
          || type == LogicalTypeId.DOUBLE
          || type == LogicalTypeId.FLOAT
          || type == LogicalTypeId.INTERNAL_ID) {
        throw new IllegalArgumentException(type + " is not an integer constant type");
      }
    }

    /** An {@code INT64} constant. */
    public static IntegerValue int64(long value) {
      return new IntegerValue(LogicalTypeId.INT64, value);
    }

    @Override
    public String render() {
      return type == LogicalTypeId.UINT64 ? Long.toUnsignedString(value) : Long.toString(value);
    }
  }

  /**
   * An {@code INT128} constant as its two's complement words: the value is {@code high·2^64 +
   * unsigned(low)}.
   */
  record Int128Value(long low, long high) implements BoundValue {
    /** The words of {@code value}, which must lie in the {@code INT128} range. */
    static Int128Value of(BigInteger value) {
      if (value.bitLength() > 127) {
        throw new IllegalArgumentException("INT128 value out of range: " + value);
      }
      return new Int128Value(value.longValue(), value.shiftRight(64).longValue());
    }

    @Override
    public String render() {
      return BigInteger.valueOf(high)
          .shiftLeft(64)
          .or(BigInteger.valueOf(low).and(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)))
          .toString();
    }
  }

  /**
   * A {@code UINT128} constant as its words: the value is {@code unsigned(high)·2^64 +
   * unsigned(low)}.
   */
  record Uint128Value(long low, long high) implements BoundValue {
    /** The words of {@code value}, which must lie in the {@code UINT128} range. */
    static Uint128Value of(BigInteger value) {
      if (value.signum() < 0 || value.bitLength() > 128) {
        throw new IllegalArgumentException("UINT128 value out of range: " + value);
      }
      return new Uint128Value(value.longValue(), value.shiftRight(64).longValue());
    }

    @Override
    public String render() {
      return Int128Math.toUnsignedString(low, high);
    }
  }

  /**
   * A {@code DECIMAL(p, s)} constant: its scaled integer {@code value · 10^s} as two's complement
   * words, for every precision, and its type. Native renders the integer with a point {@code s}
   * digits from the end.
   */
  record DecimalValue(long low, long high, LogicalType type) implements BoundValue {
    public DecimalValue {
      Objects.requireNonNull(type, "type");
      if (!(type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo)) {
        throw new IllegalArgumentException(type + " is not a decimal type");
      }
    }

    /** The decimal's scale. */
    public int scale() {
      return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale();
    }

    /** The decimal's precision. */
    public int precision() {
      return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).precision();
    }

    @Override
    public String render() {
      return Int128Math.toDecimalString(low, high, scale());
    }
  }

  /**
   * A {@code DOUBLE} constant. Equality and hashing use the raw bits, so {@code -0.0} and {@code
   * 0.0}, and NaNs of different bits, stay distinct constants. Native renders {@code %f}.
   */
  record DoubleValue(double value) implements BoundValue {
    @Override
    public String render() {
      return FloatingText.fixed(value);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof DoubleValue that
          && Double.doubleToRawLongBits(value) == Double.doubleToRawLongBits(that.value);
    }

    @Override
    public int hashCode() {
      return Long.hashCode(Double.doubleToRawLongBits(value));
    }
  }

  /**
   * A {@code FLOAT} constant, compared by raw bits like {@link DoubleValue}. Native renders the
   * value widened to {@code double} with {@code %f}.
   */
  record FloatValue(float value) implements BoundValue {
    @Override
    public String render() {
      return FloatingText.fixed(value);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof FloatValue that
          && Float.floatToRawIntBits(value) == Float.floatToRawIntBits(that.value);
    }

    @Override
    public int hashCode() {
      return Float.floatToRawIntBits(value);
    }
  }

  /** A {@code DATE} constant as signed days since 1970-01-01. */
  record DateValue(int days) implements BoundValue {
    @Override
    public String render() {
      return DateParser.format(days);
    }
  }

  /**
   * A constant of one of the five timestamp types: the signed count since 1970-01-01 00:00:00 UTC
   * in the type's unit (µs for {@code TIMESTAMP} and {@code TIMESTAMP_TZ}, s, ms or ns for the
   * others). Native renders its value text, such as {@code 2020-01-01 00:00:00.5+00}.
   */
  record TimestampValue(LogicalTypeId type, long value) implements BoundValue {
    public TimestampValue {
      Objects.requireNonNull(type, "type");
      if (!TimestampText.isTimestamp(type)) {
        throw new IllegalArgumentException(type + " is not a timestamp type");
      }
    }

    @Override
    public String render() {
      return TimestampText.format(type, value);
    }
  }

  /**
   * An {@code INTERVAL} constant in native's physical form: signed 32-bit months and days and
   * signed 64-bit microseconds. Native renders its value text, such as {@code 1 day 02:00:00}.
   */
  record IntervalValue(int months, int days, long micros) implements BoundValue {
    @Override
    public String render() {
      return IntervalText.format(months, days, micros);
    }
  }

  /**
   * A list query parameter value (change 156.3), typed as native types a list parameter; never a
   * literal of the query text, which stays a {@code LIST_CREATION} call.
   */
  record ListValue(ListConstant value) implements BoundValue {
    public ListValue {
      Objects.requireNonNull(value, "value");
    }

    @Override
    public String render() {
      return value.render();
    }
  }

  /** A {@code LIST(STRING)} constant, the LABEL rewrite's table-indexed label list. */
  record StringListValue(List<Utf8Constant> values) implements BoundValue {
    public StringListValue {
      values = List.copyOf(values);
    }

    @Override
    public String render() {
      StringBuilder out = new StringBuilder("[");
      for (int i = 0; i < values.size(); i++) {
        if (i > 0) {
          out.append(',');
        }
        out.append(new String(values.get(i).copyBytes(), StandardCharsets.UTF_8));
      }
      return out.append(']').toString();
    }
  }

  /**
   * A {@code BLOB} constant (change 158): its bytes, which need not be UTF-8; native renders it
   * with {@code Blob::toString}.
   */
  record BlobValue(Utf8Constant value) implements BoundValue {
    public BlobValue {
      Objects.requireNonNull(value, "value");
    }

    @Override
    public String render() {
      return BlobUuidText.blobText(value.bytes(), 0, value.length());
    }
  }

  /**
   * A {@code UUID} constant (change 158) as its stored {@code INT128} words, the top bit flipped;
   * native renders it as lower-case 8-4-4-4-12 text.
   */
  record UuidValue(long low, long high) implements BoundValue {
    @Override
    public String render() {
      return BlobUuidText.uuidText(low, high);
    }
  }

  /** A {@code STRING} constant interned by the binding-scoped constant pool. */
  record StringValue(Utf8Constant value) implements BoundValue {
    public StringValue {
      Objects.requireNonNull(value, "value");
    }

    @Override
    public String render() {
      return new String(value.copyBytes(), StandardCharsets.UTF_8);
    }
  }
}
