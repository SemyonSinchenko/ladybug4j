package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.CaseExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.function.kernel.CastDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.TextCastDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ExactScalars;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingScalars;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntegerScalars;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampScalars;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * Evaluates a constant expression at bind time with the per-value implementations of {@code
 * function.scalar}, as native {@code ExpressionEvaluatorUtils::evaluateConstantExpression} does for
 * {@code foldExpression}. Every input is a literal or a constant function of literals.
 */
public final class ConstantFolder {

  private ConstantFolder() {}

  /**
   * The value of a constant expression: a literal, or a constant function of literals. A value
   * error (an overflowing cast, for example) throws {@link BinderException}.
   */
  public static BoundValue evaluate(BoundExpression expression) {
    if (expression instanceof LiteralExpression literal) {
      return literal.value();
    }
    if (expression instanceof CaseExpression caseExpression) {
      // Native evaluates every branch, but constant branches were folded when they were bound, so
      // selecting the first true condition's result is the same value.
      for (CaseExpression.Alternative alternative : caseExpression.alternatives()) {
        if (evaluate(alternative.when()) instanceof BoundValue.BooleanValue bool && bool.value()) {
          return evaluate(alternative.then());
        }
      }
      return evaluate(caseExpression.elseExpression());
    }
    ScalarFunctionExpression function = (ScalarFunctionExpression) expression;
    List<BoundValue> arguments = new ArrayList<>();
    boolean anyNull = false;
    for (BoundExpression child : function.children()) {
      BoundValue value = evaluate(child);
      arguments.add(value);
      anyNull |= value instanceof BoundValue.NullValue;
    }
    ScalarImplementation implementation = function.overload().scalarImplementation();
    return switch (implementation) {
      case AND ->
          fromTriState(ScalarFunctions.and(triState(arguments.get(0)), triState(arguments.get(1))));
      case OR ->
          fromTriState(ScalarFunctions.or(triState(arguments.get(0)), triState(arguments.get(1))));
      case NOT -> fromTriState(ScalarFunctions.not(triState(arguments.get(0))));
      case IS_NOT_NULL ->
          new BoundValue.BooleanValue(
              ScalarFunctions.isNotNull(arguments.get(0) instanceof BoundValue.NullValue));
      case IS_NULL ->
          new BoundValue.BooleanValue(
              ScalarFunctions.isNull(arguments.get(0) instanceof BoundValue.NullValue));
      case ADD, SUBTRACT, MULTIPLY, DIVIDE, MODULO ->
          anyNull
              ? new BoundValue.NullValue()
              : arithmetic(function, implementation, arguments.get(0), arguments.get(1));
      case NEGATE -> anyNull ? new BoundValue.NullValue() : negate(function, arguments.get(0));
      case ABS,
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
          XOR ->
          anyNull ? new BoundValue.NullValue() : NumericFolder.fold(function, arguments);
      case POWER ->
          anyNull
              ? new BoundValue.NullValue()
              : new BoundValue.DoubleValue(
                  FloatingScalars.power(
                      ((BoundValue.DoubleValue) arguments.get(0)).value(),
                      ((BoundValue.DoubleValue) arguments.get(1)).value()));
      case CAST_TO_INT64,
          CAST_TO_INT32,
          CAST_TO_INT16,
          CAST_TO_INT8,
          CAST_TO_UINT64,
          CAST_TO_UINT32,
          CAST_TO_UINT16,
          CAST_TO_UINT8,
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
          CAST_TO_BOOL,
          CAST_TO_DECIMAL ->
          anyNull ? new BoundValue.NullValue() : cast(function, arguments.get(0));
      case CAST_TO_DATE,
          CAST_TO_TIMESTAMP,
          CAST_TO_TIMESTAMP_SEC,
          CAST_TO_TIMESTAMP_MS,
          CAST_TO_TIMESTAMP_NS,
          CAST_TO_TIMESTAMP_TZ ->
          anyNull ? new BoundValue.NullValue() : temporalCast(function, arguments.get(0));
      // Kernel refinements of the mapper; no bound overload names them.
      case DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DECIMAL_MULTIPLY,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          DECIMAL_UPSCALE,
          DECIMAL_DOWNSCALE,
          CAST_FROM_DECIMAL,
          DECIMAL_EQUALS,
          DECIMAL_NOT_EQUALS,
          DECIMAL_LESS_THAN,
          DECIMAL_LESS_THAN_EQUALS,
          DECIMAL_GREATER_THAN,
          DECIMAL_GREATER_THAN_EQUALS ->
          throw new IllegalStateException(implementation + " is not a bound function");
      case DATE_DIFF, TIMESTAMP_DIFF ->
          anyNull
              ? new BoundValue.NullValue()
              : difference(implementation, arguments.get(0), arguments.get(1));
      case TEMPORAL_PART,
          TEMPORAL_SECOND_PART,
          INTERVAL_PART,
          INTERVAL_SECOND_PART,
          TEMPORAL_TRUNC,
          LAST_DAY,
          MAKE_DATE,
          ZONE_HANDLE,
          MONTHS_BETWEEN,
          NEXT_DAY,
          MAKE_TIMESTAMP,
          FROM_EPOCH,
          TO_EPOCH,
          UNIX_DATE,
          DATE_FROM_UNIX_DATE,
          INTERVAL_OF,
          TIME_BUCKET,
          INSTANT_TO_LOCAL,
          LOCAL_TO_INSTANT,
          INSTANT_ADD_INTERVAL,
          INSTANT_SUBTRACT_INTERVAL,
          INSTANT_TRUNC,
          IS_NOT_FINITE,
          FROM_EPOCH_SECONDS,
          DAY_NAME,
          MONTH_NAME,
          INTERVAL_TO_TEXT,
          TEXT_TO_INTERVAL,
          FORMAT_LOCAL,
          FORMAT_INSTANT,
          PARSE_DATE_PATTERN,
          PARSE_INSTANT_PATTERN,
          PARSE_DATE_DEFAULT,
          PARSE_INSTANT_DEFAULT,
          PARSE_TIMESTAMP_TEXT -> {
        if (anyNull) {
          yield new BoundValue.NullValue();
        }
        try {
          yield TemporalFolder.evaluate(implementation, arguments, function.type());
        } catch (FunctionValueException e) {
          throw new BinderException(e.nativeMessage(), function.span());
        }
      }
      case CONTAINS ->
          anyNull
              ? new BoundValue.NullValue()
              : new BoundValue.BooleanValue(
                  ScalarFunctions.contains(
                      ((BoundValue.StringValue) arguments.get(0)).value(),
                      ((BoundValue.StringValue) arguments.get(1)).value()));
      case TO_DATE ->
          anyNull
              ? new BoundValue.NullValue()
              : ExpressionBinder.parseDate(
                  (BoundValue.StringValue) arguments.get(0), function.span());
      case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS ->
          anyNull
              ? new BoundValue.NullValue()
              : new BoundValue.BooleanValue(
                  compare(implementation, arguments.get(0), arguments.get(1)));
      // Comparisons of two untyped NULLs combine to INT8, which has no implementation; the
      // result is null regardless of the operator.
      // No internal-ID literal exists, so only an untyped NULL argument makes OFFSET constant.
      case UNIMPLEMENTED, PLUGIN, OFFSET -> {
        if (!anyNull) {
          throw new IllegalStateException("cannot fold " + function.renderInternal());
        }
        yield new BoundValue.NullValue();
      }
      case COUNT, SUM, AVG, MIN, MAX, COLLECT ->
          throw new IllegalStateException("aggregates are never constant");
      case LIST_CREATION,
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
          PROPERTIES_PACK,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES,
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
          LEVENSHTEIN ->
          throw new IllegalStateException("list and string functions are evaluated, never folded");
    };
  }

