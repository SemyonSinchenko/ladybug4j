package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ArithmeticDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.CastDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;

/**
 * Per-value integer operations over any integer width, for bind-time constant folding: each call
 * dispatches once on the type and runs the width's definition. Values are widened to {@code long}:
 * sign-extended for signed types, zero-extended for narrow unsigned types, and the unsigned bit
 * pattern for {@code UINT64}; results come back in the same form. {@code SERIAL} has the {@code
 * INT64} physical type and uses its definitions, as native does.
 *
 * <p>Not a hot path: it allocates an {@link ErrorSink} per call.
 */
public final class IntegerScalars {

  private IntegerScalars() {}

  private enum ArithmeticOperator {
    ADD,
    SUBTRACT,
    MULTIPLY,
    DIVIDE,
    MODULO
  }

  private enum ComparisonOperator {
    EQUALS,
    NOT_EQUALS,
    LESS_THAN,
    LESS_THAN_EQUALS,
    GREATER_THAN,
    GREATER_THAN_EQUALS
  }

  private static ArithmeticOperator arithmeticOperator(ScalarImplementation operator) {
    return switch (operator) {
      case ADD -> ArithmeticOperator.ADD;
      case SUBTRACT -> ArithmeticOperator.SUBTRACT;
      case MULTIPLY -> ArithmeticOperator.MULTIPLY;
      case DIVIDE -> ArithmeticOperator.DIVIDE;
      case MODULO -> ArithmeticOperator.MODULO;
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
          throw new IllegalArgumentException(operator + " is not integer arithmetic");
    };
  }

