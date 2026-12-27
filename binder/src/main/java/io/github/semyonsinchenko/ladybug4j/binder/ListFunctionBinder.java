package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LambdaExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.ArrayList;
import java.util.List;

/**
 * The native bind functions of the list and array functions at {@code v0.22.1} ({@code
 * src/function/list}, {@code src/function/array}): from the matched overload and the bound
 * arguments, the complete parameter types the arguments are cast to and the complete result type.
 *
 * <p>Native folds a constant list constructor into a list literal before an enclosing function
 * binds, and its rules test such literals: an empty list ({@code isEmptyList}) and a value whose
 * type may still change ({@code allowTypeChange}: a null, an empty list, or a list holding a
 * type-changeable element). Ladybug4j does not fold list values, so these predicates read the
 * constant constructor itself, which has the same type and elements as the literal native would
 * fold it into.
 *
 * <p>Lifetime: stateless utility.
 */
final class ListFunctionBinder {

  /** The complete parameter types, one per argument, and the result type of one call. */
  record Binding(List<LogicalType> parameters, LogicalType result) {}

  private ListFunctionBinder() {}

  /**
   * Binds one call.
   *
   * @throws BinderException with the native message for incompatible argument types
   */
  static Binding bind(FunctionOverload overload, List<BoundExpression> children, SourceSpan span) {
    ScalarImplementation implementation = overload.scalarImplementation();
    return switch (implementation) {
      case LIST_CREATION -> listCreation(children);
      case ARRAY_VALUE -> arrayValue(children);
      case LIST_SIZE, LIST_POSITION, LIST_REVERSE ->
          simple(children, resultOf(implementation, children));
      case LIST_EXTRACT ->
          new Binding(
              List.of(children.get(0).type(), LogicalType.INT64),
              CastRules.elementType(children.get(0).type()));
      case LIST_SLICE -> slice(children);
      case LIST_CONTAINS -> contains(children, span);
      case LIST_CONCAT -> concat(children, span);
      case LIST_APPEND -> append("LIST_APPEND", children, span);
      case LIST_PREPEND -> append("LIST_PREPEND", children, span);
      case RANGE -> {
        List<LogicalType> parameters = new ArrayList<>();
        LogicalType type = LogicalType.of(overload.parameterTypes().get(0));
        for (int i = 0; i < children.size(); i++) {
          parameters.add(type);
        }
        yield new Binding(parameters, LogicalType.list(type));
      }
      case LIST_TRANSFORM -> lambda("LIST_TRANSFORM", children, false, span);
      case LIST_FILTER -> lambda("LIST_FILTER", children, true, span);
      case QUANTIFIER_ALL, QUANTIFIER_ANY, QUANTIFIER_NONE, QUANTIFIER_SINGLE ->
          quantifier(overload.name(), children, span);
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
          PROPERTIES ->
          throw new IllegalArgumentException(implementation + " is not a list function");
    };
  }

  private static LogicalType resultOf(
      ScalarImplementation implementation, List<BoundExpression> children) {
    return implementation == ScalarImplementation.LIST_REVERSE
        ? children.get(0).type()
        : LogicalType.INT64;
  }

  /** Native {@code FunctionBindData::getSimpleBindData}: the arguments' own types. */
  private static Binding simple(List<BoundExpression> children, LogicalType result) {
    List<LogicalType> parameters = new ArrayList<>();
    for (BoundExpression child : children) {
      parameters.add(child.type());
    }
    return new Binding(parameters, result);
  }

  /**
   * Native {@code list_creation.cpp bindFunc}: with several distinct concrete argument type IDs,
   * the combined type, else STRING when one argument is a string, else the first concrete type;
   * otherwise the combined type, or {@code INT64} for none. Every argument is cast to it.
   */
  private static Binding listCreation(List<BoundExpression> children) {
    List<LogicalTypeId> distinct = new ArrayList<>();
    for (BoundExpression child : children) {
      LogicalTypeId id = child.type().id();
      if (id != LogicalTypeId.ANY && !distinct.contains(id)) {
        distinct.add(id);
      }
    }
    LogicalType combined = tryCombineDataType(children);
    if (combined == null) {
      combined = LogicalType.ANY;
    }
    if (distinct.size() > 1) {
      if (combined.id() == LogicalTypeId.ANY) {
        combined =
            distinct.contains(LogicalTypeId.STRING) ? LogicalType.STRING : firstConcrete(children);
      }
    } else if (combined.id() == LogicalTypeId.ANY) {
      combined = LogicalType.INT64;
    }
    if (containsAny(combined)) {
      combined = LogicalType.of(LogicalTypeId.JSON);
    }
    return new Binding(repeated(combined, children.size()), LogicalType.list(combined));
  }