  /**
   * Native folding does not catch evaluation errors, so an overflow or a zero divisor fails binding
   * with the native message.
   */
  private static BoundValue arithmetic(
      ScalarFunctionExpression function,
      ScalarImplementation implementation,
      BoundValue left,
      BoundValue right) {
    if (left instanceof BoundValue.DateValue != right instanceof BoundValue.DateValue
        && !isIntervalArithmetic(left, right)) {
      try {
        return TemporalFolder.dateDays(implementation, left, right);
      } catch (FunctionValueException e) {
        throw new BinderException(e.nativeMessage(), function.span());
      }
    }
    if (isIntervalArithmetic(left, right)) {
      try {
        BoundValue folded = intervalArithmetic(implementation, left, right);
        return folded instanceof BoundValue.TimestampValue timestamp
            ? new BoundValue.TimestampValue(function.type().id(), timestamp.value())
            : folded;
      } catch (FunctionValueException e) {
        throw new BinderException(e.nativeMessage(), function.span());
      }
    }
    LogicalTypeId type = function.overload().returnType();
    if (ExactScalars.isExact(type)) {
      try {
        return value(
            ExactScalars.arithmetic(implementation, exact(left), exact(right), function.type()));
      } catch (FunctionValueException e) {
        throw new BinderException(e.nativeMessage(), function.span());
      }
    }
    if (type == LogicalTypeId.DOUBLE) {
      return new BoundValue.DoubleValue(
          FloatingScalars.arithmetic(
              implementation,
              ((BoundValue.DoubleValue) left).value(),
              ((BoundValue.DoubleValue) right).value()));
    }
    if (type == LogicalTypeId.FLOAT) {
      return new BoundValue.FloatValue(
          FloatingScalars.arithmetic(
              implementation,
              ((BoundValue.FloatValue) left).value(),
              ((BoundValue.FloatValue) right).value()));
    }
    try {
      return new BoundValue.IntegerValue(
          type,
          IntegerScalars.arithmetic(
              implementation,
              type,
              ((BoundValue.IntegerValue) left).value(),
              ((BoundValue.IntegerValue) right).value()));
    } catch (FunctionValueException e) {
      throw new BinderException(e.nativeMessage(), function.span());
    }
  }

