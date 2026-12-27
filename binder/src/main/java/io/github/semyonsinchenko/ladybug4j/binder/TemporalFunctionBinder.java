package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TemporalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DatetimePattern;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Month;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Binds the temporal functions. A unit is resolved here from its constant and becomes a typed
 * {@code INT32} literal argument of an internal kernel function, so no tier parses it per row. The
 * call keeps the name the query wrote.
 */
final class TemporalFunctionBinder {

  private static final Set<String> NAMES =
      Set.of(
          "DATE_PART",
          "DATEPART",
          "YEAR",
          "QUARTER",
          "MONTH",
          "DAY",
          "DAYOFMONTH",
          "DAYOFWEEK",
          "WEEKDAY",
          "DAYOFYEAR",
          "WEEKOFYEAR",
          "HOUR",
          "MINUTE",
          "SECOND",
          "CENTURY",
          "DATE_TRUNC",
          "DATETRUNC",
          "LAST_DAY",
          "MAKE_DATE",
          "EPOCH_MS",
          "TIMESTAMP_MILLIS",
          "TIMESTAMP_SECONDS",
          "TIMESTAMP_MICROS",
          "TO_EPOCH_MS",
          "UNIX_MILLIS",
          "UNIX_SECONDS",
          "UNIX_MICROS",
          "UNIX_DATE",
          "DATE_FROM_UNIX_DATE",
          "TO_YEARS",
          "TO_MONTHS",
          "TO_DAYS",
          "TO_HOURS",
          "TO_MINUTES",
          "TO_SECONDS",
          "TO_MILLISECONDS",
          "TO_MICROSECONDS",
          "GREATEST",
          "LEAST",
          "TIME_BUCKET",
          "CURRENT_DATE",
          "CURRENT_TIMESTAMP",
          "CURRENT_TIMEZONE",
          "FROM_UTC_TIMESTAMP",
          "TO_UTC_TIMESTAMP",
          "CONVERT_TIMEZONE",
          "DAYNAME",
          "MONTHNAME",
          "DATE_FORMAT",
          "TO_DATE",
          "TO_TIMESTAMP");

  private static final LogicalType INT32 = LogicalType.of(LogicalTypeId.INT32);
  private static final LogicalType INT64 = LogicalType.of(LogicalTypeId.INT64);
  private static final LogicalType DATE = LogicalType.of(LogicalTypeId.DATE);
  private static final LogicalType TIMESTAMP = LogicalType.of(LogicalTypeId.TIMESTAMP);
  private static final LogicalType TIMESTAMP_TZ = LogicalType.of(LogicalTypeId.TIMESTAMP_TZ);
  private static final LogicalType SECONDS = LogicalType.decimal(8, 6);

  private final ExpressionBinder binder;
  private final BindingState state;

  TemporalFunctionBinder(ExpressionBinder binder, BindingState state) {
    this.binder = binder;
    this.state = state;
  }

  static boolean handles(String name) {
    return NAMES.contains(name);
  }

