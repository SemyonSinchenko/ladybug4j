package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.spi.AggregateDefinition;

/**
 * The implemented aggregate functions; {@code DISTINCT} is a property of the aggregate, not a kind.
 * {@code PLUGIN} is every plugin aggregate, evaluated by its {@link AggregateDefinition}.
 */
public enum AggregateKind {
  COUNT_STAR,
  COUNT,
  SUM,
  AVG,
  MIN,
  MAX,
  COLLECT,
  PLUGIN;

  /**
   * The kind of a bound, implemented aggregate overload.
   *
   * @throws IllegalArgumentException for an overload that is not an implemented aggregate
   */
  public static AggregateKind of(FunctionOverload overload) {
    return switch (overload.scalarImplementation()) {
      case COUNT -> overload.parameterTypes().isEmpty() ? COUNT_STAR : COUNT;
      case SUM -> SUM;
      case AVG -> AVG;
      case MIN -> MIN;
      case MAX -> MAX;
      case COLLECT -> COLLECT;
      case PLUGIN -> {
        if (!(overload.implementation() instanceof AggregateDefinition)) {
          throw new IllegalArgumentException("not an implemented aggregate: " + overload);
        }
        yield PLUGIN;
      }
      case UNIMPLEMENTED,
          EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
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
          PROPERTIES,
          OFFSET,
          PROPERTIES_PACK ->
          throw new IllegalArgumentException("not an implemented aggregate: " + overload);
    };
  }

  /**
   * The result type of this aggregate over the decimal type {@code argument}, beyond native: {@code
   * SUM} is {@code DECIMAL(38, s)}; {@code AVG} is {@code DECIMAL(38, s')} with {@code s' = max(s,
   * min(6, 38 - (p - s)))}, at least SQL Server's six fraction digits unless the argument's integer
   * digits need the room, so an average, which lies within its values' range, always fits; {@code
   * MIN} and {@code MAX} keep the argument's type.
   *
   * @throws IllegalArgumentException for another kind or a non-decimal argument
   */
  public LogicalType decimalResult(LogicalType argument) {
    if (!(argument.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo decimal)) {
      throw new IllegalArgumentException(this + " over " + argument + " has no decimal result");
    }
    int limit = LogicalType.MAX_DECIMAL_PRECISION;
    int scale = decimal.scale();
    return switch (this) {
      case SUM -> LogicalType.decimal(limit, scale);
      case AVG ->
          LogicalType.decimal(
              limit, Math.max(scale, Math.min(6, limit - (decimal.precision() - scale))));
      case MIN, MAX -> argument;
      case COUNT_STAR, COUNT, COLLECT, PLUGIN ->
          throw new IllegalArgumentException(this + " has no decimal result");
    };
  }

  /**
   * Whether a result is null when the aggregate saw no non-null argument; {@code COLLECT} then
   * returns an empty list.
   */
  public boolean nullable() {
    return switch (this) {
      case COUNT_STAR, COUNT, COLLECT -> false;
      case SUM, AVG, MIN, MAX, PLUGIN -> true;
    };
  }
}
