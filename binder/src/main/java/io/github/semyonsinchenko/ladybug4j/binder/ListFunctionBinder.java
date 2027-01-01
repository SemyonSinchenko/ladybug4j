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
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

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

  /** The element types {@code LIST_SUM} and {@code LIST_PRODUCT} sum here. */
  private static final Set<LogicalTypeId> SUMMED =
      EnumSet.of(
          LogicalTypeId.INT64,
          LogicalTypeId.SERIAL,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8,
          LogicalTypeId.FLOAT,
          LogicalTypeId.DOUBLE);

  /** The numeric element types native also sums, unsupported here. */
  private static final Set<LogicalTypeId> WIDE_NUMERIC =
      EnumSet.of(LogicalTypeId.INT128, LogicalTypeId.UINT128, LogicalTypeId.DECIMAL);

  /** The nested element types native's {@code LIST_MIN} and {@code LIST_MAX} reject. */
  private static final Set<LogicalTypeId> NESTED =
      EnumSet.of(
          LogicalTypeId.LIST,
          LogicalTypeId.ARRAY,
          LogicalTypeId.STRUCT,
          LogicalTypeId.MAP,
          LogicalTypeId.UNION,
          LogicalTypeId.NODE,
          LogicalTypeId.REL,
          LogicalTypeId.RECURSIVE_REL);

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
      case LIST_SIZE, LIST_REVERSE -> simple(children, resultOf(implementation, children));
      case LIST_POSITION -> position(children);
      case LIST_SORT, LIST_REVERSE_SORT -> sort(overload.name(), children, span);
      case LIST_DISTINCT -> {
        LogicalType list = keyedList(overload.name(), children.get(0));
        yield new Binding(List.of(list), list);
      }
      case LIST_UNIQUE ->
          new Binding(List.of(keyedList(overload.name(), children.get(0))), LogicalType.INT64);
      case LIST_ANY_VALUE -> {
        LogicalType list = typedList(children.get(0), LogicalType.INT64);
        yield new Binding(List.of(list), CastRules.elementType(list));
      }
      case LIST_HAS_ALL, LIST_HAS_ANY -> has(overload.name(), children, span);
      case LIST_MIN, LIST_MAX -> extreme(overload.name(), children, span);
      case LIST_SUM, LIST_PRODUCT -> arithmetic(overload.name(), children, span);
      case LIST_TO_STRING -> toText(children);
      case LIST_REDUCE -> reduce(children, span);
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
          OFFSET,
          PROPERTIES_PACK ->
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

  /**
   * {@code LIST_POSITION}: the arguments' own types, except that an untyped {@code NULL} takes the
   * other argument's type, so the call is null. Native reaches an internal assertion for an untyped
   * element and an untyped-vector runtime error for an untyped list.
   */
  private static Binding position(List<BoundExpression> children) {
    LogicalType list = children.get(0).type();
    LogicalType element = children.get(1).type();
    if (list.id() == LogicalTypeId.ANY) {
      list = LogicalType.list(element.id() == LogicalTypeId.ANY ? LogicalType.INT64 : element);
    }
    if (element.id() == LogicalTypeId.ANY) {
      element = CastRules.elementType(list);
    }
    return new Binding(List.of(list, element), LogicalType.INT64);
  }

  /** The list argument's type, or {@code LIST(fallback)} for an untyped {@code NULL}. */
  private static LogicalType typedList(BoundExpression list, LogicalType fallback) {
    LogicalType type = list.type();
    return type.id() == LogicalTypeId.ANY ? LogicalType.list(fallback) : type;
  }

  /**
   * The type of a list whose elements a function hashes and compares for equality: every element
   * type with a native key, so not graph values; an untyped {@code NULL} is {@code LIST(INT64)}.
   */
  private static LogicalType keyedList(String name, BoundExpression list) {
    LogicalType type = typedList(list, LogicalType.INT64);
    if (KeyShape.ofOrNull(type) == null) {
      UnsupportedTypes.reject(name + " over elements without a native key: " + type);
    }
    return type;
  }

  /**
   * Native {@code ListSortBindFunc}: the list keeps its type and the order texts are {@code
   * STRING}; an untyped {@code NULL} list fails as native's. Every element type with a native order
   * sorts, nested ones included (native reaches an internal assertion for those).
   */
  private static Binding sort(String name, List<BoundExpression> children, SourceSpan span) {
    BoundExpression list = children.get(0);
    if (list.type().id() == LogicalTypeId.ANY) {
      throw new BinderException(
          ExpressionBinder.BINDER
              + "Cannot resolve recursive data type for expression "
              + list.render(),
          span);
    }
    KeyShape shape = KeyShape.ofOrNull(list.type());
    if (shape == null || !shape.orderable()) {
      UnsupportedTypes.reject(name + " over elements without a native order: " + list.type());
    }
    List<LogicalType> parameters = new ArrayList<>();
    parameters.add(list.type());
    for (int i = 1; i < children.size(); i++) {
      parameters.add(LogicalType.STRING);
    }
    return new Binding(parameters, list.type());
  }

  /**
   * Native {@code LIST_HAS_ALL} and {@code LIST_HAS_ANY} {@code bindFunc}: an untyped {@code NULL}
   * is {@code LIST(INT64)}, and the two list types must be equal.
   */
  private static Binding has(String name, List<BoundExpression> children, SourceSpan span) {
    LogicalType left = typedList(children.get(0), LogicalType.INT64);
    LogicalType right = typedList(children.get(1), LogicalType.INT64);
    if (!left.equals(right)) {
      throw new BinderException(
          incompatible(name, children.get(0).type(), children.get(1).type()), span);
    }
    keyedList(name, children.get(0));
    return new Binding(List.of(left, right), LogicalType.BOOL);
  }

  /**
   * Native {@code bindFuncListMinMax}: an untyped {@code NULL} is {@code LIST(INT64)}; the element
   * must be a comparable leaf, so a nested element fails with native's message.
   */
  private static Binding extreme(String name, List<BoundExpression> children, SourceSpan span) {
    LogicalType list = typedList(children.get(0), LogicalType.INT64);
    LogicalType element = CastRules.elementType(list);
    if (element.id() == LogicalTypeId.ANY || NESTED.contains(element.id())) {
      throw new BinderException(unsupportedInner(name, element), span);
    }
    KeyShape shape = KeyShape.ofOrNull(list);
    if (shape == null || !shape.orderable()) {
      UnsupportedTypes.reject(name + " over elements without a native order: " + list);
    }
    return new Binding(List.of(list), element);
  }

  /**
   * Native {@code bindFuncListAggr}: the element must be numeric and is the result type; an untyped
   * {@code NULL} is {@code LIST(INT64)}. The 128-bit and decimal elements native also sums are
   * unsupported.
   */
  private static Binding arithmetic(String name, List<BoundExpression> children, SourceSpan span) {
    LogicalType list = typedList(children.get(0), LogicalType.INT64);
    LogicalType element = CastRules.elementType(list);
    if (WIDE_NUMERIC.contains(element.id())) {
      UnsupportedTypes.reject(name + " over " + element + " elements");
    }
    if (!SUMMED.contains(element.id())) {
      throw new BinderException(unsupportedInner(name, element), span);
    }
    return new Binding(List.of(list), element);
  }

  /** Native's {@code Unsupported inner data type} binder message. */
  private static String unsupportedInner(String name, LogicalType element) {
    return ExpressionBinder.BINDER
        + "Unsupported inner data type for "
        + name
        + ": "
        + element.id();
  }

  /**
   * Native {@code list_to_string_function.cpp bindFunc}: a {@code STRING} separator and the list's
   * own type. Elements of another type than {@code STRING} need native's cast of each element to
   * text, which is unsupported; an untyped {@code NULL} list is {@code LIST(STRING)}.
   */
  private static Binding toText(List<BoundExpression> children) {
    LogicalType list = typedList(children.get(1), LogicalType.STRING);
    if (CastRules.elementType(list).id() != LogicalTypeId.STRING) {
      UnsupportedCasts.reject("cast of the " + list + " elements of LIST_TO_STRING to STRING");
    }
    return new Binding(List.of(LogicalType.STRING, list), LogicalType.STRING);
  }

  /**
   * Native {@code list_reduce.cpp bindFunc}: the second argument is a lambda and the result is the
   * element type. The lambda must take two parameters, the accumulator and the next element, and
   * its body must have the element type; native accepts other arities and body types and returns
   * values that do not follow from the lambda.
   */
  private static Binding reduce(List<BoundExpression> children, SourceSpan span) {
    BoundExpression argument = children.get(1);
    if (!(argument instanceof LambdaExpression lambda)) {
      throw new BinderException(
          ExpressionBinder.BINDER
              + "The second argument of LIST_REDUCE should be a lambda expression but got "
              + argument.expressionType()
              + ".",
          span);
    }
    LogicalType list = children.get(0).type();
    LogicalType element = CastRules.elementType(list);
    if (lambda.variables().size() != 2) {
      throw new BinderException(
          ExpressionBinder.BINDER
              + "LIST_REDUCE requires a lambda expression with two parameters, got "
              + lambda.variables().size()
              + ".",
          span);
    }
    if (!lambda.type().equals(element)) {
      throw new BinderException(
          ExpressionBinder.BINDER
              + "LIST_REDUCE requires the result type of lambda expression be "
              + element
              + ", got "
              + lambda.type()
              + ".",
          span);
    }
    return new Binding(List.of(list, lambda.type()), element);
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
      combined = maxType(combined, child.type());
      if (combined == null) {
        return null;
      }
    }
    for (BoundExpression value : secondary) {
      if (compatible(value, combined)) {
        continue;
      }
      combined = maxType(combined, value.type());
      if (combined == null) {
        return null;
      }
    }
    return combined;
  }

  /**
   * Native {@code tryGetMaxLogicalType}, except that two structs with the same field names in
   * another order combine by name, in {@code left}'s order: native combines struct fields by
   * position and fails on another order. Only constant struct literals then cast to the result
   * ({@link #retype}); another struct value still fails its cast deterministically.
   */
  private static LogicalType maxType(LogicalType left, LogicalType right) {
    if (left.id() == LogicalTypeId.STRUCT && right.id() == LogicalTypeId.STRUCT) {
      LogicalType reordered = inFieldOrderOf(right, left);
      if (reordered != null) {
        return CastRules.tryGetMaxLogicalType(left, reordered);
      }
    }
    return CastRules.tryGetMaxLogicalType(left, right);
  }

  /**
   * {@code struct} with its fields in {@code order}'s field order, when both have the same field
   * names in another order; else {@code null}.
   */
  private static LogicalType inFieldOrderOf(LogicalType struct, LogicalType order) {
    List<LogicalType.StructField> fields = structFields(struct);
    List<LogicalType.StructField> wanted = structFields(order);
    if (fields.size() != wanted.size()) {
      return null;
    }
    List<LogicalType.StructField> reordered = new ArrayList<>(fields.size());
    boolean moved = false;
    for (int i = 0; i < wanted.size(); i++) {
      LogicalType.StructField field = fieldNamed(fields, wanted.get(i).name());
      if (field == null) {
        return null;
      }
      moved |= field != fields.get(i);
      reordered.add(field);
    }
    return moved ? LogicalType.struct(reordered) : null;
  }

  private static List<LogicalType.StructField> structFields(LogicalType struct) {
    return ((LogicalType.StructTypeInfo) struct.extraTypeInfo()).fields();
  }

  private static LogicalType.StructField fieldNamed(
      List<LogicalType.StructField> fields, String name) {
    for (LogicalType.StructField field : fields) {
      if (field.name().equals(name)) {
        return field;
      }
    }
    return null;
  }

  /**
   * Whether {@code expression} is a struct literal: {@code STRUCT_PACK} over literals, constant
   * lists and struct literals.
   */
  static boolean isConstantStruct(BoundExpression expression) {
    if (!(expression instanceof ScalarFunctionExpression function)
        || function.overload().scalarImplementation() != ScalarImplementation.STRUCT_PACK) {
      return false;
    }
    for (BoundExpression child : function.children()) {
      if (!(child instanceof LiteralExpression)
          && !isConstantList(child)
          && !isConstantStruct(child)) {
        return false;
      }
    }
    return true;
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
    if (isConstantStruct(expression)) {
      // Beyond native, whose struct literal types a null field as STRING for good: a null field
      // takes the type it meets ({@code [{c: 5}, {c: NULL}]}).
      for (BoundExpression child : expression.children()) {
        if (allowsTypeChange(child)) {
          return true;
        }
      }
      return false;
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
    if (isConstantStruct(value)) {
      return compatibleStruct(value, target);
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

  /**
   * Whether the struct literal {@code value} fits the struct type {@code target}: the same field
   * names, in any order, each field value fitting its target field.
   */
  private static boolean compatibleStruct(BoundExpression value, LogicalType target) {
    if (target.id() != LogicalTypeId.STRUCT) {
      return false;
    }
    List<LogicalType.StructField> fields = structFields(value.type());
    List<LogicalType.StructField> wanted = structFields(target);
    if (fields.size() != wanted.size()) {
      return false;
    }
    for (int i = 0; i < fields.size(); i++) {
      LogicalType.StructField field = fieldNamed(wanted, fields.get(i).name());
      if (field == null) {
        return false;
      }
      BoundExpression child = value.children().get(i);
      boolean fits =
          child.type().equals(field.type())
              || (allowsTypeChange(child) || isConstantStruct(child))
                  && compatible(child, field.type());
      if (!fits) {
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
    if (isConstantStruct(expression)) {
      return retypeStruct((ScalarFunctionExpression) expression, target);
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

  /**
   * The struct literal {@code struct} as the struct type {@code target}: its field values in the
   * target's field order, each retyped to its target field; {@code null} when a field does not fit.
   * Native types a struct literal once and fails on another field order or a null field of another
   * type.
   */
  private static BoundExpression retypeStruct(ScalarFunctionExpression struct, LogicalType target) {
    if (!compatibleStruct(struct, target)) {
      return null;
    }
    List<LogicalType.StructField> fields = structFields(struct.type());
    List<BoundExpression> children = new ArrayList<>();
    for (LogicalType.StructField wanted : structFields(target)) {
      int index = fields.indexOf(fieldNamed(fields, wanted.name()));
      BoundExpression retyped = retype(struct.children().get(index), wanted.type());
      if (retyped == null) {
        return null;
      }
      children.add(retyped);
    }
    return new ScalarFunctionExpression(
        struct.expressionType(),
        struct.overload(),
        children,
        target,
        struct.nullable(),
        struct.alias(),
        struct.span());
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