  BoundExpression bind(String name, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    return switch (name) {
      case "DATE_PART", "DATEPART" -> bindPart(name, parsed, args);
      case "YEAR" -> accessor(name, TemporalMath.YEAR, parsed, args);
      case "QUARTER" -> accessor(name, TemporalMath.QUARTER, parsed, args);
      case "MONTH" -> accessor(name, TemporalMath.MONTH, parsed, args);
      case "DAY", "DAYOFMONTH" -> accessor(name, TemporalMath.DAY, parsed, args);
      case "DAYOFWEEK" -> accessor(name, TemporalMath.DAY_OF_WEEK, parsed, args);
      case "WEEKDAY" -> accessor(name, TemporalMath.WEEKDAY, parsed, args);
      case "DAYOFYEAR" -> accessor(name, TemporalMath.DAY_OF_YEAR, parsed, args);
      case "WEEKOFYEAR" -> accessor(name, TemporalMath.WEEK, parsed, args);
      case "HOUR" -> accessor(name, TemporalMath.HOUR, parsed, args);
      case "MINUTE" -> accessor(name, TemporalMath.MINUTE, parsed, args);
      case "SECOND" -> accessor(name, TemporalMath.SECOND, parsed, args);
      case "CENTURY" -> accessor(name, TemporalMath.CENTURY, parsed, args);
      case "DATE_TRUNC", "DATETRUNC" -> bindTrunc(name, parsed, args);
      case "LAST_DAY" -> {
        require(name, parsed, args, 1);
        yield call(
            name,
            "_LAST_DAY",
            List.of(dateOrTimestamp(name, args.get(0), parsed)),
            DATE,
            parsed,
            args);
      }
      case "MAKE_DATE" -> {
        require(name, parsed, args, 3);
        List<BoundExpression> fields = new ArrayList<>();
        for (BoundExpression argument : args) {
          fields.add(binder.implicitCast(argument, INT64));
        }
        yield call(name, "_MAKE_DATE", fields, DATE, parsed, args);
      }
      case "EPOCH_MS", "TIMESTAMP_MILLIS" ->
          fromEpoch(name, TemporalMath.EPOCH_MILLIS, parsed, args);
      case "TIMESTAMP_SECONDS" -> fromEpoch(name, TemporalMath.EPOCH_SECONDS, parsed, args);
      case "TIMESTAMP_MICROS" -> fromEpoch(name, TemporalMath.EPOCH_MICROS, parsed, args);
      case "TO_EPOCH_MS", "UNIX_MILLIS" -> toEpoch(name, TemporalMath.EPOCH_MILLIS, parsed, args);
      case "UNIX_SECONDS" -> toEpoch(name, TemporalMath.EPOCH_SECONDS, parsed, args);
      case "UNIX_MICROS" -> toEpoch(name, TemporalMath.EPOCH_MICROS, parsed, args);
      case "UNIX_DATE" -> {
        require(name, parsed, args, 1);
        yield call(
            name,
            "_UNIX_DATE",
            List.of(binder.implicitCast(args.get(0), DATE)),
            INT64,
            parsed,
            args);
      }
      case "DATE_FROM_UNIX_DATE" -> {
        require(name, parsed, args, 1);
        yield call(
            name,
            "_DATE_FROM_UNIX_DATE",
            List.of(binder.implicitCast(args.get(0), INT64)),
            DATE,
            parsed,
            args);
      }
      case "TO_YEARS" -> intervalOf(name, TemporalMath.YEAR, parsed, args);
      case "TO_MONTHS" -> intervalOf(name, TemporalMath.MONTH, parsed, args);
      case "TO_DAYS" -> intervalOf(name, TemporalMath.DAY, parsed, args);
      case "TO_HOURS" -> intervalOf(name, TemporalMath.HOUR, parsed, args);
      case "TO_MINUTES" -> intervalOf(name, TemporalMath.MINUTE, parsed, args);
      case "TO_SECONDS" -> intervalOf(name, TemporalMath.SECOND, parsed, args);
      case "TO_MILLISECONDS" -> intervalOf(name, TemporalMath.MILLISECOND, parsed, args);
      case "TO_MICROSECONDS" -> intervalOf(name, TemporalMath.MICROSECOND, parsed, args);
      case "GREATEST" ->
          binder.bindExtremum(ExpressionType.GREATER_THAN_EQUALS, name, args, parsed);
      case "LEAST" -> binder.bindExtremum(ExpressionType.LESS_THAN_EQUALS, name, args, parsed);
      case "TIME_BUCKET" -> bindTimeBucket(name, parsed, args);
      case "CURRENT_DATE" -> {
        require(name, parsed, args, 0);
        long local = TemporalMath.instantToLocal(state.timeZone, state.currentMicros());
        yield binder
            .literal(
                new BoundValue.DateValue((int) Math.floorDiv(local, TemporalMath.MICROS_PER_DAY)),
                DATE,
                parsed.span())
            .withAlias(name + "()");
      }
      case "CURRENT_TIMESTAMP" -> {
        require(name, parsed, args, 0);
        yield binder
            .literal(
                new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, state.currentMicros()),
                TIMESTAMP_TZ,
                parsed.span())
            .withAlias(name + "()");
      }
      case "CURRENT_TIMEZONE" -> {
        require(name, parsed, args, 0);
        yield binder
            .literal(
                new BoundValue.StringValue(state.constants.encode(state.timeZoneId)),
                LogicalType.STRING,
                parsed.span())
            .withAlias(name + "()");
      }
      case "FROM_UTC_TIMESTAMP" -> shiftUtc(name, "_INSTANT_TO_LOCAL", parsed, args);
      case "TO_UTC_TIMESTAMP" -> shiftUtc(name, "_LOCAL_TO_INSTANT", parsed, args);
      case "CONVERT_TIMEZONE" -> convertTimezone(name, parsed, args);
      case "DAYNAME" -> calendarName(name, "_DAY_NAME", true, parsed, args);
      case "MONTHNAME" -> calendarName(name, "_MONTH_NAME", false, parsed, args);
      case "DATE_FORMAT" -> dateFormat(name, parsed, args);
      case "TO_DATE" -> toDate(name, parsed, args);
      case "TO_TIMESTAMP" -> toTimestamp(name, parsed, args);
      default -> throw new IllegalStateException("no temporal binder for " + name);
    };
  }

  private BoundExpression bindPart(
      String name, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    require(name, parsed, args, 2);
    String text = constantUnit(name, args.get(0), parsed);
    BoundExpression value = args.get(1);
    if (value.type().id() == LogicalTypeId.INTERVAL) {
      int unit = TemporalMath.intervalPartUnit(text);
      rejectUnit(unit, text, value, parsed);
      return unit == TemporalMath.SECOND
          ? call(name, "_INTERVAL_SECOND_PART", List.of(value), SECONDS, parsed, args)
          : call(
              name,
              "_INTERVAL_PART",
              List.of(unitLiteral(unit, parsed), value),
              INT32,
              parsed,
              args);
    }
    int unit = TemporalMath.partUnit(text);
    rejectUnit(unit, text, value, parsed);
    if (unit == TemporalMath.SECOND) {
      return call(
          name,
          "_TEMPORAL_SECOND_PART",
          List.of(binder.implicitCast(value, TIMESTAMP)),
          SECONDS,
          parsed,
          args);
    }
    return part(name, unit, value, parsed, args);
  }

  private BoundExpression accessor(
      String name, int unit, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    require(name, parsed, args, 1);
    return part(name, unit, args.get(0), parsed, args);
  }

  private BoundExpression part(
      String name,
      int unit,
      BoundExpression value,
      ParsedFunctionExpression parsed,
      List<BoundExpression> args) {
    return call(
        name,
        "_TEMPORAL_PART",
        List.of(unitLiteral(unit, parsed), dateOrTimestamp(name, value, parsed)),
        INT32,
        parsed,
        args);
  }

  private BoundExpression bindTrunc(
      String name, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    require(name, parsed, args, 2);
    String text = constantUnit(name, args.get(0), parsed);
    int unit = TemporalMath.truncUnit(text);
    if (args.get(1).type().id() == LogicalTypeId.TIMESTAMP_TZ) {
      rejectUnit(unit, text, args.get(1), parsed);
      return call(
          name,
          "_INSTANT_TRUNC",
          List.of(
              unitLiteral(unit, parsed),
              binder.literal(
                  new BoundValue.IntegerValue(LogicalTypeId.INT64, state.timeZone),
                  INT64,
                  parsed.span()),
              args.get(1)),
          TIMESTAMP_TZ,
          parsed,
          args);
    }
    BoundExpression value = dateOrTimestamp(name, args.get(1), parsed);
    rejectUnit(unit, text, value, parsed);
    return call(
        name,
        "_TEMPORAL_TRUNC",
        List.of(unitLiteral(unit, parsed), value),
        value.type(),
        parsed,
        args);
  }

  /**
   * Spark's {@code from_utc_timestamp} and {@code to_utc_timestamp}: they shift the stored instant
   * by the offset of a constant zone, independently of the session zone. A wall-clock argument
   * first converts to an instant through the session zone.
   */
  private BoundExpression shiftUtc(
      String name, String kernel, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    require(name, parsed, args, 2);
    BoundExpression zone = zoneLiteral(name, args.get(1), parsed);
    return call(
        name,
        kernel,
        List.of(zone, instant(name, args.get(0), parsed)),
        TIMESTAMP_TZ,
        parsed,
        args);
  }

  /** Spark's {@code convert_timezone([source,] target, x)}, which returns wall-clock time. */
  private BoundExpression convertTimezone(
      String name, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    if (args.size() != 2 && args.size() != 3) {
      throw mismatch(name, args, parsed);
    }
    boolean hasSource = args.size() == 3;
    BoundExpression source =
        hasSource
            ? zoneLiteral(name, args.get(0), parsed)
            : binder.literal(
                new BoundValue.IntegerValue(LogicalTypeId.INT64, state.timeZone),
                INT64,
                parsed.span());
    BoundExpression target = zoneLiteral(name, args.get(hasSource ? 1 : 0), parsed);
    BoundExpression value = args.getLast();
    LogicalTypeId id = value.type().id();
    if (id != LogicalTypeId.ANY && id != LogicalTypeId.DATE && !TimestampText.isTimestamp(id)) {
      throw mismatch(name, List.of(value), parsed);
    }
    BoundExpression wallClock =
        id == LogicalTypeId.TIMESTAMP_TZ
            ? binder.forceCast(value, TIMESTAMP)
            : binder.implicitCast(value, TIMESTAMP);
    BoundExpression instant =
        call(name, "_LOCAL_TO_INSTANT", List.of(source, wallClock), TIMESTAMP_TZ, parsed, args);
    return call(name, "_INSTANT_TO_LOCAL", List.of(target, instant), TIMESTAMP, parsed, args);
  }

  /** The handle of a constant zone name, as an {@code INT64} literal. */
  private LiteralExpression zoneLiteral(
      String name, BoundExpression zone, ParsedFunctionExpression parsed) {
    if (!(zone instanceof LiteralExpression literal)
        || !(literal.value() instanceof BoundValue.StringValue text)) {
      throw new BinderException(
          ExpressionBinder.BINDER + name + " requires a constant time zone.", parsed.span());
    }
    String id = new String(text.value().copyBytes(), StandardCharsets.UTF_8);
    try {
      return binder.literal(
          new BoundValue.IntegerValue(LogicalTypeId.INT64, TimeZones.resolve(id)),
          INT64,
          parsed.span());
    } catch (DateTimeException invalid) {
      throw new BinderException(
          ExpressionBinder.BINDER + "Invalid time zone: " + id + ".", parsed.span());
    }
  }

  /** {@code dayname} or {@code monthname}; a constant argument folds to its text here. */
  private BoundExpression calendarName(
      String name,
      String kernel,
      boolean day,
      ParsedFunctionExpression parsed,
      List<BoundExpression> args) {
    require(name, parsed, args, 1);
    BoundExpression value = dateOrTimestamp(name, args.get(0), parsed);
    if (value instanceof LiteralExpression literal) {
      if (literal.value() instanceof BoundValue.NullValue) {
        return nullText(name, args, parsed);
      }
      int days =
          literal.value() instanceof BoundValue.DateValue date
              ? date.days()
              : TemporalMath.dateOfMicros(((BoundValue.TimestampValue) literal.value()).value());
      String full =
          day
              ? DayOfWeek.of(TemporalMath.dayOfWeekIso(days))
                  .getDisplayName(TextStyle.SHORT, Locale.US)
              : Month.of(TemporalMath.month(days)).getDisplayName(TextStyle.SHORT, Locale.US);
      return textLiteral(full, name, args, parsed);
    }
    return call(name, kernel, List.of(value), LogicalType.STRING, parsed, args);
  }

  /** Spark's {@code date_format}: a constant pattern is checked here, and constants fold. */
  private BoundExpression dateFormat(
      String name, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    require(name, parsed, args, 2);
    BoundExpression pattern = binder.implicitCast(args.get(1), LogicalType.STRING);
    DatetimePattern compiled = checkedPattern(pattern, parsed);
    BoundExpression value = args.get(0);
    LogicalTypeId id = value.type().id();
    if (id != LogicalTypeId.ANY && id != LogicalTypeId.DATE && !TimestampText.isTimestamp(id)) {
      throw mismatch(name, List.of(value), parsed);
    }
    boolean instant = id == LogicalTypeId.TIMESTAMP_TZ;
    BoundExpression operand = instant ? value : binder.implicitCast(value, TIMESTAMP);
    if (operand instanceof LiteralExpression literal && pattern instanceof LiteralExpression) {
      if (literal.value() instanceof BoundValue.NullValue || compiled == null) {
        return nullText(name, args, parsed);
      }
      long micros = ((BoundValue.TimestampValue) literal.value()).value();
      long local = instant ? TemporalMath.instantToLocal(state.timeZone, micros) : micros;
      int offset =
          instant
              ? TimeZones.offsetAtInstant(
                  state.timeZone, Math.floorDiv(micros, TemporalMath.MICROS_PER_SECOND))
              : TimeZones.offsetAtLocal(
                  state.timeZone, Math.floorDiv(micros, TemporalMath.MICROS_PER_SECOND));
      byte[] out = new byte[DatetimePattern.MAX_FORMATTED_BYTES];
      int length = compiled.format(local, offset, out);
      return textLiteral(new String(out, 0, length, StandardCharsets.UTF_8), name, args, parsed);
    }
    return call(
        name,
        instant ? "_FORMAT_INSTANT" : "_FORMAT_LOCAL",
        List.of(zone(parsed), operand, pattern),
        LogicalType.STRING,
        parsed,
        args);
  }

  /** Spark's {@code to_date}, by its cast grammar or a pattern. */
  private BoundExpression toDate(
      String name, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    if (args.size() == 2) {
      BoundExpression pattern = binder.implicitCast(args.get(1), LogicalType.STRING);
      checkedPattern(pattern, parsed);
      return call(
          name,
          "_PARSE_DATE_PATTERN",
          List.of(binder.implicitCast(args.get(0), LogicalType.STRING), pattern, zone(parsed)),
          DATE,
          parsed,
          args);
    }
    require(name, parsed, args, 1);
    LogicalTypeId id = args.get(0).type().id();
    if (id == LogicalTypeId.DATE) {
      return args.get(0);
    }
    if (TimestampText.isTimestamp(id)) {
      return binder.forceCast(args.get(0), DATE);
    }
    return call(
        name,
        "_PARSE_DATE_DEFAULT",
        List.of(binder.implicitCast(args.get(0), LogicalType.STRING)),
        DATE,
        parsed,
        args);
  }

  /** Spark's {@code to_timestamp}; one numeric argument is native's epoch seconds. */
  private BoundExpression toTimestamp(
      String name, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    if (args.size() == 2) {
      BoundExpression pattern = binder.implicitCast(args.get(1), LogicalType.STRING);
      checkedPattern(pattern, parsed);
      return call(
          name,
          "_PARSE_INSTANT_PATTERN",
          List.of(binder.implicitCast(args.get(0), LogicalType.STRING), pattern, zone(parsed)),
          TIMESTAMP_TZ,
          parsed,
          args);
    }
    require(name, parsed, args, 1);
    BoundExpression value = args.get(0);
    LogicalTypeId id = value.type().id();
    if (id == LogicalTypeId.STRING) {
      return call(
          name, "_PARSE_INSTANT_DEFAULT", List.of(value, zone(parsed)), TIMESTAMP_TZ, parsed, args);
    }
    if (id == LogicalTypeId.DATE || TimestampText.isTimestamp(id)) {
      return instant(name, value, parsed);
    }
    return fromFractionalSeconds(name, value, parsed, args);
  }

  /** The compiled constant pattern, {@code null} for a NULL or non-constant one. */
  private DatetimePattern checkedPattern(BoundExpression pattern, ParsedFunctionExpression parsed) {
    if (!(pattern instanceof LiteralExpression literal)
        || !(literal.value() instanceof BoundValue.StringValue text)) {
      return null;
    }
    try {
      return DatetimePattern.compile(
          new String(text.value().copyBytes(), StandardCharsets.UTF_8),
          TimeZones.idOf(state.timeZone));
    } catch (IllegalArgumentException invalid) {
      throw new BinderException(ExpressionBinder.BINDER + invalid.getMessage(), parsed.span());
    }
  }

  private LiteralExpression zone(ParsedFunctionExpression parsed) {
    return binder.literal(
        new BoundValue.IntegerValue(LogicalTypeId.INT64, state.timeZone), INT64, parsed.span());
  }

  private BoundExpression textLiteral(
      String text, String name, List<BoundExpression> args, ParsedFunctionExpression parsed) {
    return binder
        .literal(
            new BoundValue.StringValue(state.constants.encode(text)),
            LogicalType.STRING,
            parsed.span())
        .withAlias(rendering(name, args));
  }

  private BoundExpression nullText(
      String name, List<BoundExpression> args, ParsedFunctionExpression parsed) {
    return binder
        .literal(new BoundValue.NullValue(), LogicalType.STRING, parsed.span())
        .withAlias(rendering(name, args));
  }

  private static String rendering(String name, List<BoundExpression> args) {
    return name
        + "("
        + args.stream().map(BoundExpression::render).collect(Collectors.joining(","))
        + ")";
  }

  /** {@code timestamp_seconds} over a fraction: NaN and infinities give NULL, as Spark. */
  private BoundExpression fromFractionalSeconds(
      String name,
      BoundExpression value,
      ParsedFunctionExpression parsed,
      List<BoundExpression> args) {
    BoundExpression seconds = binder.implicitCast(value, LogicalType.of(LogicalTypeId.DOUBLE));
    BoundExpression notFinite =
        call(name, "_IS_NOT_FINITE", List.of(seconds), LogicalType.BOOL, parsed, args);
    BoundExpression converted =
        call(name, "_FROM_EPOCH_SECONDS", List.of(seconds), TIMESTAMP_TZ, parsed, args);
    return binder.nullWhen(notFinite, converted, parsed.span());
  }

  private BoundExpression fromEpoch(
      String name, int unit, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    require(name, parsed, args, 1);
    if (unit == TemporalMath.EPOCH_SECONDS && isFractional(args.get(0).type().id())) {
      return fromFractionalSeconds(name, args.get(0), parsed, args);
    }
    return call(
        name,
        "_FROM_EPOCH",
        List.of(unitLiteral(unit, parsed), binder.implicitCast(args.get(0), INT64)),
        TIMESTAMP_TZ,
        parsed,
        args);
  }

  private BoundExpression toEpoch(
      String name, int unit, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    require(name, parsed, args, 1);
    return call(
        name,
        "_TO_EPOCH",
        List.of(unitLiteral(unit, parsed), instant(name, args.get(0), parsed)),
        INT64,
        parsed,
        args);
  }

  private BoundExpression intervalOf(
      String name, int unit, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    require(name, parsed, args, 1);
    return call(
        name,
        "_INTERVAL_OF",
        List.of(unitLiteral(unit, parsed), binder.implicitCast(args.get(0), INT64)),
        LogicalType.of(LogicalTypeId.INTERVAL),
        parsed,
        args);
  }

  /**
   * Native's epoch-anchored buckets over a constant positive width. {@code TIMESTAMP_TZ} buckets
   * its instant; the other timestamp units go through {@code TIMESTAMP} and back.
   */
  private BoundExpression bindTimeBucket(
      String name, ParsedFunctionExpression parsed, List<BoundExpression> args) {
    require(name, parsed, args, 2);
    if (!(binder.implicitCast(args.get(0), LogicalType.of(LogicalTypeId.INTERVAL))
            instanceof LiteralExpression width)
        || !(width.value() instanceof BoundValue.IntervalValue interval)) {
      throw new BinderException(
          ExpressionBinder.BINDER + "time_bucket interval must be a constant.", parsed.span());
    }
    BigInteger duration =
        BigInteger.valueOf(interval.days())
            .multiply(BigInteger.valueOf(TemporalMath.MICROS_PER_DAY))
            .add(BigInteger.valueOf(interval.micros()));
    boolean positive =
        interval.months() >= 0
            && interval.days() >= 0
            && interval.micros() >= 0
            && (interval.months() > 0 || duration.signum() > 0)
            && duration.bitLength() < Long.SIZE;
    if (!positive) {
      throw new BinderException(
          ExpressionBinder.BINDER + "time_bucket interval must be positive and representable.",
          parsed.span());
    }
    BoundExpression value = args.get(1);
    LogicalTypeId id = value.type().id();
    if (id == LogicalTypeId.DATE) {
      if (interval.micros() % TemporalMath.MICROS_PER_DAY != 0) {
        throw new BinderException(
            ExpressionBinder.BINDER + "time_bucket DATE interval must be a whole number of days.",
            parsed.span());
      }
      return call(name, "_TIME_BUCKET", List.of(width, value), DATE, parsed, args);
    }
    if (id == LogicalTypeId.TIMESTAMP_TZ) {
      return call(name, "_TIME_BUCKET", List.of(width, value), TIMESTAMP_TZ, parsed, args);
    }
    if (id != LogicalTypeId.ANY && !TimestampText.isTimestamp(id)) {
      throw mismatch(name, args, parsed);
    }
    BoundExpression bucket =
        call(
            name,
            "_TIME_BUCKET",
            List.of(width, binder.implicitCast(value, TIMESTAMP)),
            TIMESTAMP,
            parsed,
            args);
    return id == LogicalTypeId.ANY || id == LogicalTypeId.TIMESTAMP
        ? bucket
        : binder.forceCast(bucket, value.type());
  }

  private static boolean isFractional(LogicalTypeId id) {
    return id == LogicalTypeId.DOUBLE || id == LogicalTypeId.FLOAT || id == LogicalTypeId.DECIMAL;
  }

  /** An epoch count is of an instant: a wall-clock value converts through the session zone. */
  private BoundExpression instant(
      String name, BoundExpression value, ParsedFunctionExpression parsed) {
    LogicalTypeId id = value.type().id();
    if (id == LogicalTypeId.TIMESTAMP_TZ) {
      return value;
    }
    if (id == LogicalTypeId.ANY) {
      return binder.implicitCast(value, TIMESTAMP_TZ);
    }
    if (id == LogicalTypeId.DATE || TimestampText.isTimestamp(id)) {
      return binder.forceCast(value, TIMESTAMP_TZ);
    }
    throw mismatch(name, List.of(value), parsed);
  }

  /** A {@code DATE} stays one; every other temporal value reaches the {@code TIMESTAMP} kernel. */
  private BoundExpression dateOrTimestamp(
      String name, BoundExpression value, ParsedFunctionExpression parsed) {
    LogicalTypeId id = value.type().id();
    if (id == LogicalTypeId.DATE) {
      return value;
    }
    if (id == LogicalTypeId.ANY || TimestampText.isTimestamp(id)) {
      return binder.implicitCast(value, TIMESTAMP);
    }
    throw mismatch(name, List.of(value), parsed);
  }

  private String constantUnit(String name, BoundExpression unit, ParsedFunctionExpression parsed) {
    if (unit instanceof LiteralExpression literal
        && literal.value() instanceof BoundValue.StringValue text) {
      return new String(text.value().copyBytes(), StandardCharsets.UTF_8);
    }
    throw new BinderException(
        ExpressionBinder.BINDER + name + " requires a constant unit.", parsed.span());
  }

  private static void rejectUnit(
      int unit, String text, BoundExpression value, ParsedFunctionExpression parsed) {
    if (unit == TemporalMath.UNKNOWN_UNIT) {
      throw new BinderException(
          ExpressionBinder.BINDER
              + "Cannot use unit "
              + text.toUpperCase(Locale.ROOT)
              + " with "
              + value.type()
              + ".",
          parsed.span());
    }
  }

  private LiteralExpression unitLiteral(int unit, ParsedFunctionExpression parsed) {
    return binder.literal(
        new BoundValue.IntegerValue(LogicalTypeId.INT32, unit), INT32, parsed.span());
  }

  private BoundExpression call(
      String name,
      String kernelFunction,
      List<BoundExpression> children,
      LogicalType result,
      ParsedFunctionExpression parsed,
      List<BoundExpression> written) {
    FunctionOverload overload = overload(kernelFunction, children);
    String rendering =
        name
            + "("
            + written.stream().map(BoundExpression::render).collect(Collectors.joining(","))
            + ")";
    String uniqueName = name + "(" + BoundExpression.uniqueNames(written) + ")";
    return new ScalarFunctionExpression(
        ExpressionType.FUNCTION,
        overload,
        children,
        result,
        children.stream().anyMatch(BoundExpression::nullable),
        null,
        parsed.span(),
        uniqueName,
        rendering);
  }

  private FunctionOverload overload(String kernelFunction, List<BoundExpression> children) {
    List<LogicalTypeId> types = new ArrayList<>(children.size());
    for (BoundExpression child : children) {
      types.add(child.type().id());
    }
    for (FunctionOverload candidate :
        state.registry.lookup(kernelFunction).orElseThrow().overloads()) {
      if (candidate.parameterTypes().equals(types)) {
        return candidate;
      }
    }
    throw new IllegalStateException("no overload of " + kernelFunction + " over " + types);
  }

  private static void require(
      String name, ParsedFunctionExpression parsed, List<BoundExpression> args, int count) {
    if (args.size() != count) {
      throw mismatch(name, args, parsed);
    }
  }

  private static BinderException mismatch(
      String name, List<BoundExpression> args, ParsedFunctionExpression parsed) {
    return new BinderException(
        ExpressionBinder.BINDER
            + "Function "
            + name
            + " did not receive correct arguments: ("
            + args.stream().map(a -> a.type().toString()).collect(Collectors.joining(","))
            + ").",
        parsed.span());
  }
}
