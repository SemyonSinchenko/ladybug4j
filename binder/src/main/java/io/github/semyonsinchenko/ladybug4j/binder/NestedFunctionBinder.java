package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.NestedFields;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The native bind functions of the struct, map and union functions at {@code v0.22.1} ({@code
 * src/function/struct}, {@code src/function/map}, {@code src/function/union}): from the matched
 * overload and the bound arguments, the complete parameter types the arguments are cast to and the
 * complete result type, with native's bind errors.
 *
 * <p>Native crashes or reports an internal error when an untyped {@code NULL} is the struct, map,
 * or union argument of {@code STRUCT_EXTRACT}, {@code MAP}, {@code MAP_EXTRACT}, {@code MAP_KEYS},
 * {@code MAP_VALUES}, {@code UNION_TAG}, or {@code UNION_EXTRACT}; those calls fail with the stable
 * unsupported-types diagnostic instead (captured in the binder corpus).
 *
 * <p>Lifetime: stateless utility.
 */
final class NestedFunctionBinder {

  /** Native {@code INVALID_STRUCT_FIELD_IDX - 1}: the most fields a struct literal may have. */
  static final int MAX_STRUCT_FIELDS = 65534;

  /** The complete parameter types, one per argument, and the result type of one call. */
  record Binding(List<LogicalType> parameters, LogicalType result) {}

  private NestedFunctionBinder() {}