  private static ComparisonOperator comparisonOperator(ScalarImplementation operator) {
    return switch (operator) {
      case EQUALS -> ComparisonOperator.EQUALS;
      case NOT_EQUALS -> ComparisonOperator.NOT_EQUALS;
      case LESS_THAN -> ComparisonOperator.LESS_THAN;
      case LESS_THAN_EQUALS -> ComparisonOperator.LESS_THAN_EQUALS;
      case GREATER_THAN -> ComparisonOperator.GREATER_THAN;
      case GREATER_THAN_EQUALS -> ComparisonOperator.GREATER_THAN_EQUALS;
      case UNIMPLEMENTED,
          PLUGIN,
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
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /**
   * The checked {@code + - * / %} of the integer type {@code type} over widened values, through the
   * width's definition.
   *
   * @throws FunctionValueException with native's message on overflow or a zero divisor
   */
  public static long arithmetic(
      ScalarImplementation implementation, LogicalTypeId type, long left, long right) {
    ArithmeticOperator operator = arithmeticOperator(implementation);
    ErrorSink errors = new ErrorSink();
    long result =
        switch (type.physicalType()) {
          case INT64 ->
              switch (operator) {
                case ADD -> ArithmeticDefinitions.add(left, right, errors);
                case SUBTRACT -> ArithmeticDefinitions.subtract(left, right, errors);
                case MULTIPLY -> ArithmeticDefinitions.multiply(left, right, errors);
                case DIVIDE -> ArithmeticDefinitions.divide(left, right, errors);
                case MODULO -> ArithmeticDefinitions.modulo(left, right, errors);
              };
          case INT32 ->
              (long)
                  switch (operator) {
                    case ADD -> ArithmeticDefinitions.addInt32((int) left, (int) right, errors);
                    case SUBTRACT ->
                        ArithmeticDefinitions.subtractInt32((int) left, (int) right, errors);
                    case MULTIPLY ->
                        ArithmeticDefinitions.multiplyInt32((int) left, (int) right, errors);
                    case DIVIDE ->
                        ArithmeticDefinitions.divideInt32((int) left, (int) right, errors);
                    case MODULO ->
                        ArithmeticDefinitions.moduloInt32((int) left, (int) right, errors);
                  };
          case INT16 ->
              (long)
                  switch (operator) {
                    case ADD -> ArithmeticDefinitions.addInt16((short) left, (short) right, errors);
                    case SUBTRACT ->
                        ArithmeticDefinitions.subtractInt16((short) left, (short) right, errors);
                    case MULTIPLY ->
                        ArithmeticDefinitions.multiplyInt16((short) left, (short) right, errors);
                    case DIVIDE ->
                        ArithmeticDefinitions.divideInt16((short) left, (short) right, errors);
                    case MODULO ->
                        ArithmeticDefinitions.moduloInt16((short) left, (short) right, errors);
                  };
          case INT8 ->
              (long)
                  switch (operator) {
                    case ADD -> ArithmeticDefinitions.addInt8((byte) left, (byte) right, errors);
                    case SUBTRACT ->
                        ArithmeticDefinitions.subtractInt8((byte) left, (byte) right, errors);
                    case MULTIPLY ->
                        ArithmeticDefinitions.multiplyInt8((byte) left, (byte) right, errors);
                    case DIVIDE ->
                        ArithmeticDefinitions.divideInt8((byte) left, (byte) right, errors);
                    case MODULO ->
                        ArithmeticDefinitions.moduloInt8((byte) left, (byte) right, errors);
                  };
          case UINT64 ->
              switch (operator) {
                case ADD -> ArithmeticDefinitions.addUInt64(left, right, errors);
                case SUBTRACT -> ArithmeticDefinitions.subtractUInt64(left, right, errors);
                case MULTIPLY -> ArithmeticDefinitions.multiplyUInt64(left, right, errors);
                case DIVIDE -> ArithmeticDefinitions.divideUInt64(left, right, errors);
                case MODULO -> ArithmeticDefinitions.moduloUInt64(left, right, errors);
              };
          case UINT32 ->
              Integer.toUnsignedLong(
                  switch (operator) {
                    case ADD -> ArithmeticDefinitions.addUInt32((int) left, (int) right, errors);
                    case SUBTRACT ->
                        ArithmeticDefinitions.subtractUInt32((int) left, (int) right, errors);
                    case MULTIPLY ->
                        ArithmeticDefinitions.multiplyUInt32((int) left, (int) right, errors);
                    case DIVIDE ->
                        ArithmeticDefinitions.divideUInt32((int) left, (int) right, errors);
                    case MODULO ->
                        ArithmeticDefinitions.moduloUInt32((int) left, (int) right, errors);
                  });
          case UINT16 ->
              Short.toUnsignedLong(
                  switch (operator) {
                    case ADD ->
                        ArithmeticDefinitions.addUInt16((short) left, (short) right, errors);
                    case SUBTRACT ->
                        ArithmeticDefinitions.subtractUInt16((short) left, (short) right, errors);
                    case MULTIPLY ->
                        ArithmeticDefinitions.multiplyUInt16((short) left, (short) right, errors);
                    case DIVIDE ->
                        ArithmeticDefinitions.divideUInt16((short) left, (short) right, errors);
                    case MODULO ->
                        ArithmeticDefinitions.moduloUInt16((short) left, (short) right, errors);
                  });
          case UINT8 ->
              Byte.toUnsignedLong(
                  switch (operator) {
                    case ADD -> ArithmeticDefinitions.addUInt8((byte) left, (byte) right, errors);
                    case SUBTRACT ->
                        ArithmeticDefinitions.subtractUInt8((byte) left, (byte) right, errors);
                    case MULTIPLY ->
                        ArithmeticDefinitions.multiplyUInt8((byte) left, (byte) right, errors);
                    case DIVIDE ->
                        ArithmeticDefinitions.divideUInt8((byte) left, (byte) right, errors);
                    case MODULO ->
                        ArithmeticDefinitions.moduloUInt8((byte) left, (byte) right, errors);
                  });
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
              throw new IllegalArgumentException(type + " has no integer arithmetic");
        };
    if (errors.takeFailure()) {
      throw switch (type.physicalType()) {
        case INT64 ->
            switch (operator) {
              case ADD -> ArithmeticDefinitions.addFailure(left, right);
              case SUBTRACT -> ArithmeticDefinitions.subtractFailure(left, right);
              case MULTIPLY -> ArithmeticDefinitions.multiplyFailure(left, right);
              case DIVIDE -> ArithmeticDefinitions.divideFailure(left, right);
              case MODULO -> ArithmeticDefinitions.moduloFailure(left, right);
            };
        case INT32 ->
            switch (operator) {
              case ADD -> ArithmeticDefinitions.addInt32Failure((int) left, (int) right);
              case SUBTRACT -> ArithmeticDefinitions.subtractInt32Failure((int) left, (int) right);
              case MULTIPLY -> ArithmeticDefinitions.multiplyInt32Failure((int) left, (int) right);
              case DIVIDE -> ArithmeticDefinitions.divideInt32Failure((int) left, (int) right);
              case MODULO -> ArithmeticDefinitions.moduloInt32Failure((int) left, (int) right);
            };
        case INT16 ->
            switch (operator) {
              case ADD -> ArithmeticDefinitions.addInt16Failure((short) left, (short) right);
              case SUBTRACT ->
                  ArithmeticDefinitions.subtractInt16Failure((short) left, (short) right);
              case MULTIPLY ->
                  ArithmeticDefinitions.multiplyInt16Failure((short) left, (short) right);
              case DIVIDE -> ArithmeticDefinitions.divideInt16Failure((short) left, (short) right);
              case MODULO -> ArithmeticDefinitions.moduloInt16Failure((short) left, (short) right);
            };
        case INT8 ->
            switch (operator) {
              case ADD -> ArithmeticDefinitions.addInt8Failure((byte) left, (byte) right);
              case SUBTRACT -> ArithmeticDefinitions.subtractInt8Failure((byte) left, (byte) right);
              case MULTIPLY -> ArithmeticDefinitions.multiplyInt8Failure((byte) left, (byte) right);
              case DIVIDE -> ArithmeticDefinitions.divideInt8Failure((byte) left, (byte) right);
              case MODULO -> ArithmeticDefinitions.moduloInt8Failure((byte) left, (byte) right);
            };
        case UINT64 ->
            switch (operator) {
              case ADD -> ArithmeticDefinitions.addUInt64Failure(left, right);
              case SUBTRACT -> ArithmeticDefinitions.subtractUInt64Failure(left, right);
              case MULTIPLY -> ArithmeticDefinitions.multiplyUInt64Failure(left, right);
              case DIVIDE -> ArithmeticDefinitions.divideUInt64Failure(left, right);
              case MODULO -> ArithmeticDefinitions.moduloUInt64Failure(left, right);
            };
        case UINT32 ->
            switch (operator) {
              case ADD -> ArithmeticDefinitions.addUInt32Failure((int) left, (int) right);
              case SUBTRACT -> ArithmeticDefinitions.subtractUInt32Failure((int) left, (int) right);
              case MULTIPLY -> ArithmeticDefinitions.multiplyUInt32Failure((int) left, (int) right);
              case DIVIDE -> ArithmeticDefinitions.divideUInt32Failure((int) left, (int) right);
              case MODULO -> ArithmeticDefinitions.moduloUInt32Failure((int) left, (int) right);
            };
        case UINT16 ->
            switch (operator) {
              case ADD -> ArithmeticDefinitions.addUInt16Failure((short) left, (short) right);
              case SUBTRACT ->
                  ArithmeticDefinitions.subtractUInt16Failure((short) left, (short) right);
              case MULTIPLY ->
                  ArithmeticDefinitions.multiplyUInt16Failure((short) left, (short) right);
              case DIVIDE -> ArithmeticDefinitions.divideUInt16Failure((short) left, (short) right);
              case MODULO -> ArithmeticDefinitions.moduloUInt16Failure((short) left, (short) right);
            };
        case UINT8 ->
            switch (operator) {
              case ADD -> ArithmeticDefinitions.addUInt8Failure((byte) left, (byte) right);
              case SUBTRACT ->
                  ArithmeticDefinitions.subtractUInt8Failure((byte) left, (byte) right);
              case MULTIPLY ->
                  ArithmeticDefinitions.multiplyUInt8Failure((byte) left, (byte) right);
              case DIVIDE -> ArithmeticDefinitions.divideUInt8Failure((byte) left, (byte) right);
              case MODULO -> ArithmeticDefinitions.moduloUInt8Failure((byte) left, (byte) right);
            };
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
            throw new IllegalStateException(type.name());
      };
    }
    return result;
  }

  /**
   * The negation of a widened value of the integer type, checked: a signed minimum and a non-zero
   * unsigned value fail.
   *
   * @throws FunctionValueException with native's message on overflow
   */
  public static long negate(LogicalTypeId type, long operand) {
    ErrorSink errors = new ErrorSink();
    long result =
        switch (type.physicalType()) {
          case INT64 -> ArithmeticDefinitions.negate(operand, errors);
          case INT32 -> (long) ArithmeticDefinitions.negateInt32((int) operand, errors);
          case INT16 -> (long) ArithmeticDefinitions.negateInt16((short) operand, errors);
          case INT8 -> (long) ArithmeticDefinitions.negateInt8((byte) operand, errors);
          case UINT64 -> ArithmeticDefinitions.negateUInt64(operand, errors);
          case UINT32 ->
              Integer.toUnsignedLong(ArithmeticDefinitions.negateUInt32((int) operand, errors));
          case UINT16 ->
              Short.toUnsignedLong(ArithmeticDefinitions.negateUInt16((short) operand, errors));
          case UINT8 ->
              Byte.toUnsignedLong(ArithmeticDefinitions.negateUInt8((byte) operand, errors));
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
              throw new IllegalArgumentException(type + " has no integer negation");
        };
    if (errors.takeFailure()) {
      throw switch (type.physicalType()) {
        case INT64 -> ArithmeticDefinitions.negateFailure(operand);
        case INT32 -> ArithmeticDefinitions.negateInt32Failure((int) operand);
        case INT16 -> ArithmeticDefinitions.negateInt16Failure((short) operand);
        case INT8 -> ArithmeticDefinitions.negateInt8Failure((byte) operand);
        case UINT64 -> ArithmeticDefinitions.negateUInt64Failure(operand);
        case UINT32 -> ArithmeticDefinitions.negateUInt32Failure((int) operand);
        case UINT16 -> ArithmeticDefinitions.negateUInt16Failure((short) operand);
        case UINT8 -> ArithmeticDefinitions.negateUInt8Failure((byte) operand);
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
            throw new IllegalStateException(type.name());
      };
    }
    return result;
  }

  /** The comparison of two widened values of the integer type, through the width's definition. */
  public static boolean compare(
      ScalarImplementation implementation, LogicalTypeId type, long left, long right) {
    ComparisonOperator operator = comparisonOperator(implementation);
    return switch (type.physicalType()) {
      case INT64 ->
          switch (operator) {
            case EQUALS -> ComparisonDefinitions.equalsInt64(left, right);
            case NOT_EQUALS -> ComparisonDefinitions.notEqualsInt64(left, right);
            case LESS_THAN -> ComparisonDefinitions.lessThanInt64(left, right);
            case LESS_THAN_EQUALS -> ComparisonDefinitions.lessThanEqualsInt64(left, right);
            case GREATER_THAN -> ComparisonDefinitions.greaterThanInt64(left, right);
            case GREATER_THAN_EQUALS -> ComparisonDefinitions.greaterThanEqualsInt64(left, right);
          };
      case INT32 ->
          switch (operator) {
            case EQUALS -> ComparisonDefinitions.equalsInt32((int) left, (int) right);
            case NOT_EQUALS -> ComparisonDefinitions.notEqualsInt32((int) left, (int) right);
            case LESS_THAN -> ComparisonDefinitions.lessThanInt32((int) left, (int) right);
            case LESS_THAN_EQUALS ->
                ComparisonDefinitions.lessThanEqualsInt32((int) left, (int) right);
            case GREATER_THAN -> ComparisonDefinitions.greaterThanInt32((int) left, (int) right);
            case GREATER_THAN_EQUALS ->
                ComparisonDefinitions.greaterThanEqualsInt32((int) left, (int) right);
          };
      case INT16 ->
          switch (operator) {
            case EQUALS -> ComparisonDefinitions.equalsInt16((short) left, (short) right);
            case NOT_EQUALS -> ComparisonDefinitions.notEqualsInt16((short) left, (short) right);
            case LESS_THAN -> ComparisonDefinitions.lessThanInt16((short) left, (short) right);
            case LESS_THAN_EQUALS ->
                ComparisonDefinitions.lessThanEqualsInt16((short) left, (short) right);
            case GREATER_THAN ->
                ComparisonDefinitions.greaterThanInt16((short) left, (short) right);
            case GREATER_THAN_EQUALS ->
                ComparisonDefinitions.greaterThanEqualsInt16((short) left, (short) right);
          };
      case INT8 ->
          switch (operator) {
            case EQUALS -> ComparisonDefinitions.equalsInt8((byte) left, (byte) right);
            case NOT_EQUALS -> ComparisonDefinitions.notEqualsInt8((byte) left, (byte) right);
            case LESS_THAN -> ComparisonDefinitions.lessThanInt8((byte) left, (byte) right);
            case LESS_THAN_EQUALS ->
                ComparisonDefinitions.lessThanEqualsInt8((byte) left, (byte) right);
            case GREATER_THAN -> ComparisonDefinitions.greaterThanInt8((byte) left, (byte) right);
            case GREATER_THAN_EQUALS ->
                ComparisonDefinitions.greaterThanEqualsInt8((byte) left, (byte) right);
          };
      case UINT64 ->
          switch (operator) {
            case EQUALS -> ComparisonDefinitions.equalsUInt64(left, right);
            case NOT_EQUALS -> ComparisonDefinitions.notEqualsUInt64(left, right);
            case LESS_THAN -> ComparisonDefinitions.lessThanUInt64(left, right);
            case LESS_THAN_EQUALS -> ComparisonDefinitions.lessThanEqualsUInt64(left, right);
            case GREATER_THAN -> ComparisonDefinitions.greaterThanUInt64(left, right);
            case GREATER_THAN_EQUALS -> ComparisonDefinitions.greaterThanEqualsUInt64(left, right);
          };
      case UINT32 ->
          switch (operator) {
            case EQUALS -> ComparisonDefinitions.equalsUInt32((int) left, (int) right);
            case NOT_EQUALS -> ComparisonDefinitions.notEqualsUInt32((int) left, (int) right);
            case LESS_THAN -> ComparisonDefinitions.lessThanUInt32((int) left, (int) right);
            case LESS_THAN_EQUALS ->
                ComparisonDefinitions.lessThanEqualsUInt32((int) left, (int) right);
            case GREATER_THAN -> ComparisonDefinitions.greaterThanUInt32((int) left, (int) right);
            case GREATER_THAN_EQUALS ->
                ComparisonDefinitions.greaterThanEqualsUInt32((int) left, (int) right);
          };
      case UINT16 ->
          switch (operator) {
            case EQUALS -> ComparisonDefinitions.equalsUInt16((short) left, (short) right);
            case NOT_EQUALS -> ComparisonDefinitions.notEqualsUInt16((short) left, (short) right);
            case LESS_THAN -> ComparisonDefinitions.lessThanUInt16((short) left, (short) right);
            case LESS_THAN_EQUALS ->
                ComparisonDefinitions.lessThanEqualsUInt16((short) left, (short) right);
            case GREATER_THAN ->
                ComparisonDefinitions.greaterThanUInt16((short) left, (short) right);
            case GREATER_THAN_EQUALS ->
                ComparisonDefinitions.greaterThanEqualsUInt16((short) left, (short) right);
          };
      case UINT8 ->
          switch (operator) {
            case EQUALS -> ComparisonDefinitions.equalsUInt8((byte) left, (byte) right);
            case NOT_EQUALS -> ComparisonDefinitions.notEqualsUInt8((byte) left, (byte) right);
            case LESS_THAN -> ComparisonDefinitions.lessThanUInt8((byte) left, (byte) right);
            case LESS_THAN_EQUALS ->
                ComparisonDefinitions.lessThanEqualsUInt8((byte) left, (byte) right);
            case GREATER_THAN -> ComparisonDefinitions.greaterThanUInt8((byte) left, (byte) right);
            case GREATER_THAN_EQUALS ->
                ComparisonDefinitions.greaterThanEqualsUInt8((byte) left, (byte) right);
          };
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
          throw new IllegalArgumentException(type + " has no integer comparison");
    };
  }

  /**
   * The cast of a widened value of the integer type {@code source} to the integer type {@code
   * target}, through the cast definitions. A signed or narrow unsigned source value is exact as a
   * signed {@code long}, and native's message renders the same decimal, so those sources use the
   * {@code INT64}-source definitions; {@code UINT64} values use the {@code UINT64}-source ones.
   *
   * @throws FunctionValueException with native's message for a value outside the target range
   */
  public static long cast(LogicalTypeId source, LogicalTypeId target, long value) {
    boolean unsignedSource = source.physicalType() == PhysicalTypeId.UINT64;
    ErrorSink errors = new ErrorSink();
    long result =
        switch (target.physicalType()) {
          case INT64 ->
              (unsignedSource
                  ? CastDefinitions.castUInt64ToInt64(value, errors)
                  : CastDefinitions.castInt64ToInt64(value));
          case INT32 ->
              (long)
                  (unsignedSource
                      ? CastDefinitions.castUInt64ToInt32(value, errors)
                      : CastDefinitions.castInt64ToInt32(value, errors));
          case INT16 ->
              (long)
                  (unsignedSource
                      ? CastDefinitions.castUInt64ToInt16(value, errors)
                      : CastDefinitions.castInt64ToInt16(value, errors));
          case INT8 ->
              (long)
                  (unsignedSource
                      ? CastDefinitions.castUInt64ToInt8(value, errors)
                      : CastDefinitions.castInt64ToInt8(value, errors));
          case UINT64 ->
              (unsignedSource
                  ? CastDefinitions.castUInt64ToUInt64(value)
                  : CastDefinitions.castInt64ToUInt64(value, errors));
          case UINT32 ->
              Integer.toUnsignedLong(
                  (unsignedSource
                      ? CastDefinitions.castUInt64ToUInt32(value, errors)
                      : CastDefinitions.castInt64ToUInt32(value, errors)));
          case UINT16 ->
              Short.toUnsignedLong(
                  (unsignedSource
                      ? CastDefinitions.castUInt64ToUInt16(value, errors)
                      : CastDefinitions.castInt64ToUInt16(value, errors)));
          case UINT8 ->
              Byte.toUnsignedLong(
                  (unsignedSource
                      ? CastDefinitions.castUInt64ToUInt8(value, errors)
                      : CastDefinitions.castInt64ToUInt8(value, errors)));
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
              throw new IllegalArgumentException(target + " is not an integer cast target");
        };
    if (errors.takeFailure()) {
      throw switch (target.physicalType()) {
        case INT64 -> CastDefinitions.castUInt64ToInt64Failure(value);
        case INT32 ->
            unsignedSource
                ? CastDefinitions.castUInt64ToInt32Failure(value)
                : CastDefinitions.castInt64ToInt32Failure(value);
        case INT16 ->
            unsignedSource
                ? CastDefinitions.castUInt64ToInt16Failure(value)
                : CastDefinitions.castInt64ToInt16Failure(value);
        case INT8 ->
            unsignedSource
                ? CastDefinitions.castUInt64ToInt8Failure(value)
                : CastDefinitions.castInt64ToInt8Failure(value);
        case UINT64 -> CastDefinitions.castInt64ToUInt64Failure(value);
        case UINT32 ->
            unsignedSource
                ? CastDefinitions.castUInt64ToUInt32Failure(value)
                : CastDefinitions.castInt64ToUInt32Failure(value);
        case UINT16 ->
            unsignedSource
                ? CastDefinitions.castUInt64ToUInt16Failure(value)
                : CastDefinitions.castInt64ToUInt16Failure(value);
        case UINT8 ->
            unsignedSource
                ? CastDefinitions.castUInt64ToUInt8Failure(value)
                : CastDefinitions.castInt64ToUInt8Failure(value);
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
            throw new IllegalStateException(target.name());
      };
    }
    return result;
  }
}
