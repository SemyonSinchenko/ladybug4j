package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ArithmeticDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.BooleanDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.NullDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.StringDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Per-value implementations of the benchmark functions with native {@code v0.22.1} semantics. They
 * serve bind-time constant folding and are the semantic reference for later vectorized and
 * generated evaluation. Inputs are primitives or immutable byte constants with explicit null flags;
 * nothing is boxed.
 *
 * <p>Three-valued boolean results use {@link #FALSE}, {@link #TRUE}, and {@link #NULL}.
 */
public final class ScalarFunctions {

  public static final byte FALSE = 0;
  public static final byte TRUE = 1;
  public static final byte NULL = -1;

  private ScalarFunctions() {}

  /** A three-valued result: {@link #NULL} when an input is null, else the boolean. */
  public static byte result(boolean anyNull, boolean value) {
    return anyNull ? NULL : value ? TRUE : FALSE;
  }

  /** Comparison of two {@code INT64} values. */
  public static boolean compareInt64(ScalarImplementation operator, long left, long right) {
    return switch (operator) {
      case EQUALS -> ComparisonDefinitions.equalsInt64(left, right);
      case NOT_EQUALS -> ComparisonDefinitions.notEqualsInt64(left, right);
      case LESS_THAN -> ComparisonDefinitions.lessThanInt64(left, right);
      case LESS_THAN_EQUALS -> ComparisonDefinitions.lessThanEqualsInt64(left, right);
      case GREATER_THAN -> ComparisonDefinitions.greaterThanInt64(left, right);
      case GREATER_THAN_EQUALS -> ComparisonDefinitions.greaterThanEqualsInt64(left, right);
      case UNIMPLEMENTED,
          PLUGIN,
          AND,
          NOT,
          IS_NOT_NULL,
          OR,
          IS_NULL,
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
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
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
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_REPLACE_RAW,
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
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /** Comparison of two {@code DATE} day counts. */
  public static boolean compareDate(ScalarImplementation operator, int left, int right) {
    return switch (operator) {
      case EQUALS -> ComparisonDefinitions.equalsInt32(left, right);
      case NOT_EQUALS -> ComparisonDefinitions.notEqualsInt32(left, right);
      case LESS_THAN -> ComparisonDefinitions.lessThanInt32(left, right);
      case LESS_THAN_EQUALS -> ComparisonDefinitions.lessThanEqualsInt32(left, right);
      case GREATER_THAN -> ComparisonDefinitions.greaterThanInt32(left, right);
      case GREATER_THAN_EQUALS -> ComparisonDefinitions.greaterThanEqualsInt32(left, right);
      case UNIMPLEMENTED,
          PLUGIN,
          AND,
          NOT,
          IS_NOT_NULL,
          OR,
          IS_NULL,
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
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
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
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_REPLACE_RAW,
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
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /** Comparison of two {@code BOOL} values; native orders {@code false} before {@code true}. */
  public static boolean compareBool(ScalarImplementation operator, boolean left, boolean right) {
    return switch (operator) {
      case EQUALS -> ComparisonDefinitions.equalsBool(left, right);
      case NOT_EQUALS -> ComparisonDefinitions.notEqualsBool(left, right);
      case LESS_THAN -> ComparisonDefinitions.lessThanBool(left, right);
      case LESS_THAN_EQUALS -> ComparisonDefinitions.lessThanEqualsBool(left, right);
      case GREATER_THAN -> ComparisonDefinitions.greaterThanBool(left, right);
      case GREATER_THAN_EQUALS -> ComparisonDefinitions.greaterThanEqualsBool(left, right);
      case UNIMPLEMENTED,
          PLUGIN,
          AND,
          NOT,
          IS_NOT_NULL,
          OR,
          IS_NULL,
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
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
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
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_REPLACE_RAW,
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
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /**
   * IEEE comparison of two {@code DOUBLE} values: {@code -0.0 = 0.0}, and a NaN operand makes
   * {@code <>} true and the other five false. Native computes {@code <} and {@code <=} as negations
   * that are true for NaN; Ladybug4j does not copy that.
   */
  public static boolean compareDouble(ScalarImplementation operator, double left, double right) {
    return switch (operator) {
      case EQUALS -> ComparisonDefinitions.equalsDouble(left, right);
      case NOT_EQUALS -> ComparisonDefinitions.notEqualsDouble(left, right);
      case GREATER_THAN -> ComparisonDefinitions.greaterThanDouble(left, right);
      case GREATER_THAN_EQUALS -> ComparisonDefinitions.greaterThanEqualsDouble(left, right);
      case LESS_THAN -> ComparisonDefinitions.lessThanDouble(left, right);
      case LESS_THAN_EQUALS -> ComparisonDefinitions.lessThanEqualsDouble(left, right);
      case UNIMPLEMENTED,
          PLUGIN,
          AND,
          NOT,
          IS_NOT_NULL,
          OR,
          IS_NULL,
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
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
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
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_REPLACE_RAW,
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
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /** {@link #compareDouble} for {@code FLOAT}, through the {@code FLOAT} definitions. */
  public static boolean compareFloat(ScalarImplementation operator, float left, float right) {
    return switch (operator) {
      case EQUALS -> ComparisonDefinitions.equalsFloat(left, right);
      case NOT_EQUALS -> ComparisonDefinitions.notEqualsFloat(left, right);
      case GREATER_THAN -> ComparisonDefinitions.greaterThanFloat(left, right);
      case GREATER_THAN_EQUALS -> ComparisonDefinitions.greaterThanEqualsFloat(left, right);
      case LESS_THAN -> ComparisonDefinitions.lessThanFloat(left, right);
      case LESS_THAN_EQUALS -> ComparisonDefinitions.lessThanEqualsFloat(left, right);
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
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_REPLACE_RAW,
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
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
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
          CAST_TO_TIMESTAMP_TZ ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /**
   * Comparison of two internal IDs, ordered by table ID, then offset (native {@code internalID_t}).
   */
  public static boolean compareInternalId(
      ScalarImplementation operator,
      long leftTableId,
      long leftOffset,
      long rightTableId,
      long rightOffset) {
    return switch (operator) {
      case EQUALS ->
          ComparisonDefinitions.equalsInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case NOT_EQUALS ->
          ComparisonDefinitions.notEqualsInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case LESS_THAN ->
          ComparisonDefinitions.lessThanInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case LESS_THAN_EQUALS ->
          ComparisonDefinitions.lessThanEqualsInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case GREATER_THAN ->
          ComparisonDefinitions.greaterThanInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case GREATER_THAN_EQUALS ->
          ComparisonDefinitions.greaterThanEqualsInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case UNIMPLEMENTED,
          PLUGIN,
          AND,
          NOT,
          IS_NOT_NULL,
          OR,
          IS_NULL,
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
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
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
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_REPLACE_RAW,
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
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /**
   * The native {@code internalID_t} order over two ID pairs: table ID, then offset, both unsigned.
   */
  public static int compareInternalIds(
      long leftTableId, long leftOffset, long rightTableId, long rightOffset) {
    int order = Long.compareUnsigned(leftTableId, rightTableId);
    if (order == 0) {
      order = Long.compareUnsigned(leftOffset, rightOffset);
    }
    return order;
  }

  /**
   * Comparison of two byte strings: native {@code string_t} compares the shared prefix bytewise as
   * unsigned bytes, then the lengths.
   */
  public static boolean compareStrings(
      ScalarImplementation operator, Utf8Constant left, Utf8Constant right) {
    return switch (operator) {
      case EQUALS ->
          ComparisonDefinitions.equalsString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case NOT_EQUALS ->
          ComparisonDefinitions.notEqualsString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case LESS_THAN ->
          ComparisonDefinitions.lessThanString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case LESS_THAN_EQUALS ->
          ComparisonDefinitions.lessThanEqualsString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case GREATER_THAN ->
          ComparisonDefinitions.greaterThanString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case GREATER_THAN_EQUALS ->
          ComparisonDefinitions.greaterThanEqualsString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case UNIMPLEMENTED,
          PLUGIN,
          AND,
          NOT,
          IS_NOT_NULL,
          OR,
          IS_NULL,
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
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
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
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_REPLACE_RAW,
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
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /** Native {@code string_t} ordering over two bounded byte ranges starting at offset zero. */
  public static int compareBytes(
      MemorySegment left, int leftLength, MemorySegment right, int rightLength) {
    return compareBytes(left, 0, leftLength, right, 0, rightLength);
  }

  /**
   * Native {@code string_t} ordering over the byte ranges {@code [leftOffset, leftOffset +
   * leftLength)} and {@code [rightOffset, rightOffset + rightLength)}: the shared prefix compares
   * as unsigned bytes, then the shorter string orders first. The segments bound every read.
   */
  public static int compareBytes(
      MemorySegment left,
      long leftOffset,
      int leftLength,
      MemorySegment right,
      long rightOffset,
      int rightLength) {
    int shared = Math.min(leftLength, rightLength);
    int i = 0;
    // Eight bytes at a time: the first differing byte decides, and on little-endian words the
    // byte-reversed words order as their bytes do.
    for (; i + Long.BYTES <= shared; i += Long.BYTES) {
      long leftWord = left.get(NativeLayouts.LE_LONG, leftOffset + i);
      long rightWord = right.get(NativeLayouts.LE_LONG, rightOffset + i);
      if (leftWord != rightWord) {
        return Long.compareUnsigned(Long.reverseBytes(leftWord), Long.reverseBytes(rightWord)) < 0
            ? -1
            : 1;
      }
    }
    for (; i < shared; i++) {
      int order =
          Integer.compare(
              Byte.toUnsignedInt(left.get(ValueLayout.JAVA_BYTE, leftOffset + i)),
              Byte.toUnsignedInt(right.get(ValueLayout.JAVA_BYTE, rightOffset + i)));
      if (order != 0) {
        return order;
      }
    }
    return Integer.compare(leftLength, rightLength);
  }

  /**
   * Native {@code string_t} equality over the byte ranges {@code [leftOffset, leftOffset +
   * leftLength)} and {@code [rightOffset, rightOffset + rightLength)}: exactly when {@link
   * #compareBytes} returns zero. Different lengths decide without reading a byte; equal lengths
   * compare eight, then four bytes at a time. The segments bound every read.
   */
  public static boolean equalBytes(
      MemorySegment left,
      long leftOffset,
      int leftLength,
      MemorySegment right,
      long rightOffset,
      int rightLength) {
    if (leftLength != rightLength) {
      return false;
    }
    int i = 0;
    for (; i + Long.BYTES <= leftLength; i += Long.BYTES) {
      if (left.get(NativeLayouts.LE_LONG, leftOffset + i)
          != right.get(NativeLayouts.LE_LONG, rightOffset + i)) {
        return false;
      }
    }
    if (i + Integer.BYTES <= leftLength) {
      if (left.get(NativeLayouts.LE_INT, leftOffset + i)
          != right.get(NativeLayouts.LE_INT, rightOffset + i)) {
        return false;
      }
      i += Integer.BYTES;
    }
    for (; i < leftLength; i++) {
      if (left.get(ValueLayout.JAVA_BYTE, leftOffset + i)
          != right.get(ValueLayout.JAVA_BYTE, rightOffset + i)) {
        return false;
      }
    }
    return true;
  }

  /** Native three-valued {@code AND}: false dominates, null only when no input is false. */
  public static byte and(byte left, byte right) {
    if (left == FALSE || right == FALSE) {
      return FALSE;
    }
    if (left == NULL || right == NULL) {
      return NULL;
    }
    return BooleanDefinitions.and(true, true) ? TRUE : FALSE;
  }

  /** Native three-valued {@code OR}: true dominates, null only when no input is true. */
  public static byte or(byte left, byte right) {
    if (left == TRUE || right == TRUE) {
      return TRUE;
    }
    if (left == NULL || right == NULL) {
      return NULL;
    }
    return BooleanDefinitions.or(false, false) ? TRUE : FALSE;
  }

  /** Native {@code Not}: null for a null operand, otherwise the negation. */
  public static byte not(byte operand) {
    if (operand == NULL) {
      return NULL;
    }
    return BooleanDefinitions.not(operand == TRUE) ? TRUE : FALSE;
  }

  /**
   * {@code CONTAINS} through the shared byte-string kernel; every value contains the empty needle,
   * beyond native.
   */
  public static boolean contains(Utf8Constant haystack, Utf8Constant needle) {
    return StringDefinitions.contains(
        haystack.bytes(), 0, haystack.length(), needle.bytes(), 0, needle.length());
  }

  /** Native {@code IS_NOT_NULL}: never null itself. */
  public static boolean isNotNull(boolean isNull) {
    return NullDefinitions.isNotNull(!isNull);
  }

  /** Native {@code IS_NULL}: never null itself. */
  public static boolean isNull(boolean isNull) {
    return NullDefinitions.isNull(!isNull);
  }

  /**
   * Checked binary {@code INT64} arithmetic over two valid operands, for constant folding.
   *
   * @throws FunctionValueException native's overflow or zero-divisor error
   */
  public static long arithmetic(ScalarImplementation operator, long left, long right) {
    ErrorSink errors = new ErrorSink();
    long result =
        switch (operator) {
          case ADD -> ArithmeticDefinitions.add(left, right, errors);
          case SUBTRACT -> ArithmeticDefinitions.subtract(left, right, errors);
          case MULTIPLY -> ArithmeticDefinitions.multiply(left, right, errors);
          case DIVIDE -> ArithmeticDefinitions.divide(left, right, errors);
          case MODULO -> ArithmeticDefinitions.modulo(left, right, errors);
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
              TEXT_TO_UUID,
              COPY_TEXT,
              OCTET_LENGTH,
              DECODE,
              REGEXP_FULL_MATCH,
              REGEXP_MATCHES,
              REGEXP_REPLACE,
              REGEXP_REPLACE_RAW,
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
              CAST_TO_DOUBLE,
              CAST_TO_FLOAT,
              CAST_TO_INT128,
              CAST_TO_UINT128,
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
              CAST_TO_TIMESTAMP_TZ ->
              throw new IllegalArgumentException(operator + " is not binary arithmetic");
        };
    if (errors.takeFailure()) {
      throw operator == ScalarImplementation.ADD
          ? ArithmeticDefinitions.addFailure(left, right)
          : operator == ScalarImplementation.SUBTRACT
              ? ArithmeticDefinitions.subtractFailure(left, right)
              : operator == ScalarImplementation.MULTIPLY
                  ? ArithmeticDefinitions.multiplyFailure(left, right)
                  : operator == ScalarImplementation.DIVIDE
                      ? ArithmeticDefinitions.divideFailure(left, right)
                      : ArithmeticDefinitions.moduloFailure(left, right);
    }
    return result;
  }

  /**
   * Checked {@code INT64} negation of a valid operand, for constant folding.
   *
   * @throws FunctionValueException native's overflow error
   */
  public static long negate(long operand) {
    ErrorSink errors = new ErrorSink();
    long result = ArithmeticDefinitions.negate(operand, errors);
    if (errors.takeFailure()) {
      throw ArithmeticDefinitions.negateFailure(operand);
    }
    return result;
  }
}
