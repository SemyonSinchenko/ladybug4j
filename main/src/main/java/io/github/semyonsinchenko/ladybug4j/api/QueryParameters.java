package io.github.semyonsinchenko.ladybug4j.api;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Query parameter values by name, the text after {@code $} in the query. Each {@code with} method
 * returns a copy with one value set; a value outside its type's range fails with {@link
 * ClientErrorCodes#INVALID_ARGUMENT}.
 *
 * <pre>{@code
 * QueryParameters values = QueryParameters.empty().withInt64("id", 42).withString("name", "Ann");
 * connection.query("MATCH (p:Person) WHERE p.id = $id OR p.name = $name RETURN p", values);
 * }</pre>
 *
 * <p>Immutable; safe to share between threads.
 */
public final class QueryParameters {

  private static final QueryParameters EMPTY =
      new QueryParameters(io.github.semyonsinchenko.ladybug4j.main.QueryParameters.empty());

  final io.github.semyonsinchenko.ladybug4j.main.QueryParameters engine;

  private QueryParameters(io.github.semyonsinchenko.ladybug4j.main.QueryParameters engine) {
    this.engine = engine;
  }

  /** No values. */
  public static QueryParameters empty() {
    return EMPTY;
  }

  /** A copy with {@code name} set to an untyped null. */
  public QueryParameters withNull(String name) {
    return set(current -> current.withNull(name));
  }

  /** A copy with {@code name} set to a {@code BOOL}. */
  public QueryParameters withBool(String name, boolean value) {
    return set(current -> current.withBool(name, value));
  }

  /** A copy with {@code name} set to an {@code INT64}. */
  public QueryParameters withInt64(String name, long value) {
    return set(current -> current.withInt64(name, value));
  }

  /** A copy with {@code name} set to an {@code INT32}; the value must fit. */
  public QueryParameters withInt32(String name, long value) {
    return set(current -> current.withInt32(name, value));
  }

  /** A copy with {@code name} set to an {@code INT16}; the value must fit. */
  public QueryParameters withInt16(String name, long value) {
    return set(current -> current.withInt16(name, value));
  }

  /** A copy with {@code name} set to an {@code INT8}; the value must fit. */
  public QueryParameters withInt8(String name, long value) {
    return set(current -> current.withInt8(name, value));
  }

  /**
   * A copy with {@code name} set to a {@code UINT64} given as its 64 bits: {@code -1} is 2^64 − 1.
   */
  public QueryParameters withUInt64(String name, long bits) {
    return set(current -> current.withUInt64(name, bits));
  }

  /** A copy with {@code name} set to a {@code UINT32}; the value must fit. */
  public QueryParameters withUInt32(String name, long value) {
    return set(current -> current.withUInt32(name, value));
  }

  /** A copy with {@code name} set to a {@code UINT16}; the value must fit. */
  public QueryParameters withUInt16(String name, long value) {
    return set(current -> current.withUInt16(name, value));
  }

  /** A copy with {@code name} set to a {@code UINT8}; the value must fit. */
  public QueryParameters withUInt8(String name, long value) {
    return set(current -> current.withUInt8(name, value));
  }

  /** A copy with {@code name} set to an {@code INT128}; the value must fit. */
  public QueryParameters withInt128(String name, BigInteger value) {
    return set(current -> current.withInt128(name, value));
  }

  /**
   * A copy with {@code name} set to a {@code DECIMAL} with the value's own precision and scale, at
   * most 38 digits.
   */
  public QueryParameters withDecimal(String name, BigDecimal value) {
    return set(current -> current.withDecimal(name, value));
  }

  /**
   * A copy with {@code name} set to the {@code DECIMAL(precision, scale)} worth {@code unscaled ·
   * 10^-scale}.
   */
  public QueryParameters withDecimal(String name, BigInteger unscaled, int precision, int scale) {
    return set(current -> current.withDecimal(name, unscaled, precision, scale));
  }

  /** A copy with {@code name} set to a {@code DOUBLE}. */
  public QueryParameters withDouble(String name, double value) {
    return set(current -> current.withDouble(name, value));
  }

  /** A copy with {@code name} set to a {@code FLOAT}. */
  public QueryParameters withFloat(String name, float value) {
    return set(current -> current.withFloat(name, value));
  }

  /** A copy with {@code name} set to a {@code STRING}. */
  public QueryParameters withString(String name, String value) {
    return set(current -> current.withString(name, value));
  }

  /** A copy with {@code name} set to a {@code UUID}. */
  public QueryParameters withUuid(String name, UUID value) {
    return set(current -> current.withUuid(name, value));
  }

  /** A copy with {@code name} set to a copy of {@code value} as a {@code BLOB}. */
  public QueryParameters withBlob(String name, byte[] value) {
    return set(current -> current.withBlob(name, value));
  }

  /** A copy with {@code name} set to a {@code DATE}. */
  public QueryParameters withDate(String name, LocalDate value) {
    return set(current -> current.withDate(name, value));
  }

  /** A copy with {@code name} set to a {@code TIMESTAMP} (microseconds). */
  public QueryParameters withTimestamp(String name, LocalDateTime value) {
    return set(current -> current.withTimestamp(name, value));
  }

  /** A copy with {@code name} set to a {@code TIMESTAMP_SEC}. */
  public QueryParameters withTimestampSec(String name, LocalDateTime value) {
    return set(current -> current.withTimestampSec(name, value));
  }

  /** A copy with {@code name} set to a {@code TIMESTAMP_MS}. */
  public QueryParameters withTimestampMs(String name, LocalDateTime value) {
    return set(current -> current.withTimestampMs(name, value));
  }

  /** A copy with {@code name} set to a {@code TIMESTAMP_NS}. */
  public QueryParameters withTimestampNs(String name, LocalDateTime value) {
    return set(current -> current.withTimestampNs(name, value));
  }

  /** A copy with {@code name} set to a {@code TIMESTAMP_TZ}. */
  public QueryParameters withTimestampTz(String name, Instant value) {
    return set(current -> current.withTimestampTz(name, value));
  }

  /** A copy with {@code name} set to an {@code INTERVAL}. */
  public QueryParameters withInterval(String name, int months, int days, long micros) {
    return set(current -> current.withInterval(name, months, days, micros));
  }

  /**
   * A copy with {@code name} set to a list of {@code null}, {@code Boolean}, integer, floating,
   * {@code String} or nested list values.
   */
  public QueryParameters withList(String name, List<?> values) {
    return set(current -> current.withList(name, values));
  }

  /** Whether a value is set for {@code name}. */
  public boolean contains(String name) {
    return engine.contains(name);
  }

  /** The names with a value. */
  public Set<String> names() {
    return engine.names();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof QueryParameters that && engine.equals(that.engine);
  }

  @Override
  public int hashCode() {
    return engine.hashCode();
  }

  @Override
  public String toString() {
    return engine.toString();
  }

  private QueryParameters set(
      UnaryOperator<io.github.semyonsinchenko.ladybug4j.main.QueryParameters> change) {
    try {
      return new QueryParameters(change.apply(engine));
    } catch (IllegalArgumentException | NullPointerException invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
    }
  }
}