  /**
   * Native {@code array_value.cpp bindFunc}: the combined type, or STRING when every argument is
   * untyped, as an array of the argument count.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for no
   *     argument: a zero-size array has no fixed-size layout
   */
  private static Binding arrayValue(List<BoundExpression> children) {
    LogicalType combined = tryCombineDataType(children);
    if (combined == null || combined.id() == LogicalTypeId.ANY) {
      combined = LogicalType.STRING;
    }
    if (children.isEmpty()) {
      UnsupportedTypes.reject("ARRAY_VALUE without arguments: a zero-size ARRAY");
    }
    return new Binding(
        repeated(combined, children.size()), LogicalType.array(combined, children.size()));
  }

  /** Native {@code list_slice_function.cpp bindFunc}; an array slices into a list. */
  private static Binding slice(List<BoundExpression> children) {
    LogicalType list = children.get(0).type();
    LogicalType result;
    LogicalType parameter = list;
    if (list.id() == LogicalTypeId.ARRAY) {
      result = LogicalType.list(CastRules.elementType(list));
    } else if (list.id() == LogicalTypeId.LIST) {
      result = list;
    } else {
      parameter = LogicalType.STRING;
      result = LogicalType.STRING;
    }
    return new Binding(List.of(parameter, LogicalType.INT64, LogicalType.INT64), result);
  }

  /**
   * Native {@code list_contains_function.cpp bindFunc}: the element type for an empty or untyped
   * list, else the combined type of the list's child and the element; STRING for an untyped one.
   */
  private static Binding contains(List<BoundExpression> children, SourceSpan span) {
    BoundExpression list = children.get(0);
    BoundExpression element = children.get(1);
    LogicalType child;
    if (isEmptyList(list) || list.type().id() == LogicalTypeId.ANY) {
      child = element.type();
    } else {
      LogicalType listChild = CastRules.elementType(list.type());
      child = CastRules.tryGetMaxLogicalType(listChild, element.type());
      if (child == null) {
        throw new BinderException(
            ExpressionBinder.BINDER
                + "Cannot compare "
                + listChild
                + " and "
                + element.type()
                + " in list_contains function.",
            span);
      }
    }
    if (child.id() == LogicalTypeId.ANY) {
      child = LogicalType.STRING;
    }
    return new Binding(List.of(LogicalType.list(child), child), LogicalType.BOOL);
  }

  /** Native {@code ListConcatFunction::bindFunc} with the concat type resolver. */
  private static Binding concat(List<BoundExpression> children, SourceSpan span) {
    LogicalType left = children.get(0).type();
    LogicalType right = children.get(1).type();
    boolean leftEmpty = isEmptyList(children.get(0));
    boolean rightEmpty = isEmptyList(children.get(1));
    if (leftEmpty || rightEmpty) {
      LogicalType target = leftEmpty ? right : left;
      left = target;
      right = target;
    }
    boolean leftAny = left.id() == LogicalTypeId.ANY;
    boolean rightAny = right.id() == LogicalTypeId.ANY;
    if (leftAny || rightAny) {
      LogicalType target =
          leftAny && rightAny ? LogicalType.list(LogicalType.INT64) : leftAny ? right : left;
      left = target;
      right = target;
    }
    if (!left.equals(right)) {
      throw new BinderException(incompatible("LIST_CONCAT", left, right), span);
    }
    return new Binding(List.of(left, right), lengthChangingResult(left));
  }

  /**
   * The result type of a function whose result length differs from its first argument's: the
   * argument's type, or {@code LIST(child)} for an {@code ARRAY}. Native {@code v0.22.1} returns
   * the {@code ARRAY} type with the argument's fixed length; beyond native, as upstream {@code
   * 52e341de1} and {@code 0a65a7c7c} fixed.
   */
  private static LogicalType lengthChangingResult(LogicalType argument) {
    return argument.id() == LogicalTypeId.ARRAY
        ? LogicalType.list(CastRules.elementType(argument))
        : argument;
  }

