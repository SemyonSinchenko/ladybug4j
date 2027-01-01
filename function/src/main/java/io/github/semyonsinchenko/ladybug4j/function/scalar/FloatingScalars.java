package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ArithmeticDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.CastDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.Int128Definitions;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;

/**
 * Per-value {@code FLOAT} and {@code DOUBLE} operations for constant folding, through the floating
 * definitions: arithmetic, negation, {@code ^}, and the casts between integer and floating types.
 * Integer values are widened to {@code long} as {@link IntegerScalars} holds them: sign-extended,
 * zero-extended for narrow unsigned types, the bit pattern for {@code UINT64}.
 */
public final class FloatingScalars {

  private FloatingScalars() {}

  /** {@code + - * / %} over two {@code DOUBLE} values. */
  public static double arithmetic(ScalarImplementation operator, double left, double right) {
    return switch (operator) {
      case ADD -> ArithmeticDefinitions.addDouble(left, right);
      case SUBTRACT -> ArithmeticDefinitions.subtractDouble(left, right);
      case MULTIPLY -> ArithmeticDefinitions.multiplyDouble(left, right);
      case DIVIDE -> ArithmeticDefinitions.divideDouble(left, right);
      case MODULO -> ArithmeticDefinitions.moduloDouble(left, right);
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
          DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DATE_DIFF,
          TIMESTAMP_DIFF,
          TEMPORAL_PART,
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
          PARSE_TIMESTAMP_TEXT,
          DECIMAL_MULTIPLY,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          CAST_TO_DECIMAL,
          DECIMAL_UPSCALE,
          DECIMAL_DOWNSCALE,
          CAST_FROM_DECIMAL,
          DECIMAL_EQUALS,
          DECIMAL_NOT_EQUALS,
          DECIMAL_LESS_THAN,
          DECIMAL_LESS_THAN_EQUALS,
          DECIMAL_GREATER_THAN,
          DECIMAL_GREATER_THAN_EQUALS,
          CAST_TO_DATE,
          CAST_TO_TIMESTAMP,
          CAST_TO_TIMESTAMP_SEC,
          CAST_TO_TIMESTAMP_MS,
          CAST_TO_TIMESTAMP_NS,
          CAST_TO_TIMESTAMP_TZ,
          OFFSET,
          PROPERTIES_PACK ->
          throw new IllegalArgumentException(operator + " is not binary arithmetic");
    };
  }

  /** {@code + - * / %} over two {@code FLOAT} values. */
  public static float arithmetic(ScalarImplementation operator, float left, float right) {
    return switch (operator) {
      case ADD -> ArithmeticDefinitions.addFloat(left, right);
      case SUBTRACT -> ArithmeticDefinitions.subtractFloat(left, right);
      case MULTIPLY -> ArithmeticDefinitions.multiplyFloat(left, right);
      case DIVIDE -> ArithmeticDefinitions.divideFloat(left, right);
      case MODULO -> ArithmeticDefinitions.moduloFloat(left, right);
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
          DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DATE_DIFF,
          TIMESTAMP_DIFF,
          TEMPORAL_PART,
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
          PARSE_TIMESTAMP_TEXT,
          DECIMAL_MULTIPLY,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          CAST_TO_DECIMAL,
          DECIMAL_UPSCALE,
          DECIMAL_DOWNSCALE,
          CAST_FROM_DECIMAL,
          DECIMAL_EQUALS,
          DECIMAL_NOT_EQUALS,
          DECIMAL_LESS_THAN,
          DECIMAL_LESS_THAN_EQUALS,
          DECIMAL_GREATER_THAN,
          DECIMAL_GREATER_THAN_EQUALS,
          CAST_TO_DATE,
          CAST_TO_TIMESTAMP,
          CAST_TO_TIMESTAMP_SEC,
          CAST_TO_TIMESTAMP_MS,
          CAST_TO_TIMESTAMP_NS,
          CAST_TO_TIMESTAMP_TZ,
          OFFSET,
          PROPERTIES_PACK ->
          throw new IllegalArgumentException(operator + " is not binary arithmetic");
    };
  }

  public static double negate(double operand) {
    return ArithmeticDefinitions.negateDouble(operand);
  }

  public static float negate(float operand) {
    return ArithmeticDefinitions.negateFloat(operand);
  }

  /** {@code ^} over {@code DOUBLE}. */
  public static double power(double left, double right) {
    return ArithmeticDefinitions.powerDouble(left, right);
  }

  /** The {@code DOUBLE} of a widened value of the integer type {@code source}. */
  public static double toDouble(LogicalTypeId source, long value) {
    return source.physicalType() == PhysicalTypeId.UINT64
        ? CastDefinitions.castUInt64ToDouble(value)
        : CastDefinitions.castInt64ToDouble(value);
  }

  /** The {@code FLOAT} of a widened value of the integer type {@code source}. */
  public static float toFloat(LogicalTypeId source, long value) {
    return source.physicalType() == PhysicalTypeId.UINT64
        ? CastDefinitions.castUInt64ToFloat(value)
        : CastDefinitions.castInt64ToFloat(value);
  }

  /**
   * Native {@code CastInt128ToFloating<double>} of an {@code INT128} constant, through {@link
   * Int128Definitions#castInt128ToDouble}. Only constants fold through it.
   */
  public static double int128ToDouble(long low, long high) {
    return Int128Definitions.castInt128ToDouble(low, high);
  }

  /** Native's {@code INT128} to {@code FLOAT}: the {@code DOUBLE} conversion, then narrowed. */
  public static float int128ToFloat(long low, long high) {
    return Int128Definitions.castInt128ToFloat(low, high);
  }

