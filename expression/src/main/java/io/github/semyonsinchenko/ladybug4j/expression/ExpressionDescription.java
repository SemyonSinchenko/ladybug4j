package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ListConstant;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The immutable, binder-free description of one expression tree node, one variant per native
 * evaluator family: a {@link Literal} or query {@link Parameter}, a {@link Reference} to an input
 * vector, a scalar {@link Function} with its kernel descriptor, a {@link Case}, a {@link
 * LambdaVariable} or a {@link ListLambda}. Each worker creates its own evaluators from a shared
 * description through {@link ExpressionEvaluators#create}.
 *
 * <p>Descriptions compare structurally and cache their hash code, so plan-time code can key on them
 * without re-walking the tree.
 *
 * <p>Lifetime: immutable plan data ({@code IMMUTABLE_PLAN}); safe to share between workers.
 */
public sealed interface ExpressionDescription {

  /** The native evaluator family of this node. */
  EvaluatorFamily family();

  /** The logical result type ID. */
  default LogicalTypeId type() {
    return logicalType().id();
  }

  /**
   * The complete logical result type, with every child type and array size of a {@code LIST} or
   * {@code ARRAY}.
   */
  LogicalType logicalType();

  /** The source span and rendering of the expression. */
  SourceRef source();

  /**
   * Whether {@code function} is evaluated with short-circuit: a two-operand {@code AND} or {@code
   * OR} whose right operand may raise. Its right operand runs only at the rows the left leaves
   * undecided; with an error-free right operand every backend may evaluate both operands densely.
   */
  static boolean shortCircuits(Function function) {
    ScalarImplementation implementation = function.kernel().implementation();
    return (implementation == ScalarImplementation.AND || implementation == ScalarImplementation.OR)
        && function.children().size() == 2
        && mayRaise(function.children().get(1));
  }

  /** Whether evaluating {@code description} may raise an error for some input. */
  static boolean mayRaise(ExpressionDescription description) {
    return switch (description) {
      case Literal _, Parameter _, Reference _, LambdaVariable _ -> false;
      case Function function ->
          (function.kernel().errorBehavior() != ErrorBehavior.NEVER
                  && !ConstantDivisors.cannotFail(function))
              || anyMayRaise(function.children());
      case Case caseExpression -> anyMayRaise(caseExpression.children());
      case ListLambda lambda ->
          lambda.kernel().errorBehavior() != ErrorBehavior.NEVER
              || mayRaise(lambda.list())
              || mayRaise(lambda.body());
    };
  }

  private static boolean anyMayRaise(List<ExpressionDescription> descriptions) {
    for (ExpressionDescription description : descriptions) {
      if (mayRaise(description)) {
        return true;
      }
    }
    return false;
  }

  /**
   * A constant: a {@code Boolean} ({@code BOOL}), {@code Long} ({@code INT64}), {@link Int128}
   * ({@code INT128}, {@code UINT128}), the scaled integer of a {@code DECIMAL} in its physical
   * width's wrapper, {@code Integer} day count ({@code DATE}), {@link Utf8Constant} ({@code
   * STRING}), or {@code null} of any of those types or of {@code ANY}.
   */
  final class Literal implements ExpressionDescription {
    private final LogicalType logicalType;
    private final LogicalTypeId type;
    private final Object value;
    private final SourceRef source;
    private final int hash;

    public Literal(LogicalTypeId type, Object value, SourceRef source) {
      this(LogicalType.of(type), value, source);
    }

    /**
     * A constant of a complete type; a {@code LIST}, {@code ARRAY}, {@code STRUCT}, {@code MAP}, or
     * {@code UNION} literal is always the typed null an implicit cast gives an untyped {@code
     * NULL}.
     */
    public Literal(LogicalType logicalType, Object value, SourceRef source) {
      this.logicalType = Objects.requireNonNull(logicalType, "logicalType");
      this.type = logicalType.id();
      this.source = Objects.requireNonNull(source, "source");
      boolean typed =
          switch (type) {
            case BOOL -> value == null || value instanceof Boolean;
            // Integer constants are held in their width's primitive wrapper; unsigned widths hold
            // their bit pattern.
            case INT64, SERIAL, UINT64 -> value == null || value instanceof Long;
            case INT32, UINT32 -> value == null || value instanceof Integer;
            case INT16, UINT16 -> value == null || value instanceof Short;
            case INT8, UINT8 -> value == null || value instanceof Byte;
            // UINT128 holds its bit pattern, an INTERVAL and a UUID their two stored words.
            case INT128, UINT128, INTERVAL, UUID -> value == null || value instanceof Int128;
            // A decimal holds its scaled integer in the wrapper of its physical width.
            case DECIMAL ->
                value == null
                    || switch (logicalType.physicalType().width()) {
                      case Short.BYTES -> value instanceof Short;
                      case Integer.BYTES -> value instanceof Integer;
                      case Long.BYTES -> value instanceof Long;
                      default -> value instanceof Int128;
                    };
            case DOUBLE -> value == null || value instanceof Double;
            case FLOAT -> value == null || value instanceof Float;
            case DATE -> value == null || value instanceof Integer;
            // A timestamp holds its count in the type's unit.
            case TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ ->
                value == null || value instanceof Long;
            // BLOB and JSON constants are byte strings too.
            case STRING, BLOB, JSON -> value == null || value instanceof Utf8Constant;
            // A LIST literal is the LABEL rewrite's table-indexed STRING list, or a list
            // parameter's value of exactly the literal's type.
            case LIST ->
                value == null
                    || value instanceof List<?>
                    || (value instanceof ListConstant list && list.type().equals(logicalType));
            // An INTERNAL_ID literal is only the typed null a cast gives a list's NULL element.
            case ANY, ARRAY, STRUCT, MAP, UNION, INTERNAL_ID -> value == null;
            case NODE, REL, RECURSIVE_REL, POINTER -> false;
          };
      if (!typed) {
        throw new IllegalArgumentException(
            "literal of type " + type + " cannot hold " + describe(value));
      }
      this.value = value;
      this.hash = Objects.hash(logicalType, valueHash(value), source);
    }

    @Override
    public EvaluatorFamily family() {
      return EvaluatorFamily.LITERAL;
    }

    @Override
    public LogicalType logicalType() {
      return logicalType;
    }

    /** The constant, or {@code null}. */
    public Object value() {
      return value;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Literal that
          && hash == that.hash
          && logicalType.equals(that.logicalType)
          && valueEquals(value, that.value)
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "Literal[" + type + " " + source.renderedText() + "]";
    }

    private static String describe(Object value) {
      return value == null ? "null" : value.getClass().getSimpleName();
    }

    private static int valueHash(Object value) {
      // Floating constants compare by raw bits: -0.0 and 0.0, and NaNs of different bits, differ.
      if (value instanceof Double floating) {
        return Long.hashCode(Double.doubleToRawLongBits(floating));
      }
      if (value instanceof Float floating) {
        return Float.floatToRawIntBits(floating);
      }
      if (value instanceof Utf8Constant text) {
        return Arrays.hashCode(text.copyBytes());
      }
      if (value instanceof List<?> values) {
        int hash = 1;
        for (Object element : values) {
          hash = 31 * hash + valueHash(element);
        }
        return hash;
      }
      return Objects.hashCode(value);
    }

    private static boolean valueEquals(Object left, Object right) {
      if (left instanceof Double l && right instanceof Double r) {
        return Double.doubleToRawLongBits(l) == Double.doubleToRawLongBits(r);
      }
      if (left instanceof Float l && right instanceof Float r) {
        return Float.floatToRawIntBits(l) == Float.floatToRawIntBits(r);
      }
      if (left instanceof Utf8Constant l && right instanceof Utf8Constant r) {
        return Arrays.equals(l.copyBytes(), r.copyBytes());
      }
      if (left instanceof List<?> l && right instanceof List<?> r) {
        if (l.size() != r.size()) {
          return false;
        }
        for (int i = 0; i < l.size(); i++) {
          if (!valueEquals(l.get(i), r.get(i))) {
            return false;
          }
        }
        return true;
      }
      return Objects.equals(left, right);
    }
  }

  /**
   * A query parameter: a constant of the literal family whose value the evaluator reads from the
   * execution's {@link ExecutionParameters} at {@code index} when it is created, as native's
   * literal evaluator re-reads a parameter's current value. The description holds no value, so a
   * plan is shared by every execution whose values have the same types.
   */
  final class Parameter implements ExpressionDescription {
    private final LogicalType logicalType;
    private final int index;
    private final SourceRef source;
    private final int hash;

    public Parameter(LogicalType logicalType, int index, SourceRef source) {
      this.logicalType = Objects.requireNonNull(logicalType, "logicalType");
      if (index < 0) {
        throw new IllegalArgumentException("negative parameter index " + index);
      }
      this.index = index;
      this.source = Objects.requireNonNull(source, "source");
      this.hash = Objects.hash(logicalType, index, source);
    }

    @Override
    public EvaluatorFamily family() {
      return EvaluatorFamily.LITERAL;
    }

    @Override
    public LogicalType logicalType() {
      return logicalType;
    }

    /** The parameter's position in the statement's parameter names. */
    public int index() {
      return index;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    /**
     * The literal this parameter is for one execution: its value from {@code parameters}, checked
     * against the type like any literal's.
     *
     * @throws IllegalStateException when the execution has no value of this type at the index
     */
    public Literal resolve(ExecutionParameters parameters) {
      Object value = parameters.value(index, source);
      try {
        return new Literal(logicalType, value, source);
      } catch (IllegalArgumentException mismatch) {
        throw new IllegalStateException(
            "parameter " + source.renderedText() + " planned as " + logicalType, mismatch);
      }
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Parameter that
          && hash == that.hash
          && index == that.index
          && logicalType.equals(that.logicalType)
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "Parameter[" + logicalType.id() + " " + index + " " + source.renderedText() + "]";
    }
  }

  /** A read of an input vector already computed into the caller's chunks. */
  final class Reference implements ExpressionDescription {
    private final LogicalType type;
    private final DataPos position;
    private final SourceRef source;
    private final int hash;

    public Reference(LogicalTypeId type, DataPos position, SourceRef source) {
      this(LogicalType.of(type), position, source);
    }

    public Reference(LogicalType type, DataPos position, SourceRef source) {
      this.type = Objects.requireNonNull(type, "type");
      this.position = Objects.requireNonNull(position, "position");
      this.source = Objects.requireNonNull(source, "source");
      this.hash = Objects.hash(type, position, source);
    }

    @Override
    public EvaluatorFamily family() {
      return EvaluatorFamily.REFERENCE;
    }

    @Override
    public LogicalType logicalType() {
      return type;
    }

    /** The input vector's position. */
    public DataPos position() {
      return position;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Reference that
          && hash == that.hash
          && type.equals(that.type)
          && position.equals(that.position)
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "Reference[" + type + " " + position + " " + source.renderedText() + "]";
    }
  }

  /** A scalar function over its children, evaluated by the kernel its descriptor names. */
  final class Function implements ExpressionDescription {
    private final FunctionOverload overload;
    private final KernelDescriptor kernel;
    private final List<ExpressionDescription> children;
    private final LogicalType type;
    private final SourceRef source;
    private final int hash;

    public Function(
        FunctionOverload overload,
        KernelDescriptor kernel,
        List<ExpressionDescription> children,
        LogicalTypeId type,
        SourceRef source) {
      this(overload, kernel, children, LogicalType.of(type), source);
    }

    /** A function whose complete result type may be a {@code LIST} or {@code ARRAY}. */
    public Function(
        FunctionOverload overload,
        KernelDescriptor kernel,
        List<ExpressionDescription> children,
        LogicalType type,
        SourceRef source) {
      this.overload = Objects.requireNonNull(overload, "overload");
      this.kernel = Objects.requireNonNull(kernel, "kernel");
      this.children = List.copyOf(children);
      this.type = Objects.requireNonNull(type, "type");
      this.source = Objects.requireNonNull(source, "source");
      if (!kernel.implementation().evaluates(overload.scalarImplementation())) {
        throw new IllegalArgumentException(
            "kernel " + kernel.implementation() + " does not implement " + overload.name());
      }
      if (kernel.implementation() == ScalarImplementation.PATTERN_PACK
          && type.id() != LogicalTypeId.NODE
          && type.id() != LogicalTypeId.REL) {
        throw new IllegalArgumentException("a pattern value has type NODE or REL, not " + type);
      }
      if (kernel.implementation() == ScalarImplementation.PATH_PACK
          && type.id() != LogicalTypeId.RECURSIVE_REL) {
        throw new IllegalArgumentException("a path value has type RECURSIVE_REL, not " + type);
      }
      if (!kernel.implementation().isVarLength()
          && kernel.inputTypes().size() != this.children.size()) {
        throw new IllegalArgumentException(
            overload.name()
                + " kernel takes "
                + kernel.inputTypes().size()
                + " inputs, got "
                + this.children.size());
      }
      this.hash = Objects.hash(overload, kernel, this.children, type, source);
    }

    @Override
    public EvaluatorFamily family() {
      // Native maps a node or relationship value to its own pattern evaluator family, and a path
      // value to its path evaluator family.
      ScalarImplementation implementation = kernel.implementation();
      if (implementation == ScalarImplementation.PATTERN_PACK) {
        return EvaluatorFamily.NODE_REL;
      }
      return implementation == ScalarImplementation.PATH_PACK
          ? EvaluatorFamily.PATH
          : EvaluatorFamily.FUNCTION;
    }

    @Override
    public LogicalType logicalType() {
      return type;
    }

    /** The resolved overload. */
    public FunctionOverload overload() {
      return overload;
    }

    /** The kernel descriptor of the overload's physical input types. */
    public KernelDescriptor kernel() {
      return kernel;
    }

    /** The argument descriptions in native order. */
    public List<ExpressionDescription> children() {
      return children;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Function that
          && hash == that.hash
          && overload.equals(that.overload)
          && kernel.equals(that.kernel)
          && children.equals(that.children)
          && type.equals(that.type)
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "Function[" + overload.name() + " " + source.renderedText() + "]";
    }
  }

  /**
   * Native {@code CaseExpressionEvaluator}'s expression: alternatives tried in order, each a {@code
   * BOOL} condition and a result of {@link #logicalType()}, then the ELSE, which the binder always
   * supplies (a typed null when the query has none). Each branch is evaluated only over the rows
   * that reach it.
   */
  final class Case implements ExpressionDescription {
    private final List<ExpressionDescription> whens;
    private final List<ExpressionDescription> thens;
    private final ExpressionDescription elseExpression;
    private final LogicalType type;
    private final SourceRef source;
    private final int hash;

    public Case(
        List<ExpressionDescription> whens,
        List<ExpressionDescription> thens,
        ExpressionDescription elseExpression,
        LogicalType type,
        SourceRef source) {
      this.whens = List.copyOf(whens);
      this.thens = List.copyOf(thens);
      this.elseExpression = Objects.requireNonNull(elseExpression, "elseExpression");
      this.type = Objects.requireNonNull(type, "type");
      this.source = Objects.requireNonNull(source, "source");
      if (this.whens.isEmpty() || this.whens.size() != this.thens.size()) {
        throw new IllegalArgumentException(
            "a CASE needs one THEN per WHEN, got " + this.whens.size() + " and " + thens.size());
      }
      for (ExpressionDescription when : this.whens) {
        if (when.type() != LogicalTypeId.BOOL) {
          throw new IllegalArgumentException("a CASE condition has type BOOL, not " + when.type());
        }
      }
      this.hash = Objects.hash(this.whens, this.thens, elseExpression, type, source);
    }

    @Override
    public EvaluatorFamily family() {
      return EvaluatorFamily.CASE_ELSE;
    }

    @Override
    public LogicalType logicalType() {
      return type;
    }

    /** The conditions in alternative order. */
    public List<ExpressionDescription> whens() {
      return whens;
    }

    /** The results in alternative order. */
    public List<ExpressionDescription> thens() {
      return thens;
    }

    public ExpressionDescription elseExpression() {
      return elseExpression;
    }

    /** Every branch: each condition and result in alternative order, then the ELSE. */
    public List<ExpressionDescription> children() {
      List<ExpressionDescription> children = new java.util.ArrayList<>(2 * whens.size() + 1);
      for (int i = 0; i < whens.size(); i++) {
        children.add(whens.get(i));
        children.add(thens.get(i));
      }
      children.add(elseExpression);
      return children;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Case that
          && hash == that.hash
          && whens.equals(that.whens)
          && thens.equals(that.thens)
          && elseExpression.equals(that.elseExpression)
          && type.equals(that.type)
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "Case[" + type + " " + source.renderedText() + "]";
    }
  }

  /**
   * A lambda variable, native {@code LambdaParamEvaluator}'s expression: the current element of the
   * enclosing list lambda whose variables include {@code variable}, a bound variable's unique name.
   */
  final class LambdaVariable implements ExpressionDescription {
    private final LogicalType type;
    private final String variable;
    private final SourceRef source;
    private final int hash;

    public LambdaVariable(LogicalType type, String variable, SourceRef source) {
      this.type = Objects.requireNonNull(type, "type");
      this.variable = Objects.requireNonNull(variable, "variable");
      this.source = Objects.requireNonNull(source, "source");
      this.hash = Objects.hash(type, variable, source);
    }

    @Override
    public EvaluatorFamily family() {
      return EvaluatorFamily.LAMBDA_PARAM;
    }

    @Override
    public LogicalType logicalType() {
      return type;
    }

    /** The bound variable's unique name. */
    public String variable() {
      return variable;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof LambdaVariable that
          && hash == that.hash
          && type.equals(that.type)
          && variable.equals(that.variable)
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "LambdaVariable[" + variable + " " + source.renderedText() + "]";
    }
  }

  /**
   * A list lambda function, native {@code ListLambdaEvaluator}'s expression: {@code
   * LIST_TRANSFORM}, {@code LIST_FILTER} or a quantifier over a list, with the lambda's variables,
   * all bound to each element, and its body, evaluated in the list's element domain. References in
   * the body to the caller's inputs are the values captured from each element's parent row.
   */
  final class ListLambda implements ExpressionDescription {
    private final FunctionOverload overload;
    private final KernelDescriptor kernel;
    private final ExpressionDescription list;
    private final List<String> variables;
    private final ExpressionDescription body;
    private final LogicalType type;
    private final SourceRef source;
    private final int hash;

    public ListLambda(
        FunctionOverload overload,
        KernelDescriptor kernel,
        ExpressionDescription list,
        List<String> variables,
        ExpressionDescription body,
        LogicalType type,
        SourceRef source) {
      this.overload = Objects.requireNonNull(overload, "overload");
      this.kernel = Objects.requireNonNull(kernel, "kernel");
      this.list = Objects.requireNonNull(list, "list");
      this.variables = List.copyOf(variables);
      this.body = Objects.requireNonNull(body, "body");
      this.type = Objects.requireNonNull(type, "type");
      this.source = Objects.requireNonNull(source, "source");
      if (!overload.scalarImplementation().isListLambda()
          || kernel.implementation() != overload.scalarImplementation()) {
        throw new IllegalArgumentException(overload.name() + " is not a list lambda function");
      }
      this.hash = Objects.hash(overload, kernel, list, this.variables, body, type, source);
    }

    @Override
    public EvaluatorFamily family() {
      return EvaluatorFamily.LIST_LAMBDA;
    }

    @Override
    public LogicalType logicalType() {
      return type;
    }

    /** The resolved overload. */
    public FunctionOverload overload() {
      return overload;
    }

    /** The descriptor, which names the fusion boundary. */
    public KernelDescriptor kernel() {
      return kernel;
    }

    /** The list argument, in the caller's row domain. */
    public ExpressionDescription list() {
      return list;
    }

    /** The unique names of the lambda's variables. */
    public List<String> variables() {
      return variables;
    }

    /** The body, in the list's element domain. */
    public ExpressionDescription body() {
      return body;
    }

    /** Whether this is a quantifier, which writes one {@code BOOL} per list. */
    public boolean quantifier() {
      return overload.scalarImplementation().isQuantifier();
    }

    /** Whether this filters elements rather than transforming them. */
    public boolean filter() {
      return overload.scalarImplementation()
          == io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation.LIST_FILTER;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ListLambda that
          && hash == that.hash
          && overload.equals(that.overload)
          && kernel.equals(that.kernel)
          && list.equals(that.list)
          && variables.equals(that.variables)
          && body.equals(that.body)
          && type.equals(that.type)
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "ListLambda[" + overload.name() + " " + source.renderedText() + "]";
    }
  }
}
