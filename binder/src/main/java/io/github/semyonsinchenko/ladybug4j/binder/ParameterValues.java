package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The query parameter values of one bind or execution, by parameter name: an untyped null ({@link
 * BoundValue.NullValue}, typed {@code ANY}), {@code BOOL}, an integer type up to {@code INT128},
 * {@code DECIMAL(p, s)}, {@code DOUBLE}, {@code FLOAT}, {@code DATE}, a timestamp type, {@code
 * INTERVAL} or {@code STRING}. Other value kinds, {@code UINT128} included, are rejected at
 * construction.
 *
 * <p>Lifetime: immutable; safe to share between threads.
 */
public final class ParameterValues {

  private static final ParameterValues EMPTY = new ParameterValues(Map.of());

  private final Map<String, BoundValue> values;

  private ParameterValues(Map<String, BoundValue> values) {
    this.values = values;
  }

  public static ParameterValues empty() {
    return EMPTY;
  }

  /** The values of {@code values}, keyed by non-empty names. */
  public static ParameterValues of(Map<String, BoundValue> values) {
    Map<String, BoundValue> copy = new LinkedHashMap<>();
    for (Map.Entry<String, BoundValue> entry : values.entrySet()) {
      String name = Objects.requireNonNull(entry.getKey(), "name");
      if (name.isEmpty()) {
        throw new IllegalArgumentException("a parameter name must not be empty");
      }
      BoundValue value = Objects.requireNonNull(entry.getValue(), "value");
      typeOf(value);
      copy.put(name, value);
    }
    return copy.isEmpty() ? EMPTY : new ParameterValues(Map.copyOf(copy));
  }

  /** The value of {@code name}, or {@code null} when none was supplied. */
  public BoundValue get(String name) {
    return values.get(name);
  }

  public boolean contains(String name) {
    return values.containsKey(name);
  }

  public Map<String, BoundValue> asMap() {
    return values;
  }

  /**
   * The bound type of a supplied value: {@code ANY} for an untyped null, as native gives a null
   * parameter value.
   */
  public static LogicalType typeOf(BoundValue value) {
    return switch (value) {
      case BoundValue.NullValue _ -> LogicalType.ANY;
      case BoundValue.BooleanValue _ -> LogicalType.BOOL;
      case BoundValue.IntegerValue integer -> LogicalType.of(integer.type());
      case BoundValue.DoubleValue _ -> LogicalType.of(LogicalTypeId.DOUBLE);
      case BoundValue.FloatValue _ -> LogicalType.of(LogicalTypeId.FLOAT);
      case BoundValue.DateValue _ -> LogicalType.DATE;
      // Each timestamp type is a distinct parameter signature.
      case BoundValue.TimestampValue timestamp -> LogicalType.of(timestamp.type());
      case BoundValue.IntervalValue _ -> LogicalType.of(LogicalTypeId.INTERVAL);
      case BoundValue.StringValue _ -> LogicalType.STRING;
      case BoundValue.BlobValue _ -> LogicalType.of(LogicalTypeId.BLOB);
      case BoundValue.UuidValue _ -> LogicalType.of(LogicalTypeId.UUID);
      case BoundValue.Int128Value _ -> LogicalType.of(LogicalTypeId.INT128);
      // The decimal's precision and scale are part of the signature, so another decimal type
      // binds again.
      case BoundValue.DecimalValue decimal -> decimal.type();
      // The element type is part of the signature (change 156.3).
      case BoundValue.ListValue list -> list.value().type();
      // Native binds no UINT128 parameter.
      case BoundValue.Uint128Value _, BoundValue.StringListValue _ ->
          throw new IllegalArgumentException("not a parameter value type: " + value);
    };
  }

  /**
   * The parameter signature of {@code names} under these values: the supplied type of each name, in
   * the order of {@code names}. Every name must have a value.
   */
  public List<LogicalType> signature(List<String> names) {
    LogicalType[] types = new LogicalType[names.size()];
    for (int i = 0; i < types.length; i++) {
      BoundValue value = values.get(names.get(i));
      if (value == null) {
        throw new IllegalArgumentException("no value for parameter " + names.get(i));
      }
      types[i] = typeOf(value);
    }
    return List.of(types);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof ParameterValues that && values.equals(that.values);
  }

  @Override
  public int hashCode() {
    return values.hashCode();
  }

  @Override
  public String toString() {
    return "ParameterValues" + values.keySet();
  }
}