  /** Whether an arithmetic overload is one of the {@code INTERVAL} overloads. */
  private static boolean isIntervalArithmetic(BoundValue left, BoundValue right) {
    return left instanceof BoundValue.IntervalValue || right instanceof BoundValue.IntervalValue;
  }

  /**
   * An {@code INTERVAL} operator through the kernel definitions, so a folded constant has the value
   * and the error of every execution tier. The failure companions build the error.
   */
  private static BoundValue intervalArithmetic(
      ScalarImplementation operator, BoundValue left, BoundValue right) {
    ErrorSink errors = new ErrorSink();
    return switch (left) {
      case BoundValue.IntervalValue l ->
          switch (right) {
            case BoundValue.IntervalValue r ->
                intervalPair(operator, word0(l), l.micros(), word0(r), r.micros(), errors);
            case BoundValue.IntegerValue r ->
                intervalByInteger(operator, word0(l), l.micros(), r.value(), errors);
            case BoundValue.DateValue r -> {
              int days =
                  IntervalDefinitions.addIntervalDate(word0(l), l.micros(), r.days(), errors);
              if (errors.takeFailure()) {
                throw IntervalDefinitions.addIntervalDateFailure(word0(l), l.micros(), r.days());
              }
              yield new BoundValue.DateValue(days);
            }
            case BoundValue.TimestampValue r -> {
              long micros =
                  IntervalDefinitions.addIntervalTimestamp(word0(l), l.micros(), r.value(), errors);
              if (errors.takeFailure()) {
                throw IntervalDefinitions.addIntervalTimestampFailure(
                    word0(l), l.micros(), r.value());
              }
              yield new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, micros);
            }
            case BoundValue.NullValue _,
                BoundValue.BooleanValue _,
                BoundValue.Int128Value _,
                BoundValue.Uint128Value _,
                BoundValue.DecimalValue _,
                BoundValue.DoubleValue _,
                BoundValue.FloatValue _,
                BoundValue.StringValue _,
                BoundValue.BlobValue _,
                BoundValue.UuidValue _,
                BoundValue.StringListValue _,
                BoundValue.ListValue _ ->
                throw new IllegalStateException("not an interval operand: " + right);
          };
      case BoundValue.IntegerValue l -> {
        BoundValue.IntervalValue r = (BoundValue.IntervalValue) right;
        long low = IntervalDefinitions.multiplyInt64IntervalLow(l.value(), word0(r), r.micros());
        long high =
            IntervalDefinitions.multiplyInt64IntervalHigh(l.value(), word0(r), r.micros(), errors);
        if (errors.takeFailure()) {
          throw IntervalDefinitions.multiplyInt64IntervalHighFailure(
              l.value(), word0(r), r.micros());
        }
        yield interval(low, high);
      }
      case BoundValue.DateValue l -> {
        BoundValue.IntervalValue r = (BoundValue.IntervalValue) right;
        boolean add = operator == ScalarImplementation.ADD;
        int days =
            add
                ? IntervalDefinitions.addDateInterval(l.days(), word0(r), r.micros(), errors)
                : IntervalDefinitions.subtractDateInterval(l.days(), word0(r), r.micros(), errors);
        if (errors.takeFailure()) {
          throw add
              ? IntervalDefinitions.addDateIntervalFailure(l.days(), word0(r), r.micros())
              : IntervalDefinitions.subtractDateIntervalFailure(l.days(), word0(r), r.micros());
        }
        yield new BoundValue.DateValue(days);
      }
      case BoundValue.TimestampValue l -> {
        BoundValue.IntervalValue r = (BoundValue.IntervalValue) right;
        boolean add = operator == ScalarImplementation.ADD;
        long micros =
            add
                ? IntervalDefinitions.addTimestampInterval(l.value(), word0(r), r.micros(), errors)
                : IntervalDefinitions.subtractTimestampInterval(
                    l.value(), word0(r), r.micros(), errors);
        if (errors.takeFailure()) {
          throw add
              ? IntervalDefinitions.addTimestampIntervalFailure(l.value(), word0(r), r.micros())
              : IntervalDefinitions.subtractTimestampIntervalFailure(
                  l.value(), word0(r), r.micros());
        }
        yield new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, micros);
      }
      case BoundValue.NullValue _,
          BoundValue.BooleanValue _,
          BoundValue.Int128Value _,
          BoundValue.Uint128Value _,
          BoundValue.DecimalValue _,
          BoundValue.DoubleValue _,
          BoundValue.FloatValue _,
          BoundValue.StringValue _,
          BoundValue.BlobValue _,
          BoundValue.UuidValue _,
          BoundValue.StringListValue _,
          BoundValue.ListValue _ ->
          throw new IllegalStateException("not an interval operand: " + left);
    };
  }

  private static BoundValue intervalPair(
      ScalarImplementation operator,
      long leftWord0,
      long leftMicros,
      long rightWord0,
      long rightMicros,
      ErrorSink errors) {
    boolean add = operator == ScalarImplementation.ADD;
    long low =
        add
            ? IntervalDefinitions.addIntervalLow(leftWord0, leftMicros, rightWord0, rightMicros)
            : IntervalDefinitions.subtractIntervalLow(
                leftWord0, leftMicros, rightWord0, rightMicros);
    long high =
        add
            ? IntervalDefinitions.addIntervalHigh(
                leftWord0, leftMicros, rightWord0, rightMicros, errors)
            : IntervalDefinitions.subtractIntervalHigh(
                leftWord0, leftMicros, rightWord0, rightMicros, errors);
    if (errors.takeFailure()) {
      throw add
          ? IntervalDefinitions.addIntervalHighFailure(
              leftWord0, leftMicros, rightWord0, rightMicros)
          : IntervalDefinitions.subtractIntervalHighFailure(
              leftWord0, leftMicros, rightWord0, rightMicros);
    }
    return interval(low, high);
  }

  private static BoundValue intervalByInteger(
      ScalarImplementation operator, long word0, long micros, long factor, ErrorSink errors) {
    boolean multiply = operator == ScalarImplementation.MULTIPLY;
    long low =
        multiply
            ? IntervalDefinitions.multiplyIntervalLow(word0, micros, factor)
            : IntervalDefinitions.divideIntervalLow(word0, micros, factor);
    long high =
        multiply
            ? IntervalDefinitions.multiplyIntervalHigh(word0, micros, factor, errors)
            : IntervalDefinitions.divideIntervalHigh(word0, micros, factor, errors);
    if (errors.takeFailure()) {
      throw multiply
          ? IntervalDefinitions.multiplyIntervalHighFailure(word0, micros, factor)
          : IntervalDefinitions.divideIntervalHighFailure(word0, micros, factor);
    }
    return interval(low, high);
  }

  /** {@code DATE - DATE} as {@code INT64} days, or {@code TIMESTAMP - TIMESTAMP}; neither fails. */
  private static BoundValue difference(
      ScalarImplementation implementation, BoundValue left, BoundValue right) {
    if (implementation == ScalarImplementation.DATE_DIFF) {
      return new BoundValue.IntegerValue(
          LogicalTypeId.INT64,
          IntervalDefinitions.subtractDates(
              ((BoundValue.DateValue) left).days(), ((BoundValue.DateValue) right).days()));
    }
    long l = ((BoundValue.TimestampValue) left).value();
    long r = ((BoundValue.TimestampValue) right).value();
    return interval(
        IntervalDefinitions.subtractTimestampsLow(l, r),
        IntervalDefinitions.subtractTimestampsHigh(l, r));
  }

  private static long word0(BoundValue.IntervalValue value) {
    return IntervalMath.word0(value.months(), value.days());
  }

  private static BoundValue.IntervalValue interval(long word0, long micros) {
    return new BoundValue.IntervalValue(
        IntervalMath.months(word0), IntervalMath.days(word0), micros);
  }

  private static BoundValue negate(ScalarFunctionExpression function, BoundValue operand) {
    LogicalTypeId type = function.overload().returnType();
    if (ExactScalars.isExact(type)) {
      try {
        return value(ExactScalars.negate(exact(operand)));
      } catch (FunctionValueException e) {
        throw new BinderException(e.nativeMessage(), function.span());
      }
    }
    if (operand instanceof BoundValue.DoubleValue value) {
      return new BoundValue.DoubleValue(FloatingScalars.negate(value.value()));
    }
    if (operand instanceof BoundValue.FloatValue value) {
      return new BoundValue.FloatValue(FloatingScalars.negate(value.value()));
    }
    try {
      return new BoundValue.IntegerValue(
          type, IntegerScalars.negate(type, ((BoundValue.IntegerValue) operand).value()));
    } catch (FunctionValueException e) {
      throw new BinderException(e.nativeMessage(), function.span());
    }
  }

  /**
   * A cast between integer, 128-bit, decimal and floating types, through the cast definitions; an
   * out-of-range value fails binding. A 128-bit or decimal constant folds to a floating target with
   * native's conversion.
   */
  private static BoundValue cast(ScalarFunctionExpression function, BoundValue operand) {
    LogicalTypeId target = function.overload().returnType();
    if (operand instanceof BoundValue.StringValue text) {
      return textCast(function, text.value().bytes(), text.value().length());
    }
    try {
      if (ExactScalars.isExact(target) || isExactValue(operand)) {
        return exactCast(operand, function.type());
      }
      return switch (operand) {
        case BoundValue.IntegerValue value ->
            target == LogicalTypeId.DOUBLE
                ? new BoundValue.DoubleValue(FloatingScalars.toDouble(value.type(), value.value()))
                : target == LogicalTypeId.FLOAT
                    ? new BoundValue.FloatValue(
                        FloatingScalars.toFloat(value.type(), value.value()))
                    : new BoundValue.IntegerValue(
                        target, IntegerScalars.cast(value.type(), target, value.value()));
        case BoundValue.DoubleValue value ->
            target == LogicalTypeId.DOUBLE
                ? value
                : target == LogicalTypeId.FLOAT
                    ? new BoundValue.FloatValue(CastDefinitions.castDoubleToFloat(value.value()))
                    : new BoundValue.IntegerValue(
                        target, FloatingScalars.toInteger(target, value.value()));
        case BoundValue.FloatValue value ->
            target == LogicalTypeId.FLOAT
                ? value
                : target == LogicalTypeId.DOUBLE
                    ? new BoundValue.DoubleValue(CastDefinitions.castFloatToDouble(value.value()))
                    : new BoundValue.IntegerValue(
                        target, FloatingScalars.toInteger(target, value.value()));
        case BoundValue.Int128Value _, BoundValue.Uint128Value _, BoundValue.DecimalValue _ ->
            throw new IllegalStateException("exact operand outside the exact cast: " + operand);
        case BoundValue.NullValue _,
            BoundValue.BooleanValue _,
            BoundValue.DateValue _,
            BoundValue.TimestampValue _,
            BoundValue.IntervalValue _,
            BoundValue.StringValue _,
            BoundValue.BlobValue _,
            BoundValue.UuidValue _,
            BoundValue.StringListValue _,
            BoundValue.ListValue _ ->
            throw new IllegalStateException("not a numeric cast operand: " + operand);
      };
    } catch (FunctionValueException e) {
      throw new BinderException(e.nativeMessage(), function.span());
    }
  }

  /**
   * A cast of a {@code STRING} constant to a number or {@code BOOL} through the run-time
   * definitions, so a malformed constant fails binding with native's message, as native evaluates
   * the cast of a constant once before execution.
   */
  private static BoundValue textCast(
      ScalarFunctionExpression function, MemorySegment data, int length) {
    LogicalType type = function.type();
    ErrorSink errors = new ErrorSink();
    BoundValue value =
        switch (type.physicalType()) {
          case INT8 -> integer(type, TextCastDefinitions.castStringToInt8(data, 0, length, errors));
          case INT16 ->
              type.id() == LogicalTypeId.DECIMAL
                  ? decimal(
                      type,
                      TextCastDefinitions.castStringToDecimal16(
                          data, 0, length, factor(type), bound(type), errors))
                  : integer(type, TextCastDefinitions.castStringToInt16(data, 0, length, errors));
          case INT32 ->
              type.id() == LogicalTypeId.DECIMAL
                  ? decimal(
                      type,
                      TextCastDefinitions.castStringToDecimal32(
                          data, 0, length, factor(type), bound(type), errors))
                  : integer(type, TextCastDefinitions.castStringToInt32(data, 0, length, errors));
          case INT64 ->
              type.id() == LogicalTypeId.DECIMAL
                  ? decimal(
                      type,
                      TextCastDefinitions.castStringToDecimal64(
                          data, 0, length, factor(type), bound(type), errors))
                  : integer(type, TextCastDefinitions.castStringToInt64(data, 0, length, errors));
          case UINT8 ->
              integer(type, TextCastDefinitions.castStringToUInt8(data, 0, length, errors) & 0xFFL);
          case UINT16 ->
              integer(
                  type, TextCastDefinitions.castStringToUInt16(data, 0, length, errors) & 0xFFFFL);
          case UINT32 ->
              integer(
                  type,
                  TextCastDefinitions.castStringToUInt32(data, 0, length, errors) & 0xFFFF_FFFFL);
          case UINT64 ->
              integer(type, TextCastDefinitions.castStringToUInt64(data, 0, length, errors));
          case INT128 -> {
            int scale = type.id() == LogicalTypeId.DECIMAL ? scaleOf(type) : 0;
            int precision = type.id() == LogicalTypeId.DECIMAL ? precisionOf(type) : 0;
            if (type.id() == LogicalTypeId.DECIMAL) {
              long low =
                  TextCastDefinitions.castStringToDecimal128Low(
                      data,
                      0,
                      length,
                      Int128Math.pow10Low(scale),
                      Int128Math.pow10High(scale),
                      Int128Math.pow10Low(precision),
                      Int128Math.pow10High(precision));
              long high =
                  TextCastDefinitions.castStringToDecimal128High(
                      data,
                      0,
                      length,
                      Int128Math.pow10Low(scale),
                      Int128Math.pow10High(scale),
                      Int128Math.pow10Low(precision),
                      Int128Math.pow10High(precision),
                      errors);
              yield new BoundValue.DecimalValue(low, high, type);
            }
            yield new BoundValue.Int128Value(
                TextCastDefinitions.castStringToInt128Low(data, 0, length),
                TextCastDefinitions.castStringToInt128High(data, 0, length, errors));
          }
          case UINT128 ->
              new BoundValue.Uint128Value(
                  TextCastDefinitions.castStringToUInt128Low(data, 0, length),
                  TextCastDefinitions.castStringToUInt128High(data, 0, length, errors));
          case DOUBLE ->
              new BoundValue.DoubleValue(
                  TextCastDefinitions.castStringToDouble(data, 0, length, errors));
          case FLOAT ->
              new BoundValue.FloatValue(
                  TextCastDefinitions.castStringToFloat(data, 0, length, errors));
          case BOOL ->
              new BoundValue.BooleanValue(
                  TextCastDefinitions.castStringToBool(data, 0, length, errors));
          case ANY,
              INTERVAL,
              INTERNAL_ID,
              ALP_EXCEPTION_FLOAT,
              ALP_EXCEPTION_DOUBLE,
              STRING,
              JSON,
              LIST,
              ARRAY,
              STRUCT,
              POINTER ->
              throw new IllegalStateException("not a text cast target: " + type);
        };
    if (errors.takeFailure()) {
      throw new BinderException(
          textCastFailure(type, data, length).nativeMessage(), function.span());
    }
    return value;
  }

  private static FunctionValueException textCastFailure(
      LogicalType type, MemorySegment data, int length) {
    if (type.id() == LogicalTypeId.DECIMAL) {
      int scale = scaleOf(type);
      int precision = precisionOf(type);
      return TextCastDefinitions.castStringToDecimal128HighFailure(
          data,
          0,
          length,
          Int128Math.pow10Low(scale),
          Int128Math.pow10High(scale),
          Int128Math.pow10Low(precision),
          Int128Math.pow10High(precision));
    }
    return switch (type.physicalType()) {
      case INT8 -> TextCastDefinitions.castStringToInt8Failure(data, 0, length);
      case INT16 -> TextCastDefinitions.castStringToInt16Failure(data, 0, length);
      case INT32 -> TextCastDefinitions.castStringToInt32Failure(data, 0, length);
      case INT64 -> TextCastDefinitions.castStringToInt64Failure(data, 0, length);
      case UINT8 -> TextCastDefinitions.castStringToUInt8Failure(data, 0, length);
      case UINT16 -> TextCastDefinitions.castStringToUInt16Failure(data, 0, length);
      case UINT32 -> TextCastDefinitions.castStringToUInt32Failure(data, 0, length);
      case UINT64 -> TextCastDefinitions.castStringToUInt64Failure(data, 0, length);
      case INT128 -> TextCastDefinitions.castStringToInt128HighFailure(data, 0, length);
      case UINT128 -> TextCastDefinitions.castStringToUInt128HighFailure(data, 0, length);
      case DOUBLE -> TextCastDefinitions.castStringToDoubleFailure(data, 0, length);
      case FLOAT -> TextCastDefinitions.castStringToFloatFailure(data, 0, length);
      case BOOL -> TextCastDefinitions.castStringToBoolFailure(data, 0, length);
      case ANY,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          STRING,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalStateException("not a text cast target: " + type);
    };
  }

  private static BoundValue integer(LogicalType type, long value) {
    return new BoundValue.IntegerValue(type.id(), value);
  }

  private static BoundValue decimal(LogicalType type, long value) {
    return new BoundValue.DecimalValue(value, value >> 63, type);
  }

  private static long factor(LogicalType type) {
    return Int128Math.pow10Low(scaleOf(type));
  }

  private static long bound(LogicalType type) {
    return Int128Math.pow10Low(precisionOf(type));
  }

  private static int scaleOf(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale();
  }

  private static int precisionOf(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).precision();
  }

  /**
   * A cast among {@code DATE} and the timestamp types through the cast definitions; an overflowing
   * conversion fails binding with native's checked multiplication message, beyond native, which
   * wraps.
   */
  private static BoundValue temporalCast(ScalarFunctionExpression function, BoundValue operand) {
    LogicalTypeId target = function.overload().returnType();
    LogicalTypeId source;
    long value;
    switch (operand) {
      case BoundValue.DateValue date -> {
        source = LogicalTypeId.DATE;
        value = date.days();
      }
      case BoundValue.TimestampValue timestamp -> {
        source = timestamp.type();
        value = timestamp.value();
      }
      case BoundValue.NullValue _,
          BoundValue.BooleanValue _,
          BoundValue.IntegerValue _,
          BoundValue.Int128Value _,
          BoundValue.Uint128Value _,
          BoundValue.DecimalValue _,
          BoundValue.DoubleValue _,
          BoundValue.FloatValue _,
          BoundValue.IntervalValue _,
          BoundValue.StringValue _,
          BoundValue.BlobValue _,
          BoundValue.UuidValue _,
          BoundValue.StringListValue _,
          BoundValue.ListValue _ ->
          throw new IllegalStateException("not a temporal cast operand: " + operand);
    }
    long result;
    try {
      result = TimestampScalars.cast(source, target, value);
    } catch (FunctionValueException e) {
      throw new BinderException(e.nativeMessage(), function.span());
    }
    return target == LogicalTypeId.DATE
        ? new BoundValue.DateValue(Math.toIntExact(result))
        : new BoundValue.TimestampValue(target, result);
  }

  /** A cast whose operand or target is a 128-bit or decimal type. */
  private static BoundValue exactCast(BoundValue operand, LogicalType target) {
    if (operand instanceof BoundValue.DoubleValue value) {
      return value(ExactScalars.castFloating(value.value(), false, target));
    }
    if (operand instanceof BoundValue.FloatValue value) {
      return value(ExactScalars.castFloating(value.value(), true, target));
    }
    ExactScalars.Value source = exact(operand);
    if (target.id() == LogicalTypeId.DOUBLE) {
      return new BoundValue.DoubleValue(ExactScalars.toDouble(source));
    }
    if (target.id() == LogicalTypeId.FLOAT) {
      return new BoundValue.FloatValue(ExactScalars.toFloat(source));
    }
    return value(ExactScalars.cast(source, target));
  }

  private static boolean isExactValue(BoundValue value) {
    return value instanceof BoundValue.Int128Value
        || value instanceof BoundValue.Uint128Value
        || value instanceof BoundValue.DecimalValue;
  }

  /** An integer, 128-bit or decimal constant as the words {@link ExactScalars} computes on. */
  private static ExactScalars.Value exact(BoundValue value) {
    return switch (value) {
      case BoundValue.IntegerValue integer ->
          ExactScalars.Value.ofInteger(integer.type(), integer.value());
      case BoundValue.Int128Value integer ->
          new ExactScalars.Value(
              LogicalType.of(LogicalTypeId.INT128), integer.low(), integer.high());
      case BoundValue.Uint128Value integer ->
          new ExactScalars.Value(
              LogicalType.of(LogicalTypeId.UINT128), integer.low(), integer.high());
      case BoundValue.DecimalValue decimal ->
          new ExactScalars.Value(decimal.type(), decimal.low(), decimal.high());
      case BoundValue.NullValue _,
          BoundValue.BooleanValue _,
          BoundValue.DoubleValue _,
          BoundValue.FloatValue _,
          BoundValue.DateValue _,
          BoundValue.TimestampValue _,
          BoundValue.IntervalValue _,
          BoundValue.StringValue _,
          BoundValue.BlobValue _,
          BoundValue.UuidValue _,
          BoundValue.StringListValue _,
          BoundValue.ListValue _ ->
          throw new IllegalStateException("not an exact operand: " + value);
    };
  }

  /** The constant of an exact folding result. */
  private static BoundValue value(ExactScalars.Value value) {
    LogicalType type = value.type();
    if (type.id() == LogicalTypeId.INT128) {
      return new BoundValue.Int128Value(value.low(), value.high());
    }
    if (type.id() == LogicalTypeId.UINT128) {
      return new BoundValue.Uint128Value(value.low(), value.high());
    }
    if (type.id() == LogicalTypeId.DECIMAL) {
      return new BoundValue.DecimalValue(value.low(), value.high(), type);
    }
    return new BoundValue.IntegerValue(type.id(), value.low());
  }

  private static boolean compare(ScalarImplementation operator, BoundValue left, BoundValue right) {
    if (isExactValue(left)) {
      return ExactScalars.compare(operator, exact(left), exact(right));
    }
    return switch (left) {
      case BoundValue.IntegerValue l ->
          IntegerScalars.compare(
              operator, l.type(), l.value(), ((BoundValue.IntegerValue) right).value());
      case BoundValue.DoubleValue l ->
          ScalarFunctions.compareDouble(
              operator, l.value(), ((BoundValue.DoubleValue) right).value());
      case BoundValue.FloatValue l ->
          ScalarFunctions.compareFloat(
              operator, l.value(), ((BoundValue.FloatValue) right).value());
      case BoundValue.DateValue l ->
          ScalarFunctions.compareDate(operator, l.days(), ((BoundValue.DateValue) right).days());
      // A timestamp compares as its stored INT64 value.
      case BoundValue.TimestampValue l ->
          IntegerScalars.compare(
              operator,
              LogicalTypeId.INT64,
              l.value(),
              ((BoundValue.TimestampValue) right).value());
      // The normalized order.
      case BoundValue.IntervalValue l -> {
        BoundValue.IntervalValue r = (BoundValue.IntervalValue) right;
        yield IntegerScalars.compare(
            operator,
            LogicalTypeId.INT64,
            IntervalMath.compare(word0(l), l.micros(), word0(r), r.micros()),
            0);
      }
      case BoundValue.BooleanValue l ->
          ScalarFunctions.compareBool(
              operator, l.value(), ((BoundValue.BooleanValue) right).value());
      case BoundValue.StringValue l ->
          ScalarFunctions.compareStrings(
              operator, l.value(), ((BoundValue.StringValue) right).value());
      case BoundValue.NullValue ignored -> throw new IllegalStateException("null operand");
      case BoundValue.Int128Value _, BoundValue.Uint128Value _, BoundValue.DecimalValue _ ->
          throw new IllegalStateException("exact operand outside the exact comparison");
      // BLOB compares as unsigned bytes and UUID as its stored signed INT128.
      case BoundValue.BlobValue l ->
          ScalarFunctions.compareStrings(
              operator, l.value(), ((BoundValue.BlobValue) right).value());
      case BoundValue.UuidValue l -> {
        BoundValue.UuidValue r = (BoundValue.UuidValue) right;
        int order =
            l.high() != r.high()
                ? Long.compare(l.high(), r.high())
                : Long.compareUnsigned(l.low(), r.low());
        yield IntegerScalars.compare(operator, LogicalTypeId.INT64, order, 0);
      }
      case BoundValue.StringListValue ignored -> throw new IllegalStateException("list operand");
      case BoundValue.ListValue ignored -> throw new IllegalStateException("list operand");
    };
  }

  private static byte triState(BoundValue value) {
    if (value instanceof BoundValue.BooleanValue bool) {
      return bool.value() ? ScalarFunctions.TRUE : ScalarFunctions.FALSE;
    }
    return ScalarFunctions.NULL;
  }

  private static BoundValue fromTriState(byte value) {
    return value == ScalarFunctions.NULL
        ? new BoundValue.NullValue()
        : new BoundValue.BooleanValue(value == ScalarFunctions.TRUE);
  }
}
