package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.kernel.CastDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.TimestampDefinitions;

/**
 * One cast among {@code DATE} and the timestamp types through the {@link TimestampDefinitions}
 * definitions, for bind-time folding of a constant (change 124). A {@code DATE} value is its day
 * count widened to {@code long}; a timestamp value its count in the type's unit.
 */
public final class TimestampScalars {

  /** The unit a temporal type counts in; {@code TIMESTAMP} and {@code TIMESTAMP_TZ} share µs. */
  private enum Unit {
    DATE,
    MICROS,
    SECONDS,
    MILLIS,
    NANOS
  }

  private TimestampScalars() {}

  /**
   * The cast of {@code value} from {@code source} to {@code target}, both {@code DATE} or a
   * timestamp type.
   *
   * @throws FunctionValueException with native's checked multiplication message when a conversion
   *     step leaves the {@code INT64} range (beyond native, which wraps; design I3)
   * @throws IllegalArgumentException when a type is not temporal
   */
  public static long cast(LogicalTypeId source, LogicalTypeId target, long value) {
    Unit from = unit(source);
    Unit to = unit(target);
    ErrorSink errors = new ErrorSink();
    long result =
        switch (from) {
          case DATE -> fromDate(Math.toIntExact(value), to, errors);
          case MICROS -> fromMicros(value, to, errors);
          case SECONDS -> fromSeconds(value, to, errors);
          case MILLIS -> fromMillis(value, to, errors);
          case NANOS -> fromNanos(value, to);
        };
    if (errors.takeFailure()) {
      throw failure(from, to, value);
    }
    return result;
  }

  private static long fromDate(int days, Unit to, ErrorSink errors) {
    return switch (to) {
      case DATE -> days;
      case MICROS -> TimestampDefinitions.castDateToMicros(days, errors);
      case SECONDS -> TimestampDefinitions.castDateToSeconds(days, errors);
      case MILLIS -> TimestampDefinitions.castDateToMillis(days, errors);
      case NANOS -> TimestampDefinitions.castDateToNanos(days, errors);
    };
  }

  private static long fromMicros(long micros, Unit to, ErrorSink errors) {
    return switch (to) {
      case DATE -> TimestampDefinitions.castMicrosToDate(micros);
      case MICROS -> CastDefinitions.castInt64ToInt64(micros);
      case SECONDS -> TimestampDefinitions.castMicrosToSeconds(micros);
      case MILLIS -> TimestampDefinitions.castMicrosToMillis(micros);
      case NANOS -> TimestampDefinitions.castMicrosToNanos(micros, errors);
    };
  }

  private static long fromSeconds(long seconds, Unit to, ErrorSink errors) {
    return switch (to) {
      case DATE -> TimestampDefinitions.castSecondsToDate(seconds, errors);
      case MICROS -> TimestampDefinitions.castSecondsToMicros(seconds, errors);
      case SECONDS -> seconds;
      case MILLIS -> TimestampDefinitions.castSecondsToMillis(seconds, errors);
      case NANOS -> TimestampDefinitions.castSecondsToNanos(seconds, errors);
    };
  }

  private static long fromMillis(long millis, Unit to, ErrorSink errors) {
    return switch (to) {
      case DATE -> TimestampDefinitions.castMillisToDate(millis, errors);
      case MICROS -> TimestampDefinitions.castMillisToMicros(millis, errors);
      case SECONDS -> TimestampDefinitions.castMillisToSeconds(millis, errors);
      case MILLIS -> millis;
      case NANOS -> TimestampDefinitions.castMillisToNanos(millis, errors);
    };
  }

  private static long fromNanos(long nanos, Unit to) {
    return switch (to) {
      case DATE -> TimestampDefinitions.castNanosToDate(nanos);
      case MICROS -> TimestampDefinitions.castNanosToMicros(nanos);
      case SECONDS -> TimestampDefinitions.castNanosToSeconds(nanos);
      case MILLIS -> TimestampDefinitions.castNanosToMillis(nanos);
      case NANOS -> nanos;
    };
  }

  /** The failure of a fallible cast, from the definition's failure method. */
  private static FunctionValueException failure(Unit from, Unit to, long value) {
    return switch (from) {
      case DATE -> {
        int days = Math.toIntExact(value);
        yield switch (to) {
          case MICROS -> TimestampDefinitions.castDateToMicrosFailure(days);
          case SECONDS -> TimestampDefinitions.castDateToSecondsFailure(days);
          case MILLIS -> TimestampDefinitions.castDateToMillisFailure(days);
          case NANOS -> TimestampDefinitions.castDateToNanosFailure(days);
          case DATE -> throw new IllegalStateException("an identity cast cannot fail");
        };
      }
      case MICROS -> TimestampDefinitions.castMicrosToNanosFailure(value);
      case SECONDS ->
          switch (to) {
            case DATE -> TimestampDefinitions.castSecondsToDateFailure(value);
            case MICROS -> TimestampDefinitions.castSecondsToMicrosFailure(value);
            case MILLIS -> TimestampDefinitions.castSecondsToMillisFailure(value);
            case NANOS -> TimestampDefinitions.castSecondsToNanosFailure(value);
            case SECONDS -> throw new IllegalStateException("an identity cast cannot fail");
          };
      case MILLIS ->
          switch (to) {
            case DATE -> TimestampDefinitions.castMillisToDateFailure(value);
            case MICROS -> TimestampDefinitions.castMillisToMicrosFailure(value);
            case SECONDS -> TimestampDefinitions.castMillisToSecondsFailure(value);
            case NANOS -> TimestampDefinitions.castMillisToNanosFailure(value);
            case MILLIS -> throw new IllegalStateException("an identity cast cannot fail");
          };
      case NANOS -> throw new IllegalStateException("a cast from TIMESTAMP_NS cannot fail");
    };
  }

  private static Unit unit(LogicalTypeId type) {
    if (type == LogicalTypeId.DATE) {
      return Unit.DATE;
    }
    if (type == LogicalTypeId.TIMESTAMP || type == LogicalTypeId.TIMESTAMP_TZ) {
      return Unit.MICROS;
    }
    if (type == LogicalTypeId.TIMESTAMP_SEC) {
      return Unit.SECONDS;
    }
    if (type == LogicalTypeId.TIMESTAMP_MS) {
      return Unit.MILLIS;
    }
    if (type == LogicalTypeId.TIMESTAMP_NS) {
      return Unit.NANOS;
    }
    throw new IllegalArgumentException(type + " is not a temporal type");
  }
}