  /**
   * Binds one call. {@code parsed} carries native's optional-argument names; it is {@code null} for
   * a call the binder builds itself, such as a struct property access.
   *
   * @throws BinderException with the native message for a native bind error
   */
  static Binding bind(
      FunctionOverload overload,
      List<BoundExpression> children,
      ParsedFunctionExpression parsed,
      String rawName,
      SourceSpan span) {
    ScalarImplementation implementation = overload.scalarImplementation();
    return switch (implementation) {
      case STRUCT_PACK -> structPack(children, parsed, span);
      case STRUCT_EXTRACT, UNION_EXTRACT -> extract(overload, children, rawName, span);
      case MAP_CREATION -> {
        requireTyped(overload, children.get(0), rawName);
        requireTyped(overload, children.get(1), rawName);
        LogicalType key = CastRules.elementType(children.get(0).type());
        LogicalType value = CastRules.elementType(children.get(1).type());
        // Native resolves a key or value type containing ANY to JSON, which queries do not take.
        if (containsAny(key)) {
          key = LogicalType.of(LogicalTypeId.JSON);
        }
        if (containsAny(value)) {
          value = LogicalType.of(LogicalTypeId.JSON);
        }
        yield simple(children, LogicalType.map(key, value));
      }
      case MAP_EXTRACT -> mapExtract(overload, children, rawName, span);
      case MAP_KEYS, MAP_VALUES -> {
        requireTyped(overload, children.get(0), rawName);
        LogicalType map = children.get(0).type();
        yield simple(
            children,
            LogicalType.list(
                implementation == ScalarImplementation.MAP_KEYS
                    ? CastRules.mapKeyType(map)
                    : CastRules.mapValueType(map)));
      }
      case UNION_VALUE -> {
        BoundExpression argument = children.get(0);
        LogicalType type =
            argument.type().id() == LogicalTypeId.ANY ? LogicalType.STRING : argument.type();
        String member = argument.alias() == null ? "" : argument.alias();
        yield new Binding(
            List.of(type), LogicalType.union(List.of(new LogicalType.StructField(member, type))));
      }
      case UNION_TAG -> {
        requireTyped(overload, children.get(0), rawName);
        yield simple(children, LogicalType.STRING);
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
          throw new IllegalArgumentException(implementation + " is not a nested function");
    };
  }

  /**
   * Native {@code struct_pack_function.cpp bindFunc}: an untyped argument becomes STRING, and each
   * field is named by its index-based optional-argument name.
   */
  private static Binding structPack(
      List<BoundExpression> children, ParsedFunctionExpression parsed, SourceSpan span) {
    if (children.size() > MAX_STRUCT_FIELDS) {
      throw new BinderException(
          ExpressionBinder.BINDER
              + "Too many fields in STRUCT literal (max "
              + MAX_STRUCT_FIELDS
              + ", got "
              + children.size()
              + ")",
          span);
    }
    List<LogicalType> parameters = new ArrayList<>(children.size());
    List<LogicalType.StructField> fields = new ArrayList<>(children.size());
    Set<String> names = new HashSet<>();
    for (int i = 0; i < children.size(); i++) {
      BoundExpression argument = children.get(i);
      LogicalType type =
          argument.type().id() == LogicalTypeId.ANY ? LogicalType.STRING : argument.type();
      String name = parsed == null ? null : parsed.optionalArgumentName(i);
      if (name == null) {
        throw new BinderException(
            ExpressionBinder.BINDER + "Cannot infer field name for " + argument.render() + ".",
            span);
      }
      if (!names.add(name)) {
        throw new BinderException(
            ExpressionBinder.BINDER + "Found duplicate field " + name + " in STRUCT.", span);
      }
      parameters.add(type);
      fields.add(new LogicalType.StructField(name, type));
    }
    return new Binding(parameters, LogicalType.struct(fields));
  }

  /**
   * Native {@code StructExtractFunctions::bindFunc}, which {@code UNION_EXTRACT} reuses: the key
   * must be a literal, read as a string (a non-string literal reads as the empty key), and names a
   * field case-insensitively; a union's {@code tag} is field 0.
   */
  private static Binding extract(
      FunctionOverload overload, List<BoundExpression> children, String rawName, SourceSpan span) {
    requireTyped(overload, children.get(0), rawName);
    String key = literalKey(children.get(1), span);
    LogicalType parent = children.get(0).type();
    int field = NestedFields.fieldIndex(parent, key);
    if (field == NestedFields.NOT_FOUND) {
      throw new BinderException(
          ExpressionBinder.BINDER + "Invalid struct field name: " + key + ".", span);
    }
    return new Binding(
        List.of(parent, LogicalType.STRING), CastRules.fields(parent).get(field).type());
  }

  /** The text of an extraction key, which native requires to be a literal. */
  static String literalKey(BoundExpression key, SourceSpan span) {
    if (!(key instanceof LiteralExpression literal)) {
      throw new BinderException(
          ExpressionBinder.BINDER + "Key name for struct/union extract must be STRING literal.",
          span);
    }
    if (literal.value() instanceof BoundValue.StringValue string) {
      return new String(string.value().copyBytes(), StandardCharsets.UTF_8);
    }
    // Native Value::getValue<std::string> of a non-string literal reads its empty string payload.
    return "";
  }

  /**
   * Native {@code map_extract_function.cpp bindFunc}: the key's type must equal the map's key type
   * under native type equality, else the native runtime error at prepare.
   */
  private static Binding mapExtract(
      FunctionOverload overload, List<BoundExpression> children, String rawName, SourceSpan span) {
    requireTyped(overload, children.get(0), rawName);
    LogicalType map = children.get(0).type();
    LogicalType keyType = CastRules.mapKeyType(map);
    LogicalType key = children.get(1).type();
    if (!CastRules.nativeTypeEquals(keyType, key)) {
      throw new BinderException(
          "Runtime exception: Unmatched map key type and extract key type", span);
    }
    if (!keyType.equals(key)) {
      UnsupportedTypes.reject(
          overload.name()
              + " with a key whose field names differ from the map key type "
              + keyType
              + ": "
              + rawName);
    }
    return new Binding(List.of(map, key), LogicalType.list(CastRules.mapValueType(map)));
  }

  /**
   * Rejects an untyped {@code NULL} struct, map or union argument, which native {@code v0.22.1}
   * cannot bind without crashing or an internal error.
   */
  private static void requireTyped(
      FunctionOverload overload, BoundExpression argument, String rawName) {
    if (argument.type().id() == LogicalTypeId.ANY) {
      UnsupportedTypes.reject(
          overload.name() + " over an untyped NULL argument, which native cannot bind: " + rawName);
    }
  }

  /** Native {@code FunctionBindData::getSimpleBindData}: the arguments' own types. */
  private static Binding simple(List<BoundExpression> children, LogicalType result) {
    List<LogicalType> parameters = new ArrayList<>(children.size());
    for (BoundExpression child : children) {
      parameters.add(child.type());
    }
    return new Binding(parameters, result);
  }

  private static boolean containsAny(LogicalType type) {
    if (type.id() == LogicalTypeId.ANY) {
      return true;
    }
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> containsAny(list.child());
      case LogicalType.ArrayTypeInfo array -> containsAny(array.child());
      case LogicalType.StructTypeInfo struct -> {
        for (LogicalType.StructField field : struct.fields()) {
          if (containsAny(field.type())) {
            yield true;
          }
        }
        yield false;
      }
      case LogicalType.DecimalTypeInfo decimal -> false;
      case LogicalType.None none -> false;
    };
  }
}
