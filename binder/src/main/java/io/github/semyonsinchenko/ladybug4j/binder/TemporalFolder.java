package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.PatternCache;
import io.github.semyonsinchenko.ladybug4j.function.kernel.TemporalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DatetimePattern;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * Folds the temporal functions through their kernel definitions, so a constant has the value and
 * the error of every execution tier. Arguments are non-null.
 */
final class TemporalFolder {

  private TemporalFolder() {}

  static BoundValue evaluate(
      ScalarImplementation implementation, List<BoundValue> arguments, LogicalType result) {
    ErrorSink errors = new ErrorSink();
    return switch (implementation) {
      case TEMPORAL_PART -> {
        int unit = unit(arguments);
        yield int32(
            arguments.get(1) instanceof BoundValue.DateValue date
                ? TemporalDefinitions.datePart(unit, date.days())
                : TemporalDefinitions.timestampPart(unit, micros(arguments.get(1))));
      }
      case TEMPORAL_SECOND_PART ->
          decimal(TemporalDefinitions.timestampSeconds(micros(arguments.get(0))), result);
      case INTERVAL_PART -> {
        int unit = unit(arguments);
        BoundValue.IntervalValue value = (BoundValue.IntervalValue) arguments.get(1);
        long word0 = IntervalMath.word0(value.months(), value.days());
        int part = TemporalDefinitions.intervalPart(unit, word0, value.micros(), errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.intervalPartFailure(unit, word0, value.micros());
        }
        yield int32(part);
      }
      case INTERVAL_SECOND_PART -> {
        BoundValue.IntervalValue value = (BoundValue.IntervalValue) arguments.get(0);
        yield decimal(
            TemporalDefinitions.intervalSeconds(
                IntervalMath.word0(value.months(), value.days()), value.micros()),
            result);
      }
      case TEMPORAL_TRUNC -> truncate(unit(arguments), arguments.get(1), result, errors);
      case LAST_DAY -> {
        boolean isDate = arguments.get(0) instanceof BoundValue.DateValue;
        int date = isDate ? ((BoundValue.DateValue) arguments.get(0)).days() : 0;
        long value = isDate ? 0 : micros(arguments.get(0));
        int days =
            isDate
                ? TemporalDefinitions.lastDayOfDate(date, errors)
                : TemporalDefinitions.lastDayOfTimestamp(value, errors);
        if (errors.takeFailure()) {
          throw isDate
              ? TemporalDefinitions.lastDayOfDateFailure(date)
              : TemporalDefinitions.lastDayOfTimestampFailure(value);
        }
        yield new BoundValue.DateValue(days);
      }
      case MAKE_DATE -> {
        long year = integer(arguments.get(0));
        long month = integer(arguments.get(1));
        long day = integer(arguments.get(2));
        int days = TemporalDefinitions.makeDate(year, month, day, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.makeDateFailure(year, month, day);
        }
        yield new BoundValue.DateValue(days);
      }
      case FROM_EPOCH -> {
        int unit = unit(arguments);
        long value = integer(arguments.get(1));
        long micros = TemporalDefinitions.fromEpoch(unit, value, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.fromEpochFailure(unit, value);
        }
        yield new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, micros);
      }
      case TO_EPOCH ->
          new BoundValue.IntegerValue(
              LogicalTypeId.INT64,
              TemporalDefinitions.toEpoch(unit(arguments), micros(arguments.get(1))));
      case UNIX_DATE ->
          new BoundValue.IntegerValue(
              LogicalTypeId.INT64,
              TemporalDefinitions.dateToEpochDay(((BoundValue.DateValue) arguments.get(0)).days()));
      case DATE_FROM_UNIX_DATE -> {
        long value = integer(arguments.get(0));
        int days = TemporalDefinitions.dateFromEpochDay(value, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.dateFromEpochDayFailure(value);
        }
        yield new BoundValue.DateValue(days);
      }
      case INTERVAL_OF -> {
        int unit = unit(arguments);
        long value = integer(arguments.get(1));
        long word0 = TemporalDefinitions.intervalOfLow(unit, value);
        long micros = TemporalDefinitions.intervalOfHigh(unit, value, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.intervalOfHighFailure(unit, value);
        }
        yield new BoundValue.IntervalValue(
            IntervalMath.months(word0), IntervalMath.days(word0), micros);
      }
      case TIME_BUCKET -> {
        BoundValue.IntervalValue width = (BoundValue.IntervalValue) arguments.get(0);
        long word0 = IntervalMath.word0(width.months(), width.days());
        if (arguments.get(1) instanceof BoundValue.DateValue date) {
          int days = TemporalDefinitions.timeBucketDate(word0, width.micros(), date.days(), errors);
          if (errors.takeFailure()) {
            throw TemporalDefinitions.timeBucketDateFailure(word0, width.micros(), date.days());
          }
          yield new BoundValue.DateValue(days);
        }
        long value = micros(arguments.get(1));
        long bucket = TemporalDefinitions.timeBucket(word0, width.micros(), value, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.timeBucketFailure(word0, width.micros(), value);
        }
        yield new BoundValue.TimestampValue(result.id(), bucket);
      }
      case INSTANT_TRUNC -> {
        int unit = unit(arguments);
        long zone = integer(arguments.get(1));
        long value = micros(arguments.get(2));
        long truncated = TemporalDefinitions.truncateInstant(unit, zone, value, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.truncateInstantFailure(unit, zone, value);
        }
        yield new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, truncated);
      }
      case IS_NOT_FINITE ->
          new BoundValue.BooleanValue(
              TemporalDefinitions.isNotFinite(((BoundValue.DoubleValue) arguments.get(0)).value()));
      case FROM_EPOCH_SECONDS -> {
        double seconds = ((BoundValue.DoubleValue) arguments.get(0)).value();
        long micros = TemporalDefinitions.fromEpochSeconds(seconds, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.fromEpochSecondsFailure(seconds);
        }
        yield new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, micros);
      }
      case INSTANT_TO_LOCAL, LOCAL_TO_INSTANT -> {
        long zone = integer(arguments.get(0));
        long value = micros(arguments.get(1));
        boolean toLocal = implementation == ScalarImplementation.INSTANT_TO_LOCAL;
        long converted =
            toLocal
                ? TemporalDefinitions.instantToLocal(zone, value, errors)
                : TemporalDefinitions.localToInstant(zone, value, errors);
        if (errors.takeFailure()) {
          throw toLocal
              ? TemporalDefinitions.instantToLocalFailure(zone, value)
              : TemporalDefinitions.localToInstantFailure(zone, value);
        }
        yield new BoundValue.TimestampValue(result.id(), converted);
      }
      case INSTANT_ADD_INTERVAL, INSTANT_SUBTRACT_INTERVAL -> {
        long zone = integer(arguments.get(0));
        long value = micros(arguments.get(1));
        BoundValue.IntervalValue step = (BoundValue.IntervalValue) arguments.get(2);
        long word0 = IntervalMath.word0(step.months(), step.days());
        boolean add = implementation == ScalarImplementation.INSTANT_ADD_INTERVAL;
        long moved =
            add
                ? TemporalDefinitions.instantAddInterval(zone, value, word0, step.micros(), errors)
                : TemporalDefinitions.instantSubtractInterval(
                    zone, value, word0, step.micros(), errors);
        if (errors.takeFailure()) {
          throw add
              ? TemporalDefinitions.instantAddIntervalFailure(zone, value, word0, step.micros())
              : TemporalDefinitions.instantSubtractIntervalFailure(
                  zone, value, word0, step.micros());
        }
        yield new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, moved);
      }
      case ZONE_HANDLE -> {
        byte[] text = text(arguments.get(0));
        MemorySegment segment = DatetimePattern.planText(text);
        long zone = TemporalDefinitions.zoneHandle(segment, 0, text.length, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.zoneHandleFailure(segment, 0, text.length);
        }
        yield new BoundValue.IntegerValue(LogicalTypeId.INT64, zone);
      }
      case MONTHS_BETWEEN ->
          new BoundValue.DoubleValue(
              TemporalDefinitions.monthsBetween(
                  micros(arguments.get(0)),
                  micros(arguments.get(1)),
                  ((BoundValue.BooleanValue) arguments.get(2)).value()));
      case NEXT_DAY -> {
        int days = ((BoundValue.DateValue) arguments.get(0)).days();
        byte[] text = text(arguments.get(1));
        MemorySegment segment = DatetimePattern.planText(text);
        int next = TemporalDefinitions.nextDay(days, segment, 0, text.length, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.nextDayFailure(days, segment, 0, text.length);
        }
        yield new BoundValue.DateValue(next);
      }
      case MAKE_TIMESTAMP -> {
        long[] fields = new long[5];
        for (int i = 0; i < fields.length; i++) {
          fields[i] = integer(arguments.get(i));
        }
        double seconds = ((BoundValue.DoubleValue) arguments.get(5)).value();
        long zone = integer(arguments.get(6));
        long instant =
            TemporalDefinitions.makeTimestamp(
                fields[0], fields[1], fields[2], fields[3], fields[4], seconds, zone, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.makeTimestampFailure(
              fields[0], fields[1], fields[2], fields[3], fields[4], seconds, zone);
        }
        yield new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, instant);
      }
      case PARSE_DATE_DEFAULT -> {
        byte[] text = text(arguments.get(0));
        MemorySegment segment = DatetimePattern.planText(text);
        int days = TemporalDefinitions.parseDateDefault(segment, 0, text.length, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.parseDateDefaultFailure(segment, 0, text.length);
        }
        yield new BoundValue.DateValue(days);
      }
      case PARSE_INSTANT_DEFAULT -> {
        byte[] text = text(arguments.get(0));
        long zone = integer(arguments.get(1));
        MemorySegment segment = DatetimePattern.planText(text);
        long micros =
            TemporalDefinitions.parseInstantDefault(segment, 0, text.length, zone, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.parseInstantDefaultFailure(segment, 0, text.length, zone);
        }
        yield new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, micros);
      }
      case PARSE_TIMESTAMP_TEXT -> {
        byte[] text = text(arguments.get(0));
        MemorySegment segment = DatetimePattern.planText(text);
        long micros = TemporalDefinitions.parseTimestampText(segment, 0, text.length, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.parseTimestampTextFailure(segment, 0, text.length);
        }
        yield new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, micros);
      }
      case PARSE_DATE_PATTERN, PARSE_INSTANT_PATTERN -> {
        byte[] text = text(arguments.get(0));
        byte[] pattern = text(arguments.get(1));
        long zone = integer(arguments.get(2));
        MemorySegment textSegment = DatetimePattern.planText(text);
        MemorySegment patternSegment = DatetimePattern.planText(pattern);
        PatternCache patterns = new PatternCache();
        if (implementation == ScalarImplementation.PARSE_DATE_PATTERN) {
          int days =
              TemporalDefinitions.parseDatePattern(
                  textSegment,
                  0,
                  text.length,
                  patternSegment,
                  0,
                  pattern.length,
                  zone,
                  patterns,
                  errors);
          if (errors.takeFailure()) {
            throw TemporalDefinitions.parseDatePatternFailure(
                textSegment, 0, text.length, patternSegment, 0, pattern.length, zone, patterns);
          }
          yield new BoundValue.DateValue(days);
        }
        long micros =
            TemporalDefinitions.parseInstantPattern(
                textSegment,
                0,
                text.length,
                patternSegment,
                0,
                pattern.length,
                zone,
                patterns,
                errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.parseInstantPatternFailure(
              textSegment, 0, text.length, patternSegment, 0, pattern.length, zone, patterns);
        }
        yield new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, micros);
      }
      case TEXT_TO_INTERVAL -> {
        byte[] text = text(arguments.get(0));
        MemorySegment segment = DatetimePattern.planText(text);
        PatternCache patterns = new PatternCache();
        long word0 = TemporalDefinitions.textToIntervalLow(segment, 0, text.length, patterns);
        long micros =
            TemporalDefinitions.textToIntervalHigh(segment, 0, text.length, patterns, errors);
        if (errors.takeFailure()) {
          throw TemporalDefinitions.textToIntervalHighFailure(segment, 0, text.length, patterns);
        }
        yield new BoundValue.IntervalValue(
            IntervalMath.months(word0), IntervalMath.days(word0), micros);
      }
      case UNIMPLEMENTED,
          PLUGIN,
          EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          AND,
          NOT,
          OR,
          IS_NOT_NULL,
          IS_NULL,
          CONTAINS,
          STARTS_WITH,
          ENDS_WITH,
          LOWER,
          UPPER,
          INITCAP,
          TRIM,
          LTRIM,
          RTRIM,
          REPEAT,
          REPLACE,
          LPAD,
          RPAD,
          SUBSTRING,
          LEFT,
          RIGHT,
          REVERSE,
          STRING_EXTRACT,
          STRING_LIST_EXTRACT,
          STRING_SIZE,
          SPLIT_PART,
          BLOB_TO_TEXT,
          TEXT_TO_BLOB,
          UUID_TO_TEXT,
          CAST_TO_STRING,
          DECIMAL_TO_TEXT,
          DATE_TO_TEXT,
          TIMESTAMP_TO_TEXT,
          TIMESTAMP_TZ_TO_TEXT,
          TIMESTAMP_NS_TO_TEXT,
          TIMESTAMP_MS_TO_TEXT,
          TIMESTAMP_SEC_TO_TEXT,
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_EXTRACT,
          REGEXP_EXTRACT_ALL,
          REGEXP_SPLIT_TO_ARRAY,
          CONCAT,
          CONCAT_WS,
          STRING_SPLIT,
          LEVENSHTEIN,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          COLLECT,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          LIST_SORT,
          LIST_REVERSE_SORT,
          LIST_DISTINCT,
          LIST_UNIQUE,
          LIST_ANY_VALUE,
          LIST_HAS_ALL,
          LIST_HAS_ANY,
          LIST_MIN,
          LIST_MAX,
          LIST_SUM,
          LIST_PRODUCT,
          LIST_TO_STRING,
          LIST_REDUCE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES,
          ADD,
          SUBTRACT,
          MULTIPLY,
          DIVIDE,
          MODULO,
          NEGATE,
          CAST_TO_INT64,
          CAST_TO_INT32,
          CAST_TO_INT16,
          CAST_TO_INT8,
          CAST_TO_UINT64,
          CAST_TO_UINT32,
          CAST_TO_UINT16,
          CAST_TO_UINT8,
          POWER,
          ABS,
          FLOOR,
          CEIL,
          DECIMAL_FLOOR,
          DECIMAL_CEIL,
          ROUND,
          SIGN,
          SQRT,
          CBRT,
          LN,
          LOG10,
          LOG2,
          SIN,
          COS,
          TAN,
          COT,
          ASIN,
          ACOS,
          ATAN,
          ATAN2,
          DEGREES,
          RADIANS,
          EVEN,
          GAMMA,
          LGAMMA,
          FACTORIAL,
          PI,
          BITWISE_AND,
          BITWISE_OR,
          BITWISE_XOR,
          BITSHIFT_LEFT,
          BITSHIFT_RIGHT,
          XOR,
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
          CAST_TO_BOOL,
          CAST_TO_DECIMAL,
          DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DECIMAL_MULTIPLY,
          DECIMAL_UPSCALE,
          DECIMAL_DOWNSCALE,
          CAST_FROM_DECIMAL,
          DECIMAL_EQUALS,
          DECIMAL_NOT_EQUALS,
          DECIMAL_LESS_THAN,
          DECIMAL_LESS_THAN_EQUALS,
          DECIMAL_GREATER_THAN,
          DECIMAL_GREATER_THAN_EQUALS,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          CAST_TO_DATE,
          CAST_TO_TIMESTAMP,
          CAST_TO_TIMESTAMP_SEC,
          CAST_TO_TIMESTAMP_MS,
          CAST_TO_TIMESTAMP_NS,
          CAST_TO_TIMESTAMP_TZ,
          DATE_DIFF,
          TIMESTAMP_DIFF,
          DAY_NAME,
          MONTH_NAME,
          INTERVAL_TO_TEXT,
          FORMAT_LOCAL,
          FORMAT_INSTANT,
          OFFSET,
          PROPERTIES_PACK ->
          throw new IllegalStateException(implementation + " is not folded here");
    };
  }

  /** {@code DATE + INT64}, {@code INT64 + DATE} or {@code DATE - INT64}. */
  static BoundValue dateDays(ScalarImplementation operator, BoundValue left, BoundValue right) {
    ErrorSink errors = new ErrorSink();
    boolean dateFirst = left instanceof BoundValue.DateValue;
    int date = ((BoundValue.DateValue) (dateFirst ? left : right)).days();
    long delta = integer(dateFirst ? right : left);
    boolean add = operator == ScalarImplementation.ADD;
    int days =
        add
            ? TemporalDefinitions.addDateDays(date, delta, errors)
            : TemporalDefinitions.subtractDateDays(date, delta, errors);
    if (errors.takeFailure()) {
      FunctionValueException failure =
          add
              ? TemporalDefinitions.addDateDaysFailure(date, delta)
              : TemporalDefinitions.subtractDateDaysFailure(date, delta);
      throw failure;
    }
    return new BoundValue.DateValue(days);
  }

  private static BoundValue truncate(
      int unit, BoundValue value, LogicalType result, ErrorSink errors) {
    if (value instanceof BoundValue.DateValue date) {
      int days = TemporalDefinitions.truncateDate(unit, date.days(), errors);
      if (errors.takeFailure()) {
        throw TemporalDefinitions.truncateDateFailure(unit, date.days());
      }
      return new BoundValue.DateValue(days);
    }
    long micros = micros(value);
    long truncated = TemporalDefinitions.truncateTimestamp(unit, micros, errors);
    if (errors.takeFailure()) {
      throw TemporalDefinitions.truncateTimestampFailure(unit, micros);
    }
    return new BoundValue.TimestampValue(result.id(), truncated);
  }

  private static byte[] text(BoundValue value) {
    return ((BoundValue.StringValue) value).value().copyBytes();
  }

  private static int unit(List<BoundValue> arguments) {
    return (int) integer(arguments.get(0));
  }

  private static long integer(BoundValue value) {
    return ((BoundValue.IntegerValue) value).value();
  }

  private static long micros(BoundValue value) {
    return ((BoundValue.TimestampValue) value).value();
  }

  private static BoundValue int32(int value) {
    return new BoundValue.IntegerValue(LogicalTypeId.INT32, value);
  }

  private static BoundValue decimal(int scaled, LogicalType type) {
    return new BoundValue.DecimalValue(scaled, scaled >> 31, type);
  }
}