  /**
   * Native {@code list_append_function.cpp} and {@code list_prepend_function.cpp bindFunc} with the
   * append type resolver. A mismatch names the bound function {@code name}; native {@code v0.22.1}
   * names {@code LIST_APPEND} for both (as upstream {@code 0a65a7c7c} fixed).
   */
  private static Binding append(String name, List<BoundExpression> children, SourceSpan span) {
    LogicalType list = children.get(0).type();
    LogicalType element = children.get(1).type();
    if (isEmptyList(children.get(0)) || isEmptyList(children.get(1))) {
      LogicalType target = element.id() == LogicalTypeId.ANY ? LogicalType.INT64 : element;
      list = LogicalType.list(target);
      element = target;
    }
    boolean listAny = list.id() == LogicalTypeId.ANY;
    boolean elementAny = element.id() == LogicalTypeId.ANY;
    if (listAny || elementAny) {
      LogicalType target =
          listAny && elementAny
              ? LogicalType.INT64
              : listAny ? element : CastRules.elementType(list);
      list = LogicalType.list(target);
      element = target;
    }
    if (list.id() != LogicalTypeId.ANY && !element.equals(CastRules.elementType(list))) {
      throw new BinderException(incompatible(name, list, element), span);
    }
    return new Binding(List.of(list, element), lengthChangingResult(list));
  }

  /**
   * Native {@code list_transform.cpp} and {@code list_filter.cpp bindFunc}: the second argument is
   * a lambda; a filter's body is {@code BOOL}.
   */
  private static Binding lambda(
      String name, List<BoundExpression> children, boolean filter, SourceSpan span) {
    BoundExpression lambda = children.get(1);
    if (!(lambda instanceof LambdaExpression)) {
      throw new BinderException(
          ExpressionBinder.BINDER
              + "The second argument of "
              + name
              + " should be a lambda expression but got "
              + lambda.expressionType()
              + ".",
          span);
    }
    LogicalType list = children.get(0).type();
    if (filter && !lambda.type().equals(LogicalType.BOOL)) {
      throw new BinderException(
          ExpressionBinder.BINDER
              + name
              + " requires the result type of lambda expression be BOOL.",
          span);
    }
    LogicalType result =
        filter ? LogicalType.list(CastRules.elementType(list)) : LogicalType.list(lambda.type());
    return new Binding(List.of(list, lambda.type()), result);
  }

  /**
   * Native {@code bindQuantifierFunc}: the arguments' own types and a {@code BOOL} result. Native
   * reads the predicate as a {@code BOOL} without checking its type, so a predicate of another type
   * is unsupported here.
   */
  private static Binding quantifier(String name, List<BoundExpression> children, SourceSpan span) {
    BoundExpression lambda = children.get(1);
    if (!(lambda instanceof LambdaExpression)) {
      throw new BinderException(
          ExpressionBinder.BINDER
              + "The second argument of "
              + name
              + " should be a lambda expression but got "
              + lambda.expressionType()
              + ".",
          span);
    }
    if (!lambda.type().equals(LogicalType.BOOL)) {
      UnsupportedTypes.reject(name + " over a predicate of type " + lambda.type());
    }
    return new Binding(List.of(children.get(0).type(), lambda.type()), LogicalType.BOOL);
  }

  /** Native {@code ExceptionMessage::listFunctionIncompatibleChildrenType}. */
  private static String incompatible(String name, LogicalType left, LogicalType right) {
    return ExpressionBinder.BINDER
        + "Cannot bind "
        + name
        + " with parameter type "
        + left
        + " and "
        + right
        + ".";
  }

  // ---------------------------------------------------------------------------------------------
  // Native ExpressionUtil predicates over the constants native would fold.

  /**
   * Native {@code ExpressionUtil::tryCombineDataType} over complete types: every argument whose
   * value may change its type is set aside, the others combine by {@code tryGetMaxLogicalType}, and
   * a set-aside argument that is not compatible with the result combines afterwards. Returns {@code
   * null} when the types do not combine.
   */
  static LogicalType tryCombineDataType(List<BoundExpression> children) {
    List<BoundExpression> secondary = new ArrayList<>();
    LogicalType combined = LogicalType.ANY;
    for (BoundExpression child : children) {
      if (allowsTypeChange(child)) {
        secondary.add(child);
        continue;
      }
      combined = CastRules.tryGetMaxLogicalType(combined, child.type());
      if (combined == null) {
        return null;
      }
    }
    for (BoundExpression value : secondary) {
      if (compatible(value, combined)) {
        continue;
      }
      combined = CastRules.tryGetMaxLogicalType(combined, value.type());
      if (combined == null) {
        return null;
      }
    }
    return combined;
  }

  /**
   * Whether native folds {@code expression} into a list or array literal: a constructor over
   * literals and such constructors.
   */
  static boolean isConstantList(BoundExpression expression) {
    if (!(expression instanceof ScalarFunctionExpression function)) {
      return false;
    }
    ScalarImplementation implementation = function.overload().scalarImplementation();
    if (implementation != ScalarImplementation.LIST_CREATION
        && implementation != ScalarImplementation.ARRAY_VALUE) {
      return false;
    }
    for (BoundExpression child : function.children()) {
      if (!(child instanceof LiteralExpression) && !isConstantList(child)) {
        return false;
      }
    }
    return true;
  }