  /**
   * The widened value of the integer type {@code target} of a {@code DOUBLE}.
   *
   * @throws FunctionValueException with native's message when the value or its rounding is outside
   *     the target range, or is NaN
   */
  public static long toInteger(LogicalTypeId target, double value) {
    ErrorSink errors = new ErrorSink();
    long result =
        switch (target.physicalType()) {
          case INT64 -> CastDefinitions.castDoubleToInt64(value, errors);
          case INT32 -> (long) CastDefinitions.castDoubleToInt32(value, errors);
          case INT16 -> (long) CastDefinitions.castDoubleToInt16(value, errors);
          case INT8 -> (long) CastDefinitions.castDoubleToInt8(value, errors);
          case UINT64 -> CastDefinitions.castDoubleToUInt64(value, errors);
          case UINT32 -> Integer.toUnsignedLong(CastDefinitions.castDoubleToUInt32(value, errors));
          case UINT16 -> Short.toUnsignedLong(CastDefinitions.castDoubleToUInt16(value, errors));
          case UINT8 -> Byte.toUnsignedLong(CastDefinitions.castDoubleToUInt8(value, errors));
          case ANY,
              BOOL,
              INT128,
              DOUBLE,
              FLOAT,
              INTERVAL,
              INTERNAL_ID,
              ALP_EXCEPTION_FLOAT,
              ALP_EXCEPTION_DOUBLE,
              UINT128,
              STRING,
              JSON,
              LIST,
              ARRAY,
              STRUCT,
              POINTER ->
              throw new IllegalArgumentException(target + " is not an integer type");
        };
    if (errors.takeFailure()) {
      throw switch (target.physicalType()) {
        case INT64 -> CastDefinitions.castDoubleToInt64Failure(value);
        case INT32 -> CastDefinitions.castDoubleToInt32Failure(value);
        case INT16 -> CastDefinitions.castDoubleToInt16Failure(value);
        case INT8 -> CastDefinitions.castDoubleToInt8Failure(value);
        case UINT64 -> CastDefinitions.castDoubleToUInt64Failure(value);
        case UINT32 -> CastDefinitions.castDoubleToUInt32Failure(value);
        case UINT16 -> CastDefinitions.castDoubleToUInt16Failure(value);
        case UINT8 -> CastDefinitions.castDoubleToUInt8Failure(value);
        case ANY,
            BOOL,
            INT128,
            DOUBLE,
            FLOAT,
            INTERVAL,
            INTERNAL_ID,
            ALP_EXCEPTION_FLOAT,
            ALP_EXCEPTION_DOUBLE,
            UINT128,
            STRING,
            JSON,
            LIST,
            ARRAY,
            STRUCT,
            POINTER ->
            throw new IllegalArgumentException(target + " is not an integer type");
      };
    }
    return result;
  }

  /** {@link #toInteger(LogicalTypeId, double)} of a {@code FLOAT}. */
  public static long toInteger(LogicalTypeId target, float value) {
    ErrorSink errors = new ErrorSink();
    long result =
        switch (target.physicalType()) {
          case INT64 -> CastDefinitions.castFloatToInt64(value, errors);
          case INT32 -> (long) CastDefinitions.castFloatToInt32(value, errors);
          case INT16 -> (long) CastDefinitions.castFloatToInt16(value, errors);
          case INT8 -> (long) CastDefinitions.castFloatToInt8(value, errors);
          case UINT64 -> CastDefinitions.castFloatToUInt64(value, errors);
          case UINT32 -> Integer.toUnsignedLong(CastDefinitions.castFloatToUInt32(value, errors));
          case UINT16 -> Short.toUnsignedLong(CastDefinitions.castFloatToUInt16(value, errors));
          case UINT8 -> Byte.toUnsignedLong(CastDefinitions.castFloatToUInt8(value, errors));
          case ANY,
              BOOL,
              INT128,
              DOUBLE,
              FLOAT,
              INTERVAL,
              INTERNAL_ID,
              ALP_EXCEPTION_FLOAT,
              ALP_EXCEPTION_DOUBLE,
              UINT128,
              STRING,
              JSON,
              LIST,
              ARRAY,
              STRUCT,
              POINTER ->
              throw new IllegalArgumentException(target + " is not an integer type");
        };
    if (errors.takeFailure()) {
      throw switch (target.physicalType()) {
        case INT64 -> CastDefinitions.castFloatToInt64Failure(value);
        case INT32 -> CastDefinitions.castFloatToInt32Failure(value);
        case INT16 -> CastDefinitions.castFloatToInt16Failure(value);
        case INT8 -> CastDefinitions.castFloatToInt8Failure(value);
        case UINT64 -> CastDefinitions.castFloatToUInt64Failure(value);
        case UINT32 -> CastDefinitions.castFloatToUInt32Failure(value);
        case UINT16 -> CastDefinitions.castFloatToUInt16Failure(value);
        case UINT8 -> CastDefinitions.castFloatToUInt8Failure(value);
        case ANY,
            BOOL,
            INT128,
            DOUBLE,
            FLOAT,
            INTERVAL,
            INTERNAL_ID,
            ALP_EXCEPTION_FLOAT,
            ALP_EXCEPTION_DOUBLE,
            UINT128,
            STRING,
            JSON,
            LIST,
            ARRAY,
            STRUCT,
            POINTER ->
            throw new IllegalArgumentException(target + " is not an integer type");
      };
    }
    return result;
  }
}
