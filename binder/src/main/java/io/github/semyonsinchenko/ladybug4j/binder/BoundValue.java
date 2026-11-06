package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/**
 * A typed constant of a bound literal, in its physical form: {@code INT64} as {@code long}, {@code
 * INT128} as two {@code long} words, {@code DATE} as {@code int} days since 1970-01-01, {@code
 * BOOL} as {@code boolean}, and strings as validated immutable UTF-8 constants. No variant holds a
 * {@link String} value.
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

  /** An {@code INT64} constant. */
  record Int64Value(long value) implements BoundValue {
    @Override
    public String render() {
      return Long.toString(value);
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

  /** A {@code DATE} constant as signed days since 1970-01-01. */
  record DateValue(int days) implements BoundValue {
    @Override
    public String render() {
      return DateParser.format(days);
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