  /** Native {@code ExpressionUtil::isEmptyList}: a constant list without elements. */
  static boolean isEmptyList(BoundExpression expression) {
    return isConstantList(expression)
        && expression.children().isEmpty()
        && expression.type().id() == LogicalTypeId.LIST;
  }

  /**
   * Native {@code Value::allowTypeChange} of the literal native folds {@code expression} into: a
   * null, or a constant list that is empty or holds a type-changeable element.
   */
  static boolean allowsTypeChange(BoundExpression expression) {
    if (expression instanceof LiteralExpression literal) {
      return literal.isNull() || literal.type().id() == LogicalTypeId.ANY;
    }
    if (!isConstantList(expression)) {
      return false;
    }
    if (expression.children().isEmpty()) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (allowsTypeChange(child)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Native {@code compatible(Value, LogicalType)}: a null fits every type, a list whose elements
   * are all null fits every list type, and otherwise every element fits the target's child type.
   */
  static boolean compatible(BoundExpression value, LogicalType target) {
    if (value instanceof LiteralExpression literal) {
      return literal.isNull() || compatible(literal.type(), target);
    }
    if (!isConstantList(value)) {
      return compatible(value.type(), target);
    }
    if (value.type().id() != target.id()) {
      return false;
    }
    boolean anyNonNull = false;
    for (BoundExpression child : value.children()) {
      anyNonNull |= !ExpressionBinder.isNullLiteral(child);
    }
    if (!anyNonNull) {
      return true;
    }
    LogicalType child = CastRules.elementType(target);
    for (BoundExpression element : value.children()) {
      if (!compatible(element, child)) {
        return false;
      }
    }
    return true;
  }

  /** Native {@code compatible(LogicalType, LogicalType)} for the admitted types. */
  static boolean compatible(LogicalType type, LogicalType target) {
    if (type.id() == LogicalTypeId.ANY) {
      return true;
    }
    if (type.id() != target.id()) {
      return false;
    }
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list ->
          type.id() == LogicalTypeId.LIST
              && compatible(list.child(), CastRules.elementType(target));
      case LogicalType.ArrayTypeInfo array ->
          compatible(array.child(), CastRules.elementType(target));
      case LogicalType.None none -> true;
      case LogicalType.DecimalTypeInfo decimal -> false;
      case LogicalType.StructTypeInfo struct -> false;
    };
  }

  /**
   * The constant list {@code expression} retyped to {@code target} as native casts a
   * type-changeable literal: its null and type-changeable elements take the target's child type.
   * Returns {@code null} when a non-null element would change type.
   */
  static BoundExpression retype(BoundExpression expression, LogicalType target) {
    if (expression.type().equals(target)) {
      return expression;
    }
    if (expression instanceof LiteralExpression literal) {
      return literal.isNull() ? literal.withType(target) : null;
    }
    if (!isConstantList(expression)
        || expression.type().id() != target.id()
        || (target.extraTypeInfo() instanceof LogicalType.ArrayTypeInfo array
            && array.numElements() != expression.children().size())) {
      return null;
    }
    ScalarFunctionExpression function = (ScalarFunctionExpression) expression;
    LogicalType child = CastRules.elementType(target);
    List<BoundExpression> children = new ArrayList<>();
    for (BoundExpression element : function.children()) {
      BoundExpression retyped = retype(element, child);
      if (retyped == null) {
        return null;
      }
      children.add(retyped);
    }
    return new ScalarFunctionExpression(
        function.expressionType(),
        function.overload(),
        children,
        target,
        function.nullable(),
        function.alias(),
        function.span());
  }

  private static LogicalType firstConcrete(List<BoundExpression> children) {
    for (BoundExpression child : children) {
      if (child.type().id() != LogicalTypeId.ANY) {
        return child.type();
      }
    }
    return LogicalType.ANY;
  }

  static boolean containsAny(LogicalType type) {
    LogicalType current = type;
    while (true) {
      if (current.id() == LogicalTypeId.ANY) {
        return true;
      }
      if (current.extraTypeInfo() instanceof LogicalType.ListTypeInfo
          || current.extraTypeInfo() instanceof LogicalType.ArrayTypeInfo) {
        current = CastRules.elementType(current);
      } else {
        return false;
      }
    }
  }

  private static List<LogicalType> repeated(LogicalType type, int count) {
    List<LogicalType> types = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      types.add(type);
    }
    return types;
  }
}
