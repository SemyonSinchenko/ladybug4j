package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.CaseExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LambdaExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ParameterExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.VariableExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TypeAdmission;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.ConstantListMembership;
import io.github.semyonsinchenko.ladybug4j.function.FunctionContracts;
import io.github.semyonsinchenko.ladybug4j.function.FunctionMismatchException;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.RewriteFunctionSet;
import io.github.semyonsinchenko.ladybug4j.function.UnsupportedBuiltin;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionKind;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.function.spi.AggregateDefinition;
import io.github.semyonsinchenko.ladybug4j.function.spi.ScalarDefinition;
import io.github.semyonsinchenko.ladybug4j.function.string.RegexSupport;
import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedCaseExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLambdaExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedOperatorExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedParameterExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedPropertyExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedSubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.model.SubqueryType;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of native {@code ExpressionBinder} and {@code src/binder/bind_expression} at {@code v0.22.1}
 * for the supported subset. Binding follows native call order exactly, because unique names come
 * from one per-statement counter: a construct outside the subset still binds its children first so
 * a native error inside them keeps precedence over the unsupported-feature diagnostic.
 */
final class ExpressionBinder {

  static final String BINDER = "Binder exception: ";
  static final String CATALOG = "Catalog exception: ";

  private final BindingState state;
  private final MatchBinder matches;

  /** Folding errors recorded while connectives' operands bind, innermost connective on top. */
  private final ArrayDeque<List<DeferredFold>> deferredFolds = new ArrayDeque<>();

  /**
   * The match binder shares this expression binder, as native's binder and expression binder share
   * one state: a subquery expression binds a graph pattern.
   */
  ExpressionBinder(BindingState state) {
    this.state = state;
    this.matches = new MatchBinder(this, new GraphPatternBinder(state, this));
  }

  MatchBinder matches() {
    return matches;
  }

  /**
   * Native {@code ExpressionBinder::bindExpression}: bind, simplify, then fold constants. While the
   * operands of an {@code AND}, {@code OR} or {@code CASE} bind, a folding error is recorded with
   * the expression it came from rather than thrown; once the connective is simplified, the first
   * recorded error whose expression the result still holds is thrown, or handed to an enclosing
   * connective. An operand the simplification drops is thus never evaluated, as the binder spec
   * requires, and a folding error outside these connectives fails binding at once.
   */
  BoundExpression bind(ParsedExpression parsed) {
    if (state.bindOrderByAfterAggregate && state.scope.contains(parsed.rawName())) {
      return state.scope.get(parsed.rawName());
    }
    List<DeferredFold> frame = isShortCircuitConnective(parsed) ? new ArrayList<>() : null;
    if (frame != null) {
      deferredFolds.push(frame);
    }
    BoundExpression expression;
    try {
      expression =
          switch (parsed) {
            case ParsedOperatorExpression operator -> bindOperator(operator);
            case ParsedFunctionExpression function -> bindFunctionOrComprehension(function);
            case ParsedPropertyExpression property -> bindProperty(property);
            case ParsedLiteralExpression literal -> bindLiteral(literal);
            case ParsedVariableExpression variable -> bindVariable(variable);
            case ParsedLambdaExpression lambda -> bindLambdaPlaceholder(lambda);
            case ParsedSubqueryExpression subquery -> bindSubquery(subquery);
            case ParsedCaseExpression caseExpression -> bindCase(caseExpression);
            case ParsedParameterExpression parameter -> bindParameter(parameter);
          };
      expression = simplify(expression);
    } finally {
      if (frame != null) {
        deferredFolds.pop();
      }
    }
    if (frame != null) {
      resolveDeferredFolds(frame, expression);
    }
    if (needsFold(expression)) {
      return foldOrDefer(expression);
    }
    return expression;
  }

  /**
   * A list literal shaped like a pattern comprehension, {@code [(a)-->(b) | b.name]}: an element
   * that is a top-level {@code |} whose left operand is written {@code (…)-…-(…)}. Native has no
   * pattern comprehension and parses it as a list literal over {@code |} and arithmetic, whose
   * pattern variables are not in scope.
   */
  private static final java.util.regex.Pattern PATTERN_COMPREHENSION =
      java.util.regex.Pattern.compile(
          "\\(.*\\)\\s*<?-.*-\\s*>?\\s*\\(.*\\)", java.util.regex.Pattern.DOTALL);

  /**
   * {@link #bindFunction}, except that a list literal shaped like a pattern comprehension that
   * fails to bind reports pattern comprehension as unsupported instead of native's misleading
   * binder error. A list literal that binds is unaffected.
   */
  private BoundExpression bindFunctionOrComprehension(ParsedFunctionExpression function) {
    if (!function.functionName().equals("LIST_CREATION")) {
      return bindFunction(function);
    }
    try {
      return bindFunction(function);
    } catch (BinderException failure) {
      for (ParsedExpression element : function.children()) {
        if (element instanceof ParsedFunctionExpression or
            && or.functionName().equals("BITWISE_OR")
            && PATTERN_COMPREHENSION.matcher(or.children().getFirst().rawName()).matches()) {
          throw UnsupportedExpressions.reject("pattern comprehension: " + function.rawName());
        }
      }
      throw failure;
    }
  }

  /** A folding error and the unfolded expression it came from. */
  private record DeferredFold(BoundExpression expression, BinderException error) {}

  private static boolean isShortCircuitConnective(ParsedExpression parsed) {
    return parsed instanceof ParsedCaseExpression
        || (parsed instanceof ParsedOperatorExpression operator
            && (operator.type() == ExpressionType.AND || operator.type() == ExpressionType.OR));
  }

  /**
   * Throws the first error of {@code frame} whose expression {@code result} still holds, or hands
   * every such error to the enclosing connective's frame.
   */
  private void resolveDeferredFolds(List<DeferredFold> frame, BoundExpression result) {
    for (DeferredFold deferred : frame) {
      if (!holds(result, deferred.expression())) {
        continue;
      }
      if (deferredFolds.isEmpty()) {
        throw deferred.error();
      }
      deferredFolds.peek().add(deferred);
    }
  }

  /** Whether {@code expression} is {@code part} or has it among its descendants, by identity. */
  private static boolean holds(BoundExpression expression, BoundExpression part) {
    if (expression == part) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (holds(child, part)) {
        return true;
      }
    }
    return false;
  }

  /** {@link #fold}, recording a folding error inside a connective's operand instead of throwing. */
  private BoundExpression foldOrDefer(BoundExpression expression) {
    try {
      return fold(expression);
    } catch (BinderException error) {
      if (deferredFolds.isEmpty()) {
        throw error;
      }
      deferredFolds.peek().add(new DeferredFold(expression, error));
      return expression;
    }
  }

  /**
   * Native {@code bindSubqueryExpression}: save the scope, bind the pattern and its predicate, then
   * name the subquery, its {@code COUNT_STAR} aggregate and, for {@code EXISTS}, the literal {@code
   * 0}, in that order, and restore the scope. The projection takes the subquery's name; native's
   * {@code setUniqueName} on the shared {@code COUNT_STAR} object renames the aggregate itself for
   * {@code COUNT}.
   */
  private BoundExpression bindSubquery(ParsedSubqueryExpression parsed) {
    String exclusion = state.subqueryExclusion;
    BinderScope saved = state.scope.copy();
    MatchBinder.Bound pattern =
        matches.bindSubqueryPattern(parsed.patternElements(), parsed.where());
    String uniqueName = state.uniqueName(parsed.rawName());
    FunctionOverload countStarOverload =
        state.registry.lookup("COUNT_STAR").orElseThrow().matchAggregate(List.of(), false);
    String countStarName = state.uniqueName("COUNT_STAR");
    boolean count = parsed.subqueryType() == SubqueryType.COUNT;
    AggregateFunctionExpression countStar =
        new AggregateFunctionExpression(
            count ? uniqueName : countStarName, countStarOverload, List.of(), null, parsed.span());
    BoundExpression projection = countStar;
    if (!count) {
      BoundExpression zero =
          literal(BoundValue.IntegerValue.int64(0), LogicalType.INT64, parsed.span());
      projection =
          ((ScalarFunctionExpression)
                  bindComparison(
                      ExpressionType.GREATER_THAN, List.of(countStar, zero), parsed.span()))
              .withUniqueName(uniqueName);
    }
    state.scope.restore(saved);
    requireSupportedSubquery(parsed, exclusion);
    state.subqueryGraphs.put(uniqueName, pattern.collection);
    return new SubqueryExpression(
        uniqueName,
        parsed.rawName(),
        parsed.subqueryType(),
        pattern.collection.snapshot(),
        pattern.predicate,
        countStar,
        projection,
        null,
        parsed.span());
  }

  /**
   * The subquery positions Ladybug4j does not plan, checked after the subquery binds so a native
   * error inside it takes precedence: a subquery in an {@code OPTIONAL MATCH} WHERE, a lambda or
   * quantifier body, or an {@code ORDER BY} key that is not a projected column.
   */
  private static void requireSupportedSubquery(ParsedSubqueryExpression parsed, String exclusion) {
    if (exclusion != null) {
      UnsupportedExpressions.reject("subquery " + parsed.rawName() + " in " + exclusion);
    }
  }

  /** Binds {@code parsed} where a subquery is excluded, naming the position for the diagnostic. */
  BoundExpression bindExcludingSubqueries(ParsedExpression parsed, String position) {
    String outer = state.subqueryExclusion;
    state.subqueryExclusion = position;
    try {
      return bind(parsed);
    } finally {
      state.subqueryExclusion = outer;
    }
  }

  /** {@link #bindWhere} where a subquery is excluded. */
  BoundExpression bindWhereExcludingSubqueries(ParsedExpression parsed, String position) {
    String outer = state.subqueryExclusion;
    state.subqueryExclusion = position;
    try {
      return bindWhere(parsed);
    } finally {
      state.subqueryExclusion = outer;
    }
  }

  /** Native {@code Binder::bindWhereExpression}. */
  BoundExpression bindWhere(ParsedExpression parsed) {
    BoundExpression predicate = bind(parsed);
    return implicitCast(predicate, LogicalType.BOOL);
  }

  /**
   * Native {@code bindCaseExpression}. Every THEN and the ELSE are bound once to find the result
   * type, consuming their unique-name IDs, before the CASE takes its own name; then the ELSE, the
   * operand, and each alternative's WHEN and THEN are bound again in that order and cast. The
   * result type is the combined type of the results, or, when they do not combine or one cannot be
   * cast to it, the last typed THEN's, else the ELSE's.
   *
   * <p>A simple CASE compares the operand with each WHEN value through {@code EQUALS}, a null WHEN
   * value too, so its alternative matches no row. Native rewrites a null WHEN value as {@code
   * IS_NULL(NULL)}, which selects every row: a native defect, fixed upstream after the tag.
   */
  private BoundExpression bindCase(ParsedCaseExpression parsed) {
    List<BoundExpression> results = new ArrayList<>();
    for (ParsedCaseExpression.Alternative alternative : parsed.alternatives()) {
      results.add(bind(alternative.then()));
    }
    parsed.elseExpression().ifPresent(elseExpression -> results.add(bind(elseExpression)));
    LogicalType resultType = caseResultType(parsed, results);
    String name = state.uniqueName(parsed.rawName());
    BoundExpression elseExpression =
        parsed.elseExpression().isPresent()
            ? bind(parsed.elseExpression().get())
            : new LiteralExpression(
                state.uniqueName("NULL"),
                new BoundValue.NullValue(),
                LogicalType.ANY,
                null,
                parsed.span());
    elseExpression = implicitCast(elseExpression, resultType);
    List<CaseExpression.Alternative> alternatives = new ArrayList<>();
    if (parsed.caseOperand().isPresent()) {
      BoundExpression operand = bind(parsed.caseOperand().get());
      for (ParsedCaseExpression.Alternative alternative : parsed.alternatives()) {
        // Native order: WHEN, its cast and comparison, then the THEN.
        BoundExpression value = implicitCast(bind(alternative.when()), operand.type());
        BoundExpression when =
            bindComparison(
                ExpressionType.EQUALS, List.of(operand, value), alternative.when().span());
        BoundExpression then = implicitCast(bind(alternative.then()), resultType);
        alternatives.add(new CaseExpression.Alternative(when, then));
      }
    } else {
      for (ParsedCaseExpression.Alternative alternative : parsed.alternatives()) {
        BoundExpression when = implicitCast(bind(alternative.when()), LogicalType.BOOL);
        BoundExpression then = implicitCast(bind(alternative.then()), resultType);
        alternatives.add(new CaseExpression.Alternative(when, then));
      }
    }
    return new CaseExpression(name, alternatives, elseExpression, resultType, null, parsed.span());
  }

  /** The CASE result type of {@code results}: every THEN, then the ELSE when present. */
  private static LogicalType caseResultType(
      ParsedCaseExpression parsed, List<BoundExpression> results) {
    LogicalType combined = ListFunctionBinder.tryCombineDataType(results);
    if (combined != null) {
      boolean castable = true;
      for (BoundExpression result : results) {
        castable &= canImplicitlyCast(result, combined);
      }
      if (castable) {
        return combined;
      }
    }
    LogicalType fallback = LogicalType.ANY;
    for (int i = 0; i < parsed.alternatives().size(); i++) {
      if (results.get(i).type().id() != LogicalTypeId.ANY) {
        fallback = results.get(i).type();
      }
    }
    if (fallback.id() == LogicalTypeId.ANY && parsed.elseExpression().isPresent()) {
      fallback = results.getLast().type();
    }
    return fallback;
  }

  /** Native {@code canImplicitlyCast}: whether {@code implicitCastIfNecessary} accepts the cast. */
  private static boolean canImplicitlyCast(BoundExpression expression, LogicalType type) {
    return expression.type().equals(type)
        || ListFunctionBinder.containsAny(type)
        || ListFunctionBinder.compatible(expression, type)
        || CastRules.hasImplicitCast(expression.type(), type);
  }

  private BoundExpression bindOperator(ParsedOperatorExpression parsed) {
    List<BoundExpression> children = new ArrayList<>();
    for (ParsedExpression child : parsed.children()) {
      BoundExpression bound = bind(child);
      children.add(bound);
    }
    return switch (parsed.type()) {
      case AND -> bindAnd(children, parsed.span());
      case OR -> bindBoolean(ExpressionType.OR, children, parsed.span());
      case XOR -> bindBoolean(ExpressionType.XOR, children, parsed.span());
      case NOT -> bindNot(children.get(0), parsed.span());
      case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS ->
          bindComparison(parsed.type(), children, parsed.span());
      case IS_NOT_NULL -> bindPatternNullTest(ExpressionType.IS_NOT_NULL, children.get(0), parsed);
      case IS_NULL -> bindPatternNullTest(ExpressionType.IS_NULL, children.get(0), parsed);
      case PROPERTY,
          LITERAL,
          STAR,
          VARIABLE,
          PATH,
          PATTERN,
          PARAMETER,
          FUNCTION,
          AGGREGATE_FUNCTION,
          SUBQUERY,
          CASE_ELSE,
          GRAPH,
          LAMBDA,
          INVALID -> {
        throw UnsupportedExpressions.reject(parsed.type() + " operator: " + parsed.rawName());
      }
    };
  }

  /**
   * Native {@code bindBooleanExpression(AND, ...)}: children cast to {@code BOOL}, three-valued.
   */
  BoundExpression bindAnd(List<BoundExpression> children, SourceSpan span) {
    return bindBoolean(ExpressionType.AND, children, span);
  }

  /**
   * Native {@code bindBooleanExpression(AND or OR, ...)}: children cast to {@code BOOL},
   * three-valued.
   */
  private BoundExpression bindBoolean(
      ExpressionType type, List<BoundExpression> children, SourceSpan span) {
    List<BoundExpression> casted = new ArrayList<>();
    boolean nullable = false;
    for (BoundExpression child : children) {
      BoundExpression cast = implicitCast(child, LogicalType.BOOL);
      casted.add(cast);
      nullable |= cast.nullable();
    }
    return new ScalarFunctionExpression(
        type, operatorOverload(type.name()), casted, LogicalType.BOOL, nullable, null, span);
  }

  /**
   * Native {@code bindBooleanExpression(NOT, ...)}: the operand cast to {@code BOOL}, null for a
   * null operand.
   */
  private BoundExpression bindNot(BoundExpression child, SourceSpan span) {
    BoundExpression cast = implicitCast(child, LogicalType.BOOL);
    return new ScalarFunctionExpression(
        ExpressionType.NOT,
        operatorOverload("NOT"),
        List.of(cast),
        LogicalType.BOOL,
        cast.nullable(),
        null,
        span);
  }

  /** Native {@code combineBooleanExpressions(AND, left, right)}; either side may be absent. */
  BoundExpression combineAnd(BoundExpression left, BoundExpression right) {
    if (left == null) {
      return right;
    }
    if (right == null) {
      return left;
    }
    return bindAnd(List.of(left, right), left.span());
  }

  /** Native {@code createEqualityComparisonExpression}. */
  BoundExpression equality(BoundExpression left, BoundExpression right, SourceSpan span) {
    return bindComparison(ExpressionType.EQUALS, List.of(left, right), span);
  }

  /** Native {@code bindComparisonExpression}: combine operand types, then force-cast both sides. */
  private BoundExpression bindComparison(
      ExpressionType type, List<BoundExpression> children, SourceSpan span) {
    if (isPattern(children.get(0)) && isPattern(children.get(1))) {
      return bindComparison(
          type, List.of(internalId(children.get(0)), internalId(children.get(1))), span);
    }
    if (isNested(children.get(0).type()) || isNested(children.get(1).type())) {
      return bindNestedComparison(type, children, span);
    }
    // A decimal combines by its precision and scale, so its common type is a complete type.
    boolean decimal =
        children.stream().anyMatch(child -> child.type().id() == LogicalTypeId.DECIMAL);
    LogicalType combinedType = decimal ? ListFunctionBinder.tryCombineDataType(children) : null;
    LogicalTypeId combined =
        decimal ? (combinedType == null ? null : combinedType.id()) : tryCombineDataType(children);
    if (combined == null) {
      throw new BinderException(
          BINDER
              + "Type Mismatch: Cannot compare types "
              + children.get(0).type()
              + " and "
              + children.get(1).type(),
          span);
    }
    if (combined == LogicalTypeId.ANY) {
      combined = LogicalTypeId.INT8;
    }
    if (combined == LogicalTypeId.DOUBLE
        && isExactNumeric(children.get(0).type())
        && isExactNumeric(children.get(1).type())) {
      return bindExactComparison(type, children, span);
    }
    FunctionOverload overload =
        state.registry.lookup(type.name()).orElseThrow().matchScalar(List.of(combined, combined));
    boolean allNull = children.stream().allMatch(ExpressionBinder::isNullLiteral);
    if (!overload.isImplemented() && !allNull) {
      UnsupportedTypes.reject(type + " over " + combined + ": " + renderCall(type, children));
    }
    LogicalType target =
        combinedType != null && combinedType.id() == combined
            ? combinedType
            : LogicalType.of(combined);
    List<BoundExpression> casted = new ArrayList<>();
    boolean nullable = false;
    for (BoundExpression child : children) {
      BoundExpression cast = child.type().equals(target) ? child : forceCast(child, target);
      casted.add(cast);
      nullable |= cast.nullable();
    }
    ScalarFunctionExpression comparison =
        new ScalarFunctionExpression(
            type, overload, casted, LogicalType.BOOL, nullable, null, span);
    return stringCaseComparison(emptinessTest(comparison));
  }

  /**
   * The most alternatives of a {@code CASE} that {@link #stringCaseComparison} distributes over.
   */
  private static final int MAX_DISTRIBUTED_ALTERNATIVES = 8;

  /**
   * A comparison of a {@code STRING} {@code CASE} (a bound {@code COALESCE}, {@code IFNULL} or
   * {@code NULLIF} too) with a literal or a parameter, as the {@code CASE} of the comparisons of
   * its results, under the comparison's name and rendering: {@code coalesce(a, b) <> 'x'} as {@code
   * CASE WHEN a IS NOT NULL THEN a <> 'x' ELSE b <> 'x' END}; any other expression unchanged. A
   * comparison never fails and is null exactly when an operand is, and each row compares only the
   * result its branch chose, so the value, its nulls and the errors of the conditions and results
   * are the same, while no string result is built per row and the expression keeps a fixed-width
   * result that generated stages evaluate. Beyond native, which evaluates the string {@code CASE}.
   */
  private static BoundExpression stringCaseComparison(BoundExpression bound) {
    if (!(bound instanceof ScalarFunctionExpression comparison)
        || comparison.children().size() != 2) {
      return bound;
    }
    int side =
        distributable(comparison.children().get(0), comparison.children().get(1))
            ? 0
            : distributable(comparison.children().get(1), comparison.children().get(0)) ? 1 : -1;
    if (side < 0) {
      return bound;
    }
    CaseExpression value = (CaseExpression) comparison.children().get(side);
    BoundExpression other = comparison.children().get(1 - side);
    List<CaseExpression.Alternative> alternatives = new ArrayList<>();
    for (CaseExpression.Alternative alternative : value.alternatives()) {
      alternatives.add(
          new CaseExpression.Alternative(
              alternative.when(), compareResult(comparison, side, alternative.then(), other)));
    }
    return new CaseExpression(
        comparison.uniqueName(),
        alternatives,
        compareResult(comparison, side, value.elseExpression(), other),
        LogicalType.BOOL,
        comparison.render(),
        comparison.span());
  }

  /**
   * Whether a comparison distributes over {@code value}: a {@code STRING} {@code CASE} of few
   * alternatives whose results are {@code STRING}, compared with a literal or a parameter, which
   * each alternative may repeat.
   */
  private static boolean distributable(BoundExpression value, BoundExpression other) {
    if (!(value instanceof CaseExpression string)
        || string.type().id() != LogicalTypeId.STRING
        || string.alternatives().size() > MAX_DISTRIBUTED_ALTERNATIVES
        || !(other instanceof LiteralExpression || other instanceof ParameterExpression)) {
      return false;
    }
    for (CaseExpression.Alternative alternative : string.alternatives()) {
      if (alternative.then().type().id() != LogicalTypeId.STRING) {
        return false;
      }
    }
    return string.elseExpression().type().id() == LogicalTypeId.STRING;
  }

  /**
   * {@code comparison} over {@code result} in place of its {@code CASE} operand at {@code side}.
   */
  private static ScalarFunctionExpression compareResult(
      ScalarFunctionExpression comparison,
      int side,
      BoundExpression result,
      BoundExpression other) {
    return new ScalarFunctionExpression(
        comparison.expressionType(),
        comparison.overload(),
        side == 0 ? List.of(result, other) : List.of(other, result),
        LogicalType.BOOL,
        result.nullable() || other.nullable(),
        null,
        comparison.span());
  }

  /**
   * {@code size(s) = 0}, {@code size(s) <> 0} and {@code size(s) > 0} over a string {@code s}, in
   * either operand order, as {@code s = ''}, {@code s <> ''} and {@code s <> ''} under the
   * comparison's name and rendering; any other comparison unchanged. A string has no characters
   * exactly when it has no bytes, and both forms are null exactly when {@code s} is, so the result
   * is the same while the string comparison is one a scan answers per dictionary value. The empty
   * literal takes the replaced zero literal's unique name, so no expression ID is consumed.
   */
  private BoundExpression emptinessTest(ScalarFunctionExpression comparison) {
    ExpressionType type = comparison.expressionType();
    BoundExpression left = comparison.children().get(0);
    BoundExpression right = comparison.children().get(1);
    ExpressionType rewritten;
    BoundExpression size;
    BoundExpression zero;
    if (isStringSize(left) && isZero(right)) {
      size = left;
      zero = right;
      rewritten =
          type == ExpressionType.EQUALS
              ? ExpressionType.EQUALS
              : type == ExpressionType.NOT_EQUALS || type == ExpressionType.GREATER_THAN
                  ? ExpressionType.NOT_EQUALS
                  : null;
    } else if (isZero(left) && isStringSize(right)) {
      size = right;
      zero = left;
      rewritten =
          type == ExpressionType.EQUALS
              ? ExpressionType.EQUALS
              : type == ExpressionType.NOT_EQUALS || type == ExpressionType.LESS_THAN
                  ? ExpressionType.NOT_EQUALS
                  : null;
    } else {
      return comparison;
    }
    if (rewritten == null) {
      return comparison;
    }
    LiteralExpression empty =
        new LiteralExpression(
            zero.uniqueName(),
            new BoundValue.StringValue(state.constants.encode("")),
            LogicalType.STRING,
            null,
            zero.span());
    BoundExpression string = size.children().getFirst();
    if (!(bindComparison(rewritten, List.of(string, empty), comparison.span())
        instanceof ScalarFunctionExpression test)) {
      return comparison;
    }
    return new ScalarFunctionExpression(
        test.expressionType(),
        test.overload(),
        test.children(),
        test.type(),
        test.nullable(),
        null,
        test.span(),
        comparison.uniqueName(),
        comparison.render());
  }

  private static boolean isStringSize(BoundExpression expression) {
    return expression instanceof ScalarFunctionExpression function
        && function.overload().scalarImplementation() == ScalarImplementation.STRING_SIZE
        && function.children().size() == 1
        && function.children().getFirst().type().id() == LogicalTypeId.STRING;
  }

  private static boolean isZero(BoundExpression expression) {
    return expression instanceof LiteralExpression literal
        && literal.value() instanceof BoundValue.IntegerValue integer
        && integer.value() == 0;
  }

  /**
   * A comparison of two exact numeric operands whose native common type is {@code DOUBLE}, which
   * Ladybug4j compares exactly instead (beyond native): an {@code INT128} or {@code UINT128} with
   * the other, either with a signed integer of at most 64 bits, or a decimal with a decimal, an
   * integer or a 128-bit operand whose digits exceed precision 38. An integer of at most 64 bits is
   * cast to {@code INT128} and a decimal of precision at most 18 to {@code DECIMAL(38, s)}, both
   * exact, and the exact comparison overload compares the scaled integers without rounding. Each
   * operand consumes the expression ID native's {@code DOUBLE} cast takes, so later unique names do
   * not change; the column name shows the exact casts.
   */
  private BoundExpression bindExactComparison(
      ExpressionType type, List<BoundExpression> children, SourceSpan span) {
    List<BoundExpression> casted = new ArrayList<>(2);
    boolean nullable = false;
    for (BoundExpression child : children) {
      LogicalType target = exactComparisonType(child.type());
      // Native's forceCast to DOUBLE creates a type-name literal, which takes an ID.
      state.uniqueName(LogicalType.of(LogicalTypeId.DOUBLE).toString());
      BoundExpression cast = castTo(child, target, child.span());
      casted.add(cast);
      nullable |= cast.nullable();
    }
    FunctionOverload overload =
        state
            .registry
            .exactComparison(type.name(), casted.get(0).type().id(), casted.get(1).type().id())
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "no exact comparison over "
                            + casted.get(0).type()
                            + " and "
                            + casted.get(1).type()));
    return new ScalarFunctionExpression(
        type, overload, casted, LogicalType.BOOL, nullable, null, span);
  }

  /**
   * The type an operand of an exact comparison is compared as: {@code INT128} for an integer of at
   * most 64 bits or {@code SERIAL}, {@code DECIMAL(38, s)} for a decimal of precision at most 18,
   * and its own type for {@code INT128}, {@code UINT128} and a wider decimal.
   */
  private static LogicalType exactComparisonType(LogicalType type) {
    if (type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo decimal) {
      return type.physicalType() == PhysicalTypeId.INT128
          ? type
          : LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, decimal.scale());
    }
    LogicalTypeId id = type.id();
    return id == LogicalTypeId.INT128 || id == LogicalTypeId.UINT128
        ? type
        : LogicalType.of(LogicalTypeId.INT128);
  }

  /**
   * Whether {@code type} is an integer of any width, {@code SERIAL}, {@code INT128}, {@code
   * UINT128} or a decimal.
   */
  private static boolean isExactNumeric(LogicalType type) {
    return isPlainInteger(type) || type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo;
  }

  /**
   * {@code bindComparisonExpression} over a list, array, struct, map, or union operand: the
   * complete types combine by {@code tryCombineDataType}, and a side whose type differs from the
   * combined type under native type equality is cast to it. Native type equality ignores struct
   * field names, so two structs or unions whose types differ only in their own field or member
   * names bind uncast and compare unequal; names that differ below the top level, which native
   * compares value by value, are unsupported. A combined type whose descendants queries do not
   * take, or an ordering over leaves without native ordered comparison, is unsupported.
   */
  private BoundExpression bindNestedComparison(
      ExpressionType type, List<BoundExpression> children, SourceSpan span) {
    LogicalType combined;
    try {
      combined = ListFunctionBinder.tryCombineDataType(children);
    } catch (FunctionValueException e) {
      throw new BinderException(e.nativeMessage(), span);
    }
    if (combined == null) {
      throw new BinderException(
          BINDER
              + "Type Mismatch: Cannot compare types "
              + children.get(0).type()
              + " and "
              + children.get(1).type(),
          span);
    }
    FunctionOverload overload =
        state
            .registry
            .lookup(type.name())
            .orElseThrow()
            .matchScalar(List.of(combined.id(), combined.id()));
    KeyShape shape = TypeAdmission.isQueryAdmitted(combined) ? KeyShape.ofOrNull(combined) : null;
    boolean ordered = type != ExpressionType.EQUALS && type != ExpressionType.NOT_EQUALS;
    if (!overload.isImplemented() || shape == null || (ordered && !shape.orderable())) {
      UnsupportedTypes.reject(type + " over " + combined + ": " + renderCall(type, children));
    }
    List<BoundExpression> casted = new ArrayList<>();
    boolean nullable = false;
    for (BoundExpression child : children) {
      BoundExpression cast;
      if (CastRules.nativeTypeEquals(child.type(), combined) && !isNullLiteral(child)) {
        cast = child;
      } else if (canCastStatically(child)
          || ListFunctionBinder.allowsTypeChange(child)
          || !containsStructural(combined)) {
        cast = implicitCast(child, combined);
      } else {
        // Native force-casts a comparison operand; a struct, map, or union cast is a runtime cast.
        cast = forceCast(child, combined);
      }
      casted.add(cast);
      nullable |= cast.nullable();
    }
    LogicalType left = casted.get(0).type();
    LogicalType right = casted.get(1).type();
    if (!left.equals(right) && !namesDifferAtTopOnly(left, right)) {
      UnsupportedTypes.reject(
          type
              + " of values whose field names differ below the top level: "
              + renderCall(type, children));
    }
    return new ScalarFunctionExpression(
        type, overload, casted, LogicalType.BOOL, nullable, null, span);
  }

  /**
   * Whether two struct or union types differ only in their own field or member names, with equal
   * child types including every nested name.
   */
  private static boolean namesDifferAtTopOnly(LogicalType left, LogicalType right) {
    if (left.id() != right.id()
        || (left.id() != LogicalTypeId.STRUCT && left.id() != LogicalTypeId.UNION)) {
      return false;
    }
    List<LogicalType.StructField> leftFields = CastRules.fields(left);
    List<LogicalType.StructField> rightFields = CastRules.fields(right);
    if (leftFields.size() != rightFields.size()) {
      return false;
    }
    for (int i = 0; i < leftFields.size(); i++) {
      if (!leftFields.get(i).type().equals(rightFields.get(i).type())) {
        return false;
      }
    }
    return true;
  }

  /** Whether {@code type} is or contains a struct, map, or union. */
  private static boolean containsStructural(LogicalType type) {
    LogicalTypeId id = type.id();
    if (id == LogicalTypeId.STRUCT || id == LogicalTypeId.MAP || id == LogicalTypeId.UNION) {
      return true;
    }
    return (id == LogicalTypeId.LIST || id == LogicalTypeId.ARRAY)
        && containsStructural(CastRules.elementType(type));
  }

  /** Whether {@code type} is a list, array, struct, map, or union. */
  private static boolean isNested(LogicalType type) {
    LogicalTypeId id = type.id();
    return id == LogicalTypeId.LIST
        || id == LogicalTypeId.ARRAY
        || id == LogicalTypeId.STRUCT
        || id == LogicalTypeId.MAP
        || id == LogicalTypeId.UNION;
  }

  /**
   * The operand whose nullness a null test of {@code value} reads: for a recursive relationship its
   * {@code _LENGTH}, and for a named path its first recursive relationship's {@code _LENGTH}, else
   * its first relationship's internal ID, else its first node's; for the node or relationship of a
   * recursive pattern's predicate its internal ID, the only field its step always carries; {@code
   * value} itself otherwise, so the value's checks apply as natively. The elements of a path are
   * null exactly together (an unmatched optional leg), so the test keeps its result without
   * reading, and so tracking, the whole value.
   */
  private BoundExpression nullnessOf(BoundExpression value) {
    if (value instanceof RelExpression rel && rel.recursive().isPresent()) {
      return rel.recursive().get().length();
    }
    if (value instanceof RelExpression rel
        && state.recursiveStepVariables.contains(rel.uniqueName())) {
      return internalId(rel);
    }
    if (value instanceof NodeExpression node
        && state.recursiveStepVariables.contains(node.uniqueName())) {
      return node.internalId();
    }
    if (!(value instanceof PathExpression path)) {
      return value;
    }
    for (BoundExpression element : path.elements()) {
      if (element instanceof RelExpression rel && rel.recursive().isPresent()) {
        return rel.recursive().get().length();
      }
    }
    for (BoundExpression element : path.elements()) {
      if (element instanceof RelExpression rel) {
        return internalId(rel);
      }
    }
    for (BoundExpression element : path.elements()) {
      if (element instanceof NodeExpression node) {
        return node.internalId();
      }
    }
    return value;
  }

  /**
   * A null test of {@code value} as written: when {@link #nullnessOf} reads another operand, the
   * test still renders over {@code value}, as native names it ({@code IS_NULL(path)}), so two tests
   * over a path and its relationship keep distinct column names.
   */
  private BoundExpression bindPatternNullTest(
      ExpressionType type, BoundExpression value, ParsedExpression parsed) {
    BoundExpression operand = nullnessOf(value);
    BoundExpression test = bindNullTest(type, operand, parsed.span());
    if (operand == value || !(test instanceof ScalarFunctionExpression function)) {
      return test;
    }
    return new ScalarFunctionExpression(
        function.expressionType(),
        function.overload(),
        function.children(),
        function.type(),
        function.nullable(),
        function.alias(),
        function.span(),
        null,
        type.name() + "(" + value.render() + ")");
  }

  /**
   * Native {@code bindNullOperatorExpression}: {@code IS_NULL} or {@code IS_NOT_NULL} over the
   * operand, an untyped null retyped to {@code BOOL}; never null itself.
   */
  private BoundExpression bindNullTest(
      ExpressionType type, BoundExpression child, SourceSpan span) {
    BoundExpression input =
        child.type().id() == LogicalTypeId.ANY ? implicitCast(child, LogicalType.BOOL) : child;
    requireBenchmarkType(input, type.name());
    return new ScalarFunctionExpression(
        type, operatorOverload(type.name()), List.of(input), LogicalType.BOOL, false, null, span);
  }

  /** Whether {@code descriptor} is a plugin function, evaluated by its definitions. */
  private static boolean isPlugin(FunctionDescriptor descriptor) {
    FunctionImplementation implementation = descriptor.overloads().getFirst().implementation();
    return implementation instanceof ScalarDefinition
        || implementation instanceof AggregateDefinition;
  }

  /** Native {@code bindFunctionExpression}: catalog entry kind first, then the family binder. */
  private BoundExpression bindFunction(ParsedFunctionExpression parsed) {
    String name = upper(parsed.functionName());
    if (name.equals("CAST")) {
      return bindCast(parsed);
    }
    if (TemporalFunctionBinder.handles(name)) {
      return new TemporalFunctionBinder(this, state).bind(name, parsed, bindChildren(parsed));
    }
    switch (name) {
      case "COALESCE", "IFNULL" -> {
        return bindCoalesce(name, bindChildren(parsed), parsed.span());
      }
      case "NULLIF" -> {
        return bindNullIf(bindChildren(parsed), parsed.span());
      }
      default -> {}
    }
    Optional<String> kind = state.registry.nativeEntryKind(name);
    if (kind.isEmpty()) {
      // A plugin function has no native entry; the registry refuses one named like a native one.
      Optional<FunctionDescriptor> plugin =
          state.registry.lookup(name).filter(ExpressionBinder::isPlugin);
      if (plugin.isPresent()) {
        return plugin.get().kind() == FunctionKind.AGGREGATE
            ? bindAggregateFunction(parsed, name)
            : bindScalarFunction(parsed, name);
      }
      if (state.catalog.macros().entryByName(name) != null) {
        bindChildren(parsed);
        UnsupportedBuiltin.reject("macro " + name);
      }
      throw new BinderException(CATALOG + "function " + name + " does not exist.", parsed.span());
    }
    return switch (kind.get()) {
      case "SCALAR_FUNCTION_ENTRY" -> bindScalarFunction(parsed, name);
      case "AGGREGATE_FUNCTION_ENTRY" -> bindAggregateFunction(parsed, name);
      case "REWRITE_FUNCTION_ENTRY" -> {
        Optional<RewriteFunctionSet> set = state.registry.rewrite(name);
        if (set.isPresent()) {
          yield bindRewriteFunction(parsed, set.get());
        }
        bindChildren(parsed);
        throw UnsupportedBuiltin.reject(name);
      }
      default ->
          throw new BinderException(
              BINDER
                  + name
                  + " is a "
                  + kind.get()
                  + ". Scalar function, aggregate function or macro was expected. ",
              parsed.span());
    };
  }

  /**
   * Native {@code bindRewriteFunctionExpression}: bind the children, match the overload set, then
   * run the rewrite. A rewrite function has no return type and no kernel, so the rewrite produces
   * an existing bound expression rather than a function expression.
   */
  private BoundExpression bindRewriteFunction(
      ParsedFunctionExpression parsed, RewriteFunctionSet set) {
    List<BoundExpression> children = bindChildren(parsed);
    try {
      // The match only validates the arguments; native passes the original children to the rewrite.
      set.match(types(children));
    } catch (FunctionMismatchException e) {
      throw new BinderException(BINDER + e.getMessage(), parsed.span());
    }
    return switch (set.name()) {
      case "ID" -> bindIdRewrite(children.get(0), parsed);
      case "LABEL", "LABELS" -> bindLabelRewrite(children.get(0), parsed);
      case "LENGTH" -> bindLengthRewrite(children, parsed);
      case "COST" -> bindCostRewrite(children.get(0), parsed);
      case "ROWID" -> bindRowIdRewrite(children.get(0), parsed);
      // A registered set without a binder is a programming error, so fail deterministically.
      default -> throw new IllegalStateException("no rewrite binder for " + set.name());
    };
  }

  /**
   * Native {@code CostFunction::rewriteFunc}: a weighted shortest path's cost is its virtual {@code
   * _COST} property; any other recursive relationship gets native's message. A named path argument
   * reaches an unchecked cast natively and is unsupported.
   */
  private BoundExpression bindCostRewrite(BoundExpression child, ParsedFunctionExpression parsed) {
    if (child instanceof RelExpression rel && rel.isRecursive()) {
      if (rel.recursive().orElseThrow().cost().isPresent()) {
        return rel.recursive().orElseThrow().cost().get();
      }
      throw new BinderException(
          BINDER + "Cost function is not defined for " + child.render(), parsed.span());
    }
    throw UnsupportedBuiltin.reject("COST over a named path: " + parsed.rawName());
  }

  /**
   * Native {@code LengthFunction::rewriteFunc}: a recursive relationship gives its INT64 length; a
   * path gives the literal count of its fixed relationships, plus each recursive relationship's
   * length through a left-deep chain of {@code +} in pattern order. {@code bind} then simplifies
   * {@code +(0, len)} to {@code len} under the alias {@code +(0,len)}, as native does.
   */
  private BoundExpression bindLengthRewrite(
      List<BoundExpression> children, ParsedFunctionExpression parsed) {
    BoundExpression child = children.get(0);
    if (child instanceof PathExpression path) {
      int fixedRels = 0;
      List<RelExpression> recursives = new ArrayList<>();
      for (BoundExpression element : path.elements()) {
        if (element instanceof RelExpression rel) {
          if (rel.recursive().isPresent()) {
            recursives.add(rel);
          } else {
            fixedRels++;
          }
        }
      }
      BoundExpression result =
          literal(BoundValue.IntegerValue.int64(fixedRels), LogicalType.INT64, parsed.span());
      if (recursives.isEmpty() && path.nullable()) {
        return nullWhenUnmatched(path, result, parsed.span());
      }
      FunctionDescriptor add = state.registry.lookup("+").orElseThrow();
      for (RelExpression recursive : recursives) {
        List<BoundExpression> operands =
            List.of(result, recursive.recursive().orElseThrow().length());
        FunctionOverload overload = matchScalar(add, operands, parsed.span());
        result =
            new ScalarFunctionExpression(
                ExpressionType.FUNCTION,
                overload,
                operands,
                LogicalType.of(overload.returnType()),
                nullable(overload, operands),
                null,
                parsed.span());
      }
      return result;
    }
    if (child instanceof RelExpression rel && rel.recursive().isPresent()) {
      return rel.recursive().orElseThrow().length();
    }
    throw new BinderException(
        BINDER
            + "LENGTH() expects a path or recursive relationship as input. Use LENGTH(path) where"
            + " path is a MATCH path variable, e.g. MATCH p = (a)-[]->(b) RETURN LENGTH(p).",
        parsed.span());
  }

  /**
   * The length of a fixed-length path of an optional leg: null when the leg does not match, which
   * its first relationship's null internal ID shows. Native returns the pattern's length instead.
   */
  private BoundExpression nullWhenUnmatched(
      PathExpression path, BoundExpression length, SourceSpan span) {
    for (BoundExpression element : path.elements()) {
      if (element instanceof RelExpression rel && rel.nullable()) {
        BoundExpression nullLength =
            implicitCast(
                new LiteralExpression(
                    state.uniqueName("NULL"),
                    new BoundValue.NullValue(),
                    LogicalType.ANY,
                    null,
                    span),
                LogicalType.INT64);
        return new CaseExpression(
            state.uniqueName("LENGTH"),
            List.of(
                new CaseExpression.Alternative(
                    bindNullTest(ExpressionType.IS_NULL, internalId(rel), span), nullLength)),
            length,
            LogicalType.INT64,
            null,
            span);
      }
    }
    return length;
  }

  /**
   * Native {@code src/function/pattern/id_function.cpp}: a node or relationship pattern becomes its
   * internal ID; anything else binds as {@code STRUCT_EXTRACT(value, "_ID")}.
   */
  private BoundExpression bindIdRewrite(BoundExpression child, ParsedFunctionExpression parsed) {
    if (isPattern(child) && !state.bindOrderByAfterAggregate) {
      return internalId(child);
    }
    return bindStructExtract(
        child, PropertyExpression.INTERNAL_ID, parsed.rawName(), parsed.span());
  }

  /**
   * Native {@code LabelFunction::rewriteFunc} ({@code LABELS} is its alias): a null literal stays
   * null; a node or relationship pattern gives its {@code _LABEL} expression, built from the tables
   * it bound when created, before label pruning, as native's is (a literal for one table, else
   * {@code LABEL(_ID, [labels by table ID])}); any other node, relationship or struct value binds
   * as {@code STRUCT_EXTRACT(value, '_LABEL')}.
   */
  private BoundExpression bindLabelRewrite(BoundExpression child, ParsedFunctionExpression parsed) {
    if (child instanceof LiteralExpression literal
        && literal.value() instanceof BoundValue.NullValue) {
      return child;
    }
    if (!state.bindOrderByAfterAggregate) {
      if (child instanceof NodeExpression node) {
        return node.label();
      }
      if (child instanceof RelExpression rel && !rel.isRecursive()) {
        return rel.label();
      }
    }
    return bindStructExtract(child, "_LABEL", parsed.rawName(), parsed.span());
  }

  /** {@code STRUCT_EXTRACT(value, field)} over a node or relationship value. */
  BoundExpression graphValueField(BoundExpression value, String field, SourceSpan span) {
    return bindStructExtract(value, field, field, span);
  }

  /**
   * Native {@code bindStructPropertyExpression}: a field read from a value that is not a bound
   * pattern binds as {@code STRUCT_EXTRACT(value, '<field>')}, whose key literal takes an
   * expression ID. A node or relationship value that is not a pattern variable, such as a lambda
   * variable over a graph list, reads its fields case-insensitively, base fields included (change
   * 114). So does a pattern node or relationship that an aggregating or {@code DISTINCT} projection
   * keeps, read in that projection's {@code ORDER BY}: the key reads the projected value, as
   * native's does. Other field reads from pattern values outside a property and from an untyped
   * {@code NULL} are unsupported.
   */
  private BoundExpression bindStructExtract(
      BoundExpression child, String field, String rawName, SourceSpan span) {
    LogicalTypeId parent = child.type().id();
    if (parent != LogicalTypeId.STRUCT
        && !((parent == LogicalTypeId.NODE || parent == LogicalTypeId.REL)
            && (!isPattern(child) || state.bindOrderByAfterAggregate))) {
      throw UnsupportedBuiltin.reject("STRUCT_EXTRACT over " + child.type() + ": " + rawName);
    }
    BoundExpression key =
        literal(
            new BoundValue.StringValue(state.constants.encode(field)), LogicalType.STRING, span);
    List<BoundExpression> children = List.of(child, key);
    FunctionOverload overload =
        matchScalar(state.registry.lookup("STRUCT_EXTRACT").orElseThrow(), children, span);
    return bindNestedFunction(overload, children, null, rawName, span);
  }

  /**
   * A struct, map or union function after matching: the native bind rule gives the complete
   * parameter and result types, every argument is cast to its parameter, and every operand and the
   * result must be query-admitted.
   */
  private BoundExpression bindNestedFunction(
      FunctionOverload overload,
      List<BoundExpression> children,
      ParsedFunctionExpression parsed,
      String rawName,
      SourceSpan span) {
    NestedFunctionBinder.Binding binding;
    try {
      binding = NestedFunctionBinder.bind(overload, children, parsed, rawName, span);
    } catch (FunctionValueException e) {
      throw new BinderException(e.nativeMessage(), span);
    }
    List<BoundExpression> casted = new ArrayList<>();
    for (int i = 0; i < children.size(); i++) {
      BoundExpression child = children.get(i);
      BoundExpression cast = implicitCast(child, binding.parameters().get(i));
      if (child.alias() != null && cast != child) {
        cast = cast.withAlias(child.alias());
      }
      LogicalType childType = cast.type();
      // A node or relationship value is admitted only as a top-level value or as the operand of a
      // field read; as a whole argument of another function it is a graph value inside another
      // value, as is a graph list.
      boolean fieldRead =
          i == 0 && overload.scalarImplementation() == ScalarImplementation.STRUCT_EXTRACT;
      boolean graph =
          childType.id() == LogicalTypeId.NODE
              || childType.id() == LogicalTypeId.REL
              || childType.id() == LogicalTypeId.RECURSIVE_REL;
      if (graph && !fieldRead
          || TypeAdmission.isGraphList(childType)
          || (childType.id() != LogicalTypeId.ANY && !TypeAdmission.isQueryAdmitted(childType))) {
        UnsupportedTypes.reject(overload.name() + " over " + childType + ": " + rawName);
      }
      casted.add(cast);
    }
    if (!TypeAdmission.isQueryAdmitted(binding.result())) {
      UnsupportedTypes.reject(overload.name() + " returning " + binding.result() + ": " + rawName);
    }
    return new ScalarFunctionExpression(
        ExpressionType.FUNCTION,
        overload,
        casted,
        binding.result(),
        nestedNullable(overload, casted),
        null,
        span);
  }

  /**
   * Struct, map and union function nullability: construction is never null, extraction may read a
   * null field or an inactive member, and every other function is null exactly when an argument is.
   */
  private static boolean nestedNullable(FunctionOverload overload, List<BoundExpression> children) {
    return switch (overload.nullRule()) {
      case NEVER_NULL -> false;
      case PROPAGATE ->
          overload.scalarImplementation() == ScalarImplementation.STRUCT_EXTRACT
              || overload.scalarImplementation() == ScalarImplementation.UNION_EXTRACT
              || children.stream().anyMatch(BoundExpression::nullable);
      case THREE_VALUED_AND, THREE_VALUED_OR, NEVER_NULL_INPUT_SENSITIVE, IGNORE_NULLS ->
          throw new IllegalStateException(
              "no nested function has null rule " + overload.nullRule());
    };
  }

  /**
   * Binds a call's arguments in order. A named argument ({@code name := expr}) keeps its name as
   * the bound child's alias, as native's transformer sets it, so it renders by that name.
   */
  private List<BoundExpression> bindChildren(ParsedFunctionExpression parsed) {
    List<BoundExpression> children = new ArrayList<>();
    for (int i = 0; i < parsed.children().size(); i++) {
      BoundExpression bound = bind(parsed.children().get(i));
      String alias = parsed.childAlias(i);
      children.add(alias == null ? bound : bound.withAlias(alias));
    }
    return children;
  }

  /**
   * Native {@code bindScalarFunctionExpression}: cost matching, then implicit casts to the
   * overload.
   */
  private BoundExpression bindScalarFunction(ParsedFunctionExpression parsed, String name) {
    List<BoundExpression> children = bindChildren(parsed);
    Optional<FunctionDescriptor> descriptor = state.registry.lookup(name);
    if (descriptor.isEmpty()) {
      UnsupportedBuiltin.reject(name);
    }
    if (name.equals("CONCAT_WS")) {
      requireConcatWsArguments(children, parsed.span());
    }
    FunctionOverload overload =
        instantOverload(name, children)
            .orElseGet(() -> matchScalar(descriptor.get(), children, parsed.span()));
    if (children.size() == 2 && children.get(1) instanceof LambdaExpression lambda) {
      if (!overload.scalarImplementation().isListLambda()) {
        throw new BinderException(BINDER + name + " does not support lambda input.", parsed.span());
      }
      children.set(1, bindLambda(children.get(0), lambda));
    }
    for (BoundExpression child : children) {
      if (child instanceof LambdaExpression unbound && !unbound.isBound()) {
        throw new BinderException(BINDER + name + " does not support lambda input.", parsed.span());
      }
    }
    if (name.equals("PROPERTIES") && children.size() == 1) {
      return bindPropertiesPack(children.getFirst(), parsed);
    }
    if (name.equals("TIMESTAMP")) {
      return bindTimestampFunction(overload, children, parsed);
    }
    if (name.equals("TO_INTERVAL") || name.equals("INTERVAL") || name.equals("DURATION")) {
      return bindIntervalFunction(overload, children, parsed);
    }
    if (name.equals("+")
        && overload.parameterTypes().equals(List.of(LogicalTypeId.STRING, LogicalTypeId.STRING))) {
      return bindStringConcatenation(children, parsed.span());
    }
    if (name.equals("+")
        && overload.parameterTypes().equals(List.of(LogicalTypeId.LIST, LogicalTypeId.LIST))) {
      // Native binds list + list with LIST_CONCAT's bind rule and kernel under the name +.
      FunctionOverload listConcat =
          state.registry.lookup("LIST_CONCAT").orElseThrow().overloads().getFirst();
      ScalarFunctionExpression call =
          (ScalarFunctionExpression) bindListFunction(parsed, listConcat, children);
      return new ScalarFunctionExpression(
          call.expressionType(),
          call.overload(),
          call.children(),
          call.type(),
          call.nullable(),
          null,
          call.span(),
          "+("
              + String.join(",", call.children().stream().map(BoundExpression::uniqueName).toList())
              + ")",
          "+(" + BoundExpression.renderAll(call.children()) + ")");
    }
    if (!overload.isImplemented()) {
      if (ARITHMETIC.contains(name)) {
        rejectArithmetic(overload, children, parsed);
      }
      if (FunctionRegistry.isNumericCastFunction(name)) {
        UnsupportedCasts.reject(name + " over " + types(children));
      }
      UnsupportedTypes.reject(name + " over " + types(children));
    }
    if (isPathFunction(overload.scalarImplementation())) {
      return bindPathFunction(parsed, overload, children);
    }
    if (overload.scalarImplementation().isList()) {
      return bindListFunction(parsed, overload, children);
    }
    if (overload.scalarImplementation().isNested()) {
      return bindNestedFunction(overload, children, parsed, parsed.rawName(), parsed.span());
    }
    if (overload.scalarImplementation().isRegex() && !RegexSupport.AVAILABLE) {
      throw new UnsupportedFeatureException(
          FunctionContracts.REGEX_FUNCTIONS,
          parsed.rawName() + " needs the regex module, which this launch does not include");
    }
    if (overload.scalarImplementation().isRegex()
        || overload.scalarImplementation() == ScalarImplementation.CONCAT
        || overload.scalarImplementation() == ScalarImplementation.CONCAT_WS
        || overload.scalarImplementation() == ScalarImplementation.STRING_SPLIT) {
      return bindTextFunction(overload, children, parsed);
    }
    List<LogicalType> parameterTypes = new ArrayList<>();
    LogicalType resultType;
    if (overload.returnType() == LogicalTypeId.DECIMAL) {
      resultType = decimalArithmetic(overload, children, parameterTypes, parsed);
    } else {
      resultType = LogicalType.of(overload.returnType());
      for (LogicalTypeId parameter : overload.parameterTypes()) {
        parameterTypes.add(LogicalType.of(parameter));
      }
    }
    List<BoundExpression> casted = new ArrayList<>();
    for (int i = 0; i < children.size(); i++) {
      casted.add(implicitCast(children.get(i), parameterTypes.get(i)));
    }
    return zonedArithmetic(
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            overload,
            casted,
            resultType,
            nullable(overload, casted),
            null,
            parsed.span()));
  }

  /**
   * Native {@code +(STRING, STRING)}: the concatenation, through the {@code CONCAT} kernel under
   * native's name {@code +(a,b)}. Unlike native, which runs {@code CONCAT}'s null-skipping kernel
   * ({@code NULL + 'b'} is {@code 'b'}), a null operand gives null, as openCypher and native's own
   * list {@code +} do ({@code upstream-defects.md}): over nullable operands the call is guarded by
   * {@code CASE WHEN a IS NULL OR b IS NULL THEN NULL ELSE CONCAT(a, b) END}.
   */
  private BoundExpression bindStringConcatenation(List<BoundExpression> children, SourceSpan span) {
    List<BoundExpression> casted = new ArrayList<>();
    for (BoundExpression child : children) {
      casted.add(implicitCast(child, LogicalType.STRING));
    }
    String uniqueName =
        "+(" + String.join(",", casted.stream().map(BoundExpression::uniqueName).toList()) + ")";
    String rendering = "+(" + BoundExpression.renderAll(casted) + ")";
    FunctionOverload concat = state.registry.lookup("CONCAT").orElseThrow().overloads().getFirst();
    ScalarFunctionExpression call =
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            concat,
            casted,
            LogicalType.STRING,
            false,
            null,
            span,
            uniqueName,
            rendering);
    if (!casted.get(0).nullable() && !casted.get(1).nullable()) {
      return call;
    }
    BoundExpression anyNull =
        bindBoolean(
            ExpressionType.OR,
            List.of(
                bindNullTest(ExpressionType.IS_NULL, casted.get(0), span),
                bindNullTest(ExpressionType.IS_NULL, casted.get(1), span)),
            span);
    BoundExpression nullValue =
        implicitCast(
            new LiteralExpression(
                state.uniqueName("NULL"), new BoundValue.NullValue(), LogicalType.ANY, null, span),
            LogicalType.STRING);
    return new CaseExpression(
        state.uniqueName(rendering),
        List.of(new CaseExpression.Alternative(anyNull, nullValue)),
        call,
        LogicalType.STRING,
        rendering,
        span);
  }

  /**
   * Native's regex functions and the variable-arity and list-output string functions. {@code
   * REGEXP_REPLACE}'s option is checked as native {@code getExecFunc} does, before the arguments
   * are cast. Every argument of {@code CONCAT} and {@code CONCAT_WS} is cast to {@code STRING}; the
   * list functions return {@code LIST(STRING)}; {@code CONCAT_WS} is null exactly when its
   * separator is.
   */
  private BoundExpression bindTextFunction(
      FunctionOverload overload, List<BoundExpression> children, ParsedFunctionExpression parsed) {
    ScalarImplementation implementation = overload.scalarImplementation();
    if (implementation == ScalarImplementation.REGEXP_REPLACE && children.size() == 4) {
      requireGlobalOption(children.get(3));
    }
    List<BoundExpression> casted = new ArrayList<>();
    for (int i = 0; i < children.size(); i++) {
      LogicalTypeId parameter =
          implementation.isVarLength()
              ? overload.parameterTypes().getFirst()
              : overload.parameterTypes().get(i);
      casted.add(implicitCast(children.get(i), LogicalType.of(parameter)));
    }
    LogicalType result =
        overload.returnType() == LogicalTypeId.LIST
            ? LogicalType.list(LogicalType.STRING)
            : LogicalType.of(overload.returnType());
    boolean nullable =
        implementation == ScalarImplementation.CONCAT_WS
            ? casted.getFirst().nullable()
            : nullable(overload, casted);
    return new ScalarFunctionExpression(
        ExpressionType.FUNCTION, overload, casted, result, nullable, null, parsed.span());
  }

  /**
   * Native {@code concat_ws}'s bind function: at least two arguments, each {@code STRING} or an
   * untyped null, checked before any cast.
   */
  private static void requireConcatWsArguments(List<BoundExpression> children, SourceSpan span) {
    if (children.size() < 2) {
      throw new BinderException(
          BINDER + "concat_ws expects at least two parameters. Got: " + children.size() + ".",
          span);
    }
    for (BoundExpression child : children) {
      LogicalTypeId type = child.type().id();
      if (type != LogicalTypeId.STRING && type != LogicalTypeId.ANY) {
        throw new BinderException(
            BINDER + "concat_ws expects all string parameters. Got: " + child.type() + ".", span);
      }
    }
  }

  /** Native's checks of {@code REGEXP_REPLACE}'s option: a {@code STRING} literal {@code g}. */
  private static void requireGlobalOption(BoundExpression option) {
    if (!(option instanceof LiteralExpression literal)) {
      throw new BinderException(
          BINDER
              + option.render()
              + " has type "
              + option.expressionType()
              + " but LITERAL was expected.",
          option.span());
    }
    if (literal.type().id() != LogicalTypeId.STRING) {
      throw new BinderException(
          BINDER
              + option.render()
              + " has data type "
              + option.type()
              + " but STRING was expected.",
          option.span());
    }
    if (!(literal.value() instanceof BoundValue.StringValue value)
        || !java.util.Arrays.equals(value.value().copyBytes(), new byte[] {'g'})) {
      throw new BinderException(
          BINDER + "regex_replace can only support global replace option: g.", option.span());
    }
  }

  /**
   * Native's cast function {@code TIMESTAMP(STRING)}: a STRING constant folds at bind time through
   * native's parser, with a UTC offset applied (native ignores it for {@code TIMESTAMP}), into a
   * literal named by the call; a null constant folds to a null {@code TIMESTAMP}. Any other
   * argument is a run-time string cast.
   */
  private BoundExpression bindTimestampFunction(
      FunctionOverload overload, List<BoundExpression> children, ParsedFunctionExpression parsed) {
    BoundExpression argument = implicitCast(children.getFirst(), LogicalType.STRING);
    if (!(argument instanceof LiteralExpression literal)) {
      return castTo(argument, LogicalType.of(LogicalTypeId.TIMESTAMP), parsed.span())
          .withAlias("TIMESTAMP(" + argument.render() + ")");
    }
    BoundExpression call =
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            overload,
            List.of(argument),
            LogicalType.of(LogicalTypeId.TIMESTAMP),
            argument.nullable(),
            null,
            parsed.span());
    String alias = call.render();
    BoundValue value =
        literal.value() instanceof BoundValue.StringValue string
            ? parseTimestamp(LogicalTypeId.TIMESTAMP, string, parsed.span())
            : new BoundValue.NullValue();
    return literal(value, LogicalType.of(LogicalTypeId.TIMESTAMP), parsed.span()).withAlias(alias);
  }

  /**
   * Native's cast function {@code TO_INTERVAL(STRING)}, with the aliases {@code INTERVAL} and
   * {@code DURATION}: a STRING constant folds at bind time through native's parser into a literal
   * named by the call, and a null constant folds to a null {@code INTERVAL}. Any other argument is
   * a run-time string cast.
   */
  private BoundExpression bindIntervalFunction(
      FunctionOverload overload, List<BoundExpression> children, ParsedFunctionExpression parsed) {
    BoundExpression argument = implicitCast(children.getFirst(), LogicalType.STRING);
    if (!(argument instanceof LiteralExpression literal)) {
      return castTo(argument, LogicalType.of(LogicalTypeId.INTERVAL), parsed.span())
          .withAlias("TO_INTERVAL(" + argument.render() + ")");
    }
    LogicalType interval = LogicalType.of(LogicalTypeId.INTERVAL);
    BoundExpression call =
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            overload,
            List.of(argument),
            interval,
            argument.nullable(),
            null,
            parsed.span());
    String alias = call.render();
    BoundValue value =
        literal.value() instanceof BoundValue.StringValue string
            ? parseInterval(string, parsed.span())
            : new BoundValue.NullValue();
    return literal(value, interval, parsed.span()).withAlias(alias);
  }

  /**
   * Native {@code genericBinaryArithmeticFunc} and {@code genericUnaryArithmeticFunc} over the
   * decimal overloads, with divergences decided by the maintainer. An integer operand takes {@code
   * DECIMAL(d, 0)}, {@code d} its type's digit count, or a constant's own value's digit count
   * ({@link #integerDecimal}), where native gives it the other operand's decimal type; any other
   * non-decimal operand (an untyped null) still takes it. A product with an integer operand whose
   * precision passes 38 is capped at 38 (checked at run time) when native binds it. {@code +} and
   * {@code -} give {@code DECIMAL(min(cap, i + s + 1), s)} with {@code i = max(p1 - s1, p2 - s2)}
   * and {@code s = max(s1, s2)}: the added digit is an integer digit, where native adds it to the
   * scale, and {@code cap} is 18 when both operands have precision at most 18, so the result stays
   * {@code INT64}-backed and overflow at the cap is a checked error, else 38. {@code *} and {@code
   * %} keep native's result types. {@code /}, whose native overload is commented out, gives Spark's
   * quotient type: {@code DECIMAL(i + s, s)} for {@code i = p1 - s1 + s2} and {@code s = max(6, s1
   * + p2 + 1)}, or past precision 38 {@code DECIMAL(38, max(38 - i, min(s, 6)))}. {@code +}, {@code
   * -} and {@code NEGATE} cast their operands to the result type, {@code /} widens them to {@code
   * DECIMAL(38, s)}, {@code %} casts them to the result type when both have its integer digits and
   * widens them as {@code /} does otherwise, where native casts them to the result type and fails
   * for the operand with more integer digits, and {@code *} keeps them. A unary overload keeps the
   * operand's type ({@code NEGATE}, {@code ABS}), except decimal {@code FLOOR} and {@code CEIL},
   * which give scale 0. Fills {@code parameterTypes} and returns the result type.
   */
  private static LogicalType decimalArithmetic(
      FunctionOverload overload,
      List<BoundExpression> children,
      List<LogicalType> parameterTypes,
      ParsedFunctionExpression parsed) {
    LogicalType left = children.get(0).type();
    if (children.size() == 1) {
      parameterTypes.add(left);
      // Native DecimalFloor and DecimalCeil: the operand's precision at scale 0.
      boolean rounds =
          overload.scalarImplementation() == ScalarImplementation.DECIMAL_FLOOR
              || overload.scalarImplementation() == ScalarImplementation.DECIMAL_CEIL;
      return rounds && left.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo decimal
          ? LogicalType.decimal(decimal.precision(), 0)
          : left;
    }
    LogicalType right = children.get(1).type();
    boolean integerOperand = false;
    if (left.id() != LogicalTypeId.DECIMAL) {
      integerOperand = INTEGER_DIGITS.containsKey(left.id());
      left = integerDecimal(children.get(0), right);
    }
    if (right.id() != LogicalTypeId.DECIMAL) {
      integerOperand |= INTEGER_DIGITS.containsKey(right.id());
      right = integerDecimal(children.get(1), left);
    }
    LogicalType.DecimalTypeInfo l = (LogicalType.DecimalTypeInfo) left.extraTypeInfo();
    LogicalType.DecimalTypeInfo r = (LogicalType.DecimalTypeInfo) right.extraTypeInfo();
    int p1 = l.precision();
    int s1 = l.scale();
    int p2 = r.precision();
    int s2 = r.scale();
    int limit = LogicalType.MAX_DECIMAL_PRECISION;
    LogicalType result;
    if (overload.scalarImplementation() == ScalarImplementation.ADD
        || overload.scalarImplementation() == ScalarImplementation.SUBTRACT) {
      int cap =
          p1 <= INT64_DECIMAL_PRECISION && p2 <= INT64_DECIMAL_PRECISION
              ? INT64_DECIMAL_PRECISION
              : limit;
      int precision = Math.min(cap, Math.max(s1, s2) + Math.max(p1 - s1, p2 - s2) + 1);
      result = LogicalType.decimal(precision, Math.min(precision, Math.max(s1, s2)));
    } else if (overload.scalarImplementation() == ScalarImplementation.MULTIPLY) {
      // Native casts an integer operand to the decimal's type, so it binds when twice the
      // decimal's precision plus one fits; such a product is capped at 38 and checked at run time
      // instead of failing at binding.
      int decimalPrecision = children.get(0).type().id() == LogicalTypeId.DECIMAL ? p1 : p2;
      if (p1 + p2 + 1 > limit && integerOperand && 2 * decimalPrecision + 1 <= limit) {
        result = LogicalType.decimal(limit, s1 + s2);
      } else if (p1 + p2 + 1 > limit) {
        throw new BinderException(
            FunctionValueException.overflow(
                    "Resulting precision of decimal multiplication greater than 38")
                .nativeMessage(),
            parsed.span());
      } else {
        result = LogicalType.decimal(p1 + p2 + 1, s1 + s2);
      }
    } else if (overload.scalarImplementation() == ScalarImplementation.MODULO) {
      int scale = Math.max(s1, s2);
      int precision = Math.min(limit, Math.min(p1 - s1, p2 - s2) + scale);
      result = LogicalType.decimal(precision, Math.min(precision, scale));
      if (p1 - s1 != p2 - s2 || p1 - s1 + scale > limit) {
        // Native casts the operands to the result type, which fails for an operand with more
        // integer digits than the remainder; widened, they take the DECIMAL_MODULO kernels.
        parameterTypes.add(LogicalType.decimal(limit, s1));
        parameterTypes.add(LogicalType.decimal(limit, s2));
        return result;
      }
    } else if (overload.scalarImplementation() == ScalarImplementation.DIVIDE) {
      // Spark's quotient type with precision loss allowed (SQL Server's), over operands widened
      // to DECIMAL(38, s) so that one definition per result width divides them.
      int integerDigits = p1 - s1 + s2;
      int scale = Math.max(MINIMUM_QUOTIENT_SCALE, s1 + p2 + 1);
      result =
          integerDigits + scale <= limit
              ? LogicalType.decimal(integerDigits + scale, scale)
              : LogicalType.decimal(
                  limit, Math.max(limit - integerDigits, Math.min(scale, MINIMUM_QUOTIENT_SCALE)));
      parameterTypes.add(LogicalType.decimal(limit, s1));
      parameterTypes.add(LogicalType.decimal(limit, s2));
      return result;
    } else {
      throw new IllegalStateException(overload + " is not a decimal arithmetic overload");
    }
    boolean matchToOutput = overload.scalarImplementation() != ScalarImplementation.MULTIPLY;
    parameterTypes.add(matchToOutput ? result : left);
    parameterTypes.add(matchToOutput ? result : right);
    return result;
  }

  /** The fraction digits a decimal quotient keeps at least, Spark's and SQL Server's 6. */
  private static final int MINIMUM_QUOTIENT_SCALE = 6;

  /** The largest precision of an {@code INT64}-backed decimal. */
  private static final int INT64_DECIMAL_PRECISION = 18;

  /**
   * The decimal type of a non-decimal operand of decimal arithmetic: {@code DECIMAL(d, 0)} for an
   * integer, {@code d} the type's digit count as native's {@code NumericLimits::maxNumDigits}
   * counts it (3, 5, 10 and 19 for the signed widths and {@code SERIAL}, 3, 5, 10 and 20 for the
   * unsigned ones), capped at precision 38 for {@code INT128} and {@code UINT128} (39 digits),
   * whose values beyond it fail the cast; the other operand's type for anything else.
   */
  private static LogicalType integerDecimal(BoundExpression operand, LogicalType decimal) {
    Integer digits = INTEGER_DIGITS.get(operand.type().id());
    if (digits == null) {
      return decimal;
    }
    if (operand instanceof LiteralExpression literal) {
      BigInteger value = integerValue(literal.value());
      if (value != null) {
        // A constant takes its own value's digits, at least one, so `n.dec + 1` stays as narrow
        // as the decimal.
        digits = Math.min(LogicalType.MAX_DECIMAL_PRECISION, value.abs().toString().length());
      }
    }
    return LogicalType.decimal(digits, 0);
  }

  /** The value of an integer constant of any width, or null for a null or another constant. */
  private static BigInteger integerValue(BoundValue value) {
    if (value instanceof BoundValue.IntegerValue integer) {
      return integer.type().name().startsWith("UINT")
          ? new BigInteger(Long.toUnsignedString(integer.value()))
          : BigInteger.valueOf(integer.value());
    }
    if (value instanceof BoundValue.Int128Value wide) {
      return new BigInteger(Int128Math.toString(wide.low(), wide.high()));
    }
    if (value instanceof BoundValue.Uint128Value wide) {
      return new BigInteger(Int128Math.toUnsignedString(wide.low(), wide.high()));
    }
    return null;
  }

  private static final Map<LogicalTypeId, Integer> INTEGER_DIGITS =
      Map.ofEntries(
          Map.entry(LogicalTypeId.INT8, 3),
          Map.entry(LogicalTypeId.UINT8, 3),
          Map.entry(LogicalTypeId.INT16, 5),
          Map.entry(LogicalTypeId.UINT16, 5),
          Map.entry(LogicalTypeId.INT32, 10),
          Map.entry(LogicalTypeId.UINT32, 10),
          Map.entry(LogicalTypeId.INT64, 19),
          Map.entry(LogicalTypeId.SERIAL, 19),
          Map.entry(LogicalTypeId.UINT64, 20),
          Map.entry(LogicalTypeId.INT128, LogicalType.MAX_DECIMAL_PRECISION),
          Map.entry(LogicalTypeId.UINT128, LogicalType.MAX_DECIMAL_PRECISION));

  /** The native arithmetic operator function names. */
  private static final Set<String> ARITHMETIC = Set.of("+", "-", "*", "/", "%", "^", "NEGATE");

  /**
   * An arithmetic overload that resolved as native resolves it but has no implementation: an
   * operand of a type queries do not admit is an unsupported type, an operand that needs a runtime
   * cast to the overload's parameter is an unsupported cast, and the rest (string and list
   * concatenation, the date overloads) are unsupported built-ins named by their signature.
   */
  private static void rejectArithmetic(
      FunctionOverload overload, List<BoundExpression> children, ParsedFunctionExpression parsed) {
    for (BoundExpression child : children) {
      if (child.type().id() != LogicalTypeId.ANY && !TypeAdmission.isQueryAdmitted(child.type())) {
        UnsupportedTypes.reject(overload.name() + " over " + types(children));
      }
    }
    for (int i = 0; i < children.size(); i++) {
      BoundExpression child = children.get(i);
      if (child.type().id() != overload.parameterTypes().get(i) && !canCastStatically(child)) {
        UnsupportedCasts.reject(
            "runtime cast of "
                + child.render()
                + " from "
                + child.type()
                + " to "
                + overload.parameterTypes().get(i)
                + " for "
                + parsed.rawName());
      }
    }
    UnsupportedBuiltin.reject(overload.name() + overload.signature());
  }

  /**
   * A list or array function after matching: the native bind rule gives the complete parameter and
   * result types, every argument except a lambda is cast to its parameter, and every operand and
   * the result must be query-admitted. A list or array argument a function takes only as a {@code
   * LIST} needs native's runtime cast and is unsupported.
   */
  private BoundExpression bindListFunction(
      ParsedFunctionExpression parsed, FunctionOverload overload, List<BoundExpression> children) {
    if (overload.scalarImplementation() == ScalarImplementation.LIST_CONTAINS
        && isGraphValueContains(children)) {
      return bindGraphValueContains(parsed, children);
    }
    ListFunctionBinder.Binding binding;
    try {
      binding = ListFunctionBinder.bind(overload, children, parsed.span());
    } catch (FunctionValueException e) {
      throw new BinderException(e.nativeMessage(), parsed.span());
    }
    List<BoundExpression> casted = new ArrayList<>();
    for (int i = 0; i < children.size(); i++) {
      BoundExpression child = children.get(i);
      casted.add(
          child instanceof LambdaExpression
              ? child
              : implicitCast(child, binding.parameters().get(i)));
    }
    for (int i = 0; i < casted.size(); i++) {
      BoundExpression child = casted.get(i);
      LogicalType childType = child.type();
      boolean listOperand =
          overload.parameterTypes().get(Math.min(i, overload.parameterTypes().size() - 1))
              == LogicalTypeId.LIST;
      if (listOperand && childType.id() == LogicalTypeId.ARRAY) {
        UnsupportedCasts.reject(
            "runtime cast of " + child.render() + " from " + childType + " to a LIST");
      }
      if (childType.id() == LogicalTypeId.NODE
          || childType.id() == LogicalTypeId.REL
          || childType.id() == LogicalTypeId.RECURSIVE_REL
          || TypeAdmission.isGraphList(childType) && !takesGraphLists(overload)
          || (childType.id() != LogicalTypeId.ANY && !TypeAdmission.isQueryAdmitted(childType))) {
        UnsupportedTypes.reject(overload.name() + " over " + childType + ": " + parsed.rawName());
      }
    }
    if (!TypeAdmission.isQueryAdmitted(binding.result())) {
      UnsupportedTypes.reject(
          overload.name() + " returning " + binding.result() + ": " + parsed.rawName());
    }
    ScalarFunctionExpression call =
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            overload,
            casted,
            binding.result(),
            listNullable(overload, casted),
            null,
            parsed.span());
    return overload.scalarImplementation() == ScalarImplementation.LIST_CONTAINS
            && isShortConstantList(casted.get(0), casted.get(1))
        ? equalityChain(call)
        : call;
  }

  /**
   * Whether {@code LIST_CONTAINS(list, value)} is a property, or a cast of one, compared with a
   * list literal of at most {@link ConstantListMembership#SHORT_LIST_ELEMENTS} non-null constants
   * of the value's type. A list with a null element is left to {@code LIST_CONTAINS}.
   */
  private static boolean isShortConstantList(BoundExpression list, BoundExpression value) {
    if (!(list instanceof ScalarFunctionExpression creation)
        || creation.overload().scalarImplementation() != ScalarImplementation.LIST_CREATION
        || creation.children().isEmpty()
        || creation.children().size() > ConstantListMembership.SHORT_LIST_ELEMENTS
        || !ConstantListMembership.comparesByEquality(value.type().id())
        || !isPropertyOperand(value)) {
      return false;
    }
    for (BoundExpression element : creation.children()) {
      if (!(element instanceof LiteralExpression literal)
          || literal.value() instanceof BoundValue.NullValue
          || !literal.type().equals(value.type())) {
        return false;
      }
    }
    return true;
  }

  private static boolean isPropertyOperand(BoundExpression value) {
    return value instanceof PropertyExpression
        || value instanceof ScalarFunctionExpression cast
            && cast.isCast()
            && cast.children().size() == 1
            && cast.children().get(0) instanceof PropertyExpression;
  }

  /** {@code value IN [c1, ..., cn]} as an equality chain under the call's name and rendering. */
  private BoundExpression equalityChain(ScalarFunctionExpression call) {
    BoundExpression value = call.children().get(1);
    BoundExpression chain = null;
    for (BoundExpression element : call.children().get(0).children()) {
      BoundExpression equal = equality(value, element, call.span());
      chain =
          chain == null
              ? equal
              : bindBoolean(ExpressionType.OR, List.of(chain, equal), call.span());
    }
    if (!(chain instanceof ScalarFunctionExpression function)) {
      return call;
    }
    return new ScalarFunctionExpression(
        function.expressionType(),
        function.overload(),
        function.children(),
        function.type(),
        function.nullable(),
        null,
        function.span(),
        call.uniqueName(),
        call.render());
  }

  /** Whether {@code children} are a node (relationship) list and a node (relationship). */
  private static boolean isGraphValueContains(List<BoundExpression> children) {
    if (children.size() != 2 || !TypeAdmission.isGraphList(children.get(0).type())) {
      return false;
    }
    LogicalTypeId element = CastRules.elementType(children.get(0).type()).id();
    return (element == LogicalTypeId.NODE || element == LogicalTypeId.REL)
        && children.get(1).type().id() == element;
  }

  /**
   * {@code x IN list} over nodes or relationships compares internal IDs: {@code
   * LIST_CONTAINS(PROPERTIES(list, '_ID'), ID(x))}. Two values of one node or relationship are
   * equal exactly when their internal IDs are, so this is native's whole-value comparison.
   */
  private BoundExpression bindGraphValueContains(
      ParsedFunctionExpression parsed, List<BoundExpression> children) {
    BoundExpression list = children.get(0);
    LiteralExpression key =
        new LiteralExpression(
            state.uniqueName(PropertyExpression.INTERNAL_ID),
            new BoundValue.StringValue(state.constants.encode(PropertyExpression.INTERNAL_ID)),
            LogicalType.STRING,
            null,
            parsed.span());
    FunctionOverload properties =
        matchScalar(
            state.registry.lookup("PROPERTIES").orElseThrow(), List.of(list, key), parsed.span());
    BoundExpression ids = bindPathFunction(parsed, properties, List.of(list, key));
    BoundExpression id = bindIdRewrite(children.get(1), parsed);
    List<BoundExpression> rewritten = List.of(ids, id);
    FunctionOverload contains =
        matchScalar(state.registry.lookup("LIST_CONTAINS").orElseThrow(), rewritten, parsed.span());
    ScalarFunctionExpression call =
        (ScalarFunctionExpression) bindListFunction(parsed, contains, new ArrayList<>(rewritten));
    // Named and rendered as the call over the graph values, as native names its column.
    return new ScalarFunctionExpression(
        call.expressionType(),
        call.overload(),
        call.children(),
        call.type(),
        call.nullable(),
        null,
        call.span(),
        "LIST_CONTAINS("
            + String.join(",", children.stream().map(BoundExpression::uniqueName).toList())
            + ")",
        "LIST_CONTAINS(" + BoundExpression.renderAll(children) + ")");
  }

  /**
   * The list functions that take a graph list operand: size, element extraction, slices, reversal,
   * the lambdas and the quantifiers. Every other list function would compare, combine or construct
   * graph values inside another value.
   */
  private static boolean takesGraphLists(FunctionOverload overload) {
    ScalarImplementation implementation = overload.scalarImplementation();
    return implementation == ScalarImplementation.LIST_SIZE
        || implementation == ScalarImplementation.LIST_EXTRACT
        || implementation == ScalarImplementation.LIST_SLICE
        || implementation == ScalarImplementation.LIST_REVERSE
        || implementation == ScalarImplementation.LIST_TRANSFORM
        || implementation == ScalarImplementation.LIST_FILTER
        || implementation.isQuantifier();
  }

  private static boolean isPathFunction(ScalarImplementation implementation) {
    return implementation == ScalarImplementation.PATH_NODES
        || implementation == ScalarImplementation.PATH_RELS
        || implementation == ScalarImplementation.IS_TRAIL
        || implementation == ScalarImplementation.IS_ACYCLIC
        || implementation == ScalarImplementation.PROPERTIES;
  }

  /**
   * The path functions after matching: {@code NODES} and {@code RELS} return the path's field
   * types, as native binds their struct extracts; {@code IS_TRAIL} and {@code IS_ACYCLIC} return
   * {@code BOOL}; {@code PROPERTIES(list, key)} needs a literal key naming a field of the graph
   * list's element, matched case-insensitively, and returns a list of that field's type ({@code
   * src/function/path/properties_function.cpp}).
   */
  private BoundExpression bindPathFunction(
      ParsedFunctionExpression parsed, FunctionOverload overload, List<BoundExpression> children) {
    BoundExpression input = children.get(0);
    ScalarImplementation implementation = overload.scalarImplementation();
    LogicalType result;
    if (implementation == ScalarImplementation.PATH_NODES) {
      result = pathField(input.type(), 0);
    } else if (implementation == ScalarImplementation.PATH_RELS) {
      result = pathField(input.type(), 1);
    } else if (implementation == ScalarImplementation.PROPERTIES) {
      result = propertiesResult(input, children.get(1), parsed);
    } else {
      result = LogicalType.BOOL;
    }
    if (!TypeAdmission.isQueryAdmitted(input.type())) {
      UnsupportedTypes.reject(overload.name() + " over " + input.type() + ": " + parsed.rawName());
    }
    return new ScalarFunctionExpression(
        ExpressionType.FUNCTION, overload, children, result, input.nullable(), null, parsed.span());
  }

  /**
   * Native {@code properties_function.cpp bindFunc}: a literal key naming a field of the graph
   * list's element, case-insensitively, gives a list of that field's type.
   */
  private static LogicalType propertiesResult(
      BoundExpression input, BoundExpression keyArgument, ParsedFunctionExpression parsed) {
    if (!(keyArgument instanceof LiteralExpression literal)) {
      throw new BinderException(
          BINDER + "Expected literal input as the second argument for PROPERTIES().",
          parsed.span());
    }
    String key =
        literal.value() instanceof BoundValue.StringValue string
            ? new String(string.value().copyBytes(), java.nio.charset.StandardCharsets.UTF_8)
            : "";
    if (!TypeAdmission.isGraphList(input.type())) {
      throw new BinderException(
          BINDER + "Cannot extract properties from " + input.type() + ".", parsed.span());
    }
    LogicalType element = CastRules.elementType(input.type());
    int field = io.github.semyonsinchenko.ladybug4j.function.NestedFields.fieldIndex(element, key);
    if (field == io.github.semyonsinchenko.ladybug4j.function.NestedFields.NOT_FOUND) {
      throw new BinderException(BINDER + "Invalid property name: " + key + ".", parsed.span());
    }
    return LogicalType.list(CastRules.fields(element).get(field).type());
  }

  /** The type of a path's field {@code index}: {@code _NODES} (0) or {@code _RELS} (1). */
  private static LogicalType pathField(LogicalType path, int index) {
    return CastRules.fields(path).get(index).type();
  }

  /**
   * List-function nullability: construction is never null, extraction may read a null element, and
   * every other list function is null exactly when an argument is.
   */
  private static boolean listNullable(FunctionOverload overload, List<BoundExpression> children) {
    return switch (overload.nullRule()) {
      case NEVER_NULL -> false;
      case PROPAGATE ->
          // A membership is null for a list with a null element and no match, a quantifier for
          // a null body its other bodies do not decide.
          overload.scalarImplementation() == ScalarImplementation.LIST_EXTRACT
              || overload.scalarImplementation() == ScalarImplementation.LIST_CONTAINS
              || overload.scalarImplementation().isQuantifier()
              || children.stream().anyMatch(BoundExpression::nullable);
      case THREE_VALUED_AND, THREE_VALUED_OR, NEVER_NULL_INPUT_SENSITIVE, IGNORE_NULLS ->
          throw new IllegalStateException("no list function has null rule " + overload.nullRule());
    };
  }

  /**
   * Native {@code bindLambdaExpression(ParsedExpression)}: a lambda argument named by its text,
   * bound only once its list lambda function knows the list's element type.
   */
  private BoundExpression bindLambdaPlaceholder(ParsedLambdaExpression parsed) {
    return new LambdaExpression(
        state.uniqueName(parsed.rawName()),
        parsed.rawName(),
        new ParsedLambdaBody(parsed),
        List.of(),
        null,
        null,
        parsed.span());
  }

  /**
   * Native {@code bindLambdaExpression(lambdaInput, lambdaExpr)}: the input must be a list; each
   * lambda variable becomes a variable of the list's element type in a saved scope, which is
   * restored after the body binds or fails. A variable name already in scope, an outer variable or
   * an enclosing lambda's, is the native error.
   */
  private LambdaExpression bindLambda(BoundExpression input, LambdaExpression lambda) {
    if (input.type().id() != LogicalTypeId.LIST) {
      throw new BinderException(
          BINDER + input.render() + " has data type " + input.type() + " but LIST was expected.",
          input.span());
    }
    LogicalType element = CastRules.elementType(input.type());
    ParsedLambdaExpression parsed = ParsedLambdaBody.of(lambda.parsed());
    BinderScope saved = state.scope.copy();
    try {
      List<VariableExpression> variables = new ArrayList<>();
      for (String name : parsed.variableNames()) {
        if (state.scope.contains(name)) {
          throw new BinderException(
              BINDER + "Variable " + name + " already exists.", parsed.span());
        }
        VariableExpression variable =
            new VariableExpression(state.uniqueName(name), name, element, name, parsed.span());
        state.scope.add(name, variable);
        variables.add(variable);
      }
      // The projection computes no aggregate inside a lambda body, so its aggregates keep their
      // structural names and read the earlier clause's column.
      boolean bindingProjectionList = state.bindingProjectionList;
      state.bindingProjectionList = false;
      BoundExpression body;
      try {
        body = bindExcludingSubqueries(parsed.body(), "a lambda or quantifier body");
      } finally {
        state.bindingProjectionList = bindingProjectionList;
      }
      return lambda.bound(variables, body);
    } finally {
      state.scope.restore(saved);
    }
  }

  /** Native {@code bindAggregateFunctionExpression}: exact matching, then the COUNT rewrite. */
  private BoundExpression bindAggregateFunction(ParsedFunctionExpression parsed, String name) {
    List<BoundExpression> children = bindChildren(parsed);
    if (name.equals("COUNT")) {
      // Native rewrites while binding the children, so matching sees the internal ID's type.
      for (int i = 0; i < children.size(); i++) {
        BoundExpression rewritten = primaryKeyAsInternalId(children.get(i));
        if (rewritten != null) {
          children.set(i, rewritten);
        }
      }
    }
    Optional<FunctionDescriptor> descriptor = state.registry.lookup(name);
    if (descriptor.isEmpty()) {
      UnsupportedBuiltin.reject(name);
    }
    boolean collect = name.equals("COLLECT");
    for (BoundExpression child : children) {
      LogicalTypeId type = child.type().id();
      // A pattern node or relationship is counted by its internal ID, and COLLECT keeps any node
      // or relationship value; another graph value that is not a pattern variable, a graph list
      // and a path have no aggregate input. Checked before overload matching, so MIN/MAX over
      // them fail as unsupported types, not as a mismatch.
      boolean graphValue = type == LogicalTypeId.NODE || type == LogicalTypeId.REL;
      if (graphValue && !isPattern(child) && !collect
          || type == LogicalTypeId.RECURSIVE_REL
          || TypeAdmission.isGraphList(child.type())
          || !graphValue && !TypeAdmission.isQueryAdmitted(child.type())) {
        UnsupportedTypes.reject(name + " over " + child.type() + ": " + parsed.rawName());
      }
    }
    FunctionOverload overload;
    try {
      overload = descriptor.get().matchAggregate(types(children), parsed.distinct());
    } catch (FunctionMismatchException e) {
      throw new BinderException(
          BINDER + completeActualTypes(e.getMessage(), children), parsed.span());
    }
    if (!overload.isImplemented()) {
      UnsupportedTypes.reject(
          name + " over " + types(children) + " returning " + overload.returnType());
    }
    List<BoundExpression> arguments = new ArrayList<>();
    for (BoundExpression child : children) {
      // Native CountFunction::paramRewriteFunc counts a node or rel by its internal ID; COLLECT
      // keeps the value.
      arguments.add(isPattern(child) && !collect ? internalId(child) : child);
    }
    String uniqueName =
        overload.name()
            + "("
            + (overload.distinct() ? "DISTINCT " : "")
            + BoundExpression.uniqueNames(arguments)
            + ")";
    if (arguments.isEmpty()) {
      uniqueName = state.uniqueName(uniqueName);
    } else if (state.bindingProjectionList && scopeContainsNamed(uniqueName)) {
      // The structural name would share the earlier clause's column, as in WITH x, count(x) AS c
      // RETURN c, count(x); the projection list computes its own aggregate instead.
      uniqueName = state.projectionAggregateNames.computeIfAbsent(uniqueName, state::uniqueName);
    }
    return new AggregateFunctionExpression(uniqueName, overload, arguments, null, parsed.span());
  }

  /** Native {@code containsExpressionNamed} over every scope expression. */
  private boolean scopeContainsNamed(String uniqueName) {
    for (BoundExpression expression : state.scope.expressions()) {
      if (containsNamed(expression, uniqueName)) {
        return true;
      }
    }
    return false;
  }

  private static boolean containsNamed(BoundExpression expression, String uniqueName) {
    if (expression.uniqueName().equals(uniqueName)) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (containsNamed(child, uniqueName)) {
        return true;
      }
    }
    return false;
  }

  private FunctionOverload matchScalar(
      FunctionDescriptor descriptor, List<BoundExpression> children, SourceSpan span) {
    try {
      return descriptor.matchScalar(types(children));
    } catch (FunctionMismatchException e) {
      throw new BinderException(BINDER + completeActualTypes(e.getMessage(), children), span);
    }
  }

  /**
   * Native mismatch messages list the arguments' complete types, such as {@code INT64[]}, on their
   * {@code Actual:} line; matching sees type IDs only, so the line is rewritten from the children.
   */
  private static String completeActualTypes(String message, List<BoundExpression> children) {
    String ids = "(" + String.join(",", types(children).stream().map(Enum::name).toList()) + ")";
    StringBuilder complete = new StringBuilder("(");
    for (int i = 0; i < children.size(); i++) {
      complete.append(i == 0 ? "" : ",").append(children.get(i).type());
    }
    complete.append(')');
    if (children.isEmpty()) {
      return message;
    }
    int line = message.indexOf("Actual:   ");
    int at = line < 0 ? -1 : message.indexOf(ids, line);
    return at < 0
        ? message
        : message.substring(0, at) + complete + message.substring(at + ids.length());
  }

  /**
   * Native {@code bindPropertyStarExpression}, which only a projection list reaches: a pattern node
   * or relationship expands to its properties without {@code _ID}, and any other node, relationship
   * or struct value to one {@code STRUCT_EXTRACT} per field of its type.
   */
  List<BoundExpression> bindPropertyStar(ParsedPropertyExpression parsed) {
    BoundExpression child = bind(parsed.child());
    List<BoundExpression> expanded = new ArrayList<>();
    if (child instanceof RelExpression rel && rel.isRecursive()) {
      UnsupportedExpressions.reject(
          "star property lookup over a recursive relationship: " + parsed.rawName());
    }
    if (isPattern(child)) {
      for (PropertyExpression property : patternProperties(child)) {
        expanded.add(nodeOrRelProperty(child, property.propertyName(), parsed.span()));
      }
      return expanded;
    }
    LogicalTypeId type = child.type().id();
    if (type != LogicalTypeId.NODE && type != LogicalTypeId.REL && type != LogicalTypeId.STRUCT) {
      throw new BinderException(
          BINDER
              + "Cannot bind property for expression "
              + child.render()
              + " with type "
              + child.expressionType().name()
              + ".",
          parsed.span());
    }
    for (LogicalType.StructField field : CastRules.fields(child.type())) {
      expanded.add(bindStructExtract(child, field.name(), null, parsed.span()));
    }
    return expanded;
  }

  /**
   * A pattern node's or relationship's properties a star or {@code PROPERTIES} reads: all but
   * {@code _ID}.
   */
  private static List<PropertyExpression> patternProperties(BoundExpression pattern) {
    List<PropertyExpression> properties =
        pattern instanceof NodeExpression node
            ? node.properties()
            : ((RelExpression) pattern).properties();
    List<PropertyExpression> visible = new ArrayList<>(properties.size());
    for (PropertyExpression property : properties) {
      if (!upper(property.propertyName()).equals(PropertyExpression.INTERNAL_ID)) {
        visible.add(property);
      }
    }
    return visible;
  }

  /**
   * Native's one-argument {@code PROPERTIES(value)}: a struct of the value's fields that are not
   * internal, null where the value is null. A pattern node or relationship gives its properties
   * without {@code _ID} (the fields of its star) and decides nullness by its internal ID; any other
   * node, relationship or struct value gives {@code STRUCT_EXTRACT} of each field and decides
   * nullness by itself. An untyped {@code NULL} crashes native and is unsupported.
   */
  private BoundExpression bindPropertiesPack(
      BoundExpression child, ParsedFunctionExpression parsed) {
    List<BoundExpression> operands = new ArrayList<>();
    List<LogicalType.StructField> fields = new ArrayList<>();
    if (isPattern(child)) {
      operands.add(internalId(child));
      for (PropertyExpression property : patternProperties(child)) {
        PropertyExpression bound = nodeOrRelProperty(child, property.propertyName(), parsed.span());
        operands.add(bound);
        fields.add(new LogicalType.StructField(property.propertyName(), bound.type()));
      }
    } else {
      LogicalTypeId type = child.type().id();
      if (type != LogicalTypeId.NODE && type != LogicalTypeId.REL && type != LogicalTypeId.STRUCT) {
        UnsupportedBuiltin.reject("PROPERTIES over " + child.type() + ": " + parsed.rawName());
      }
      operands.add(child);
      for (LogicalType.StructField field : CastRules.fields(child.type())) {
        if (INTERNAL_FIELDS.contains(upper(field.name()))) {
          continue;
        }
        BoundExpression extracted = bindStructExtract(child, field.name(), null, parsed.span());
        operands.add(extracted);
        fields.add(new LogicalType.StructField(field.name(), extracted.type()));
      }
    }
    LogicalType result = LogicalType.struct(fields);
    if (!TypeAdmission.isQueryAdmitted(result)) {
      UnsupportedTypes.reject("PROPERTIES returning " + result + ": " + parsed.rawName());
    }
    return new ScalarFunctionExpression(
        ExpressionType.FUNCTION,
        FunctionRegistry.PROPERTIES_PACK,
        operands,
        result,
        operands.getFirst().nullable(),
        null,
        parsed.span(),
        null,
        "PROPERTIES(" + child.render() + ")");
  }

  /**
   * Native {@code StructPropertiesFunction}'s internal fields, which the one-argument {@code
   * PROPERTIES} leaves out (upper-cased; native compares them case-insensitively).
   */
  private static final Set<String> INTERNAL_FIELDS =
      Set.of(
          "_ID",
          "_LABEL",
          "_SRC",
          "_DST",
          "_DIRECTION",
          "_LENGTH",
          "_NODES",
          "_RELS",
          "PLACE_HOLDER");

  /**
   * Native {@code RowIDFunction::rewriteFunc}: {@code OFFSET} of a pattern's internal ID, or of the
   * {@code _ID} field of another node or relationship value.
   */
  private BoundExpression bindRowIdRewrite(BoundExpression child, ParsedFunctionExpression parsed) {
    BoundExpression id =
        isPattern(child) && !state.bindOrderByAfterAggregate
            ? internalId(child)
            : bindStructExtract(child, PropertyExpression.INTERNAL_ID, null, parsed.span());
    return offsetOf(id, null, parsed.span());
  }

  /** {@code OFFSET(id)} under {@code alias}, matched against the registered overload. */
  private BoundExpression offsetOf(BoundExpression id, String alias, SourceSpan span) {
    List<BoundExpression> children = List.of(id);
    FunctionOverload overload =
        matchScalar(state.registry.lookup("OFFSET").orElseThrow(), children, span);
    return new ScalarFunctionExpression(
        ExpressionType.FUNCTION, overload, children, LogicalType.INT64, id.nullable(), alias, span);
  }

  /** Native {@code bindPropertyExpression}. */
  private BoundExpression bindProperty(ParsedPropertyExpression parsed) {
    if (parsed.isStar()) {
      throw new BinderException(
          BINDER + "Cannot bind " + parsed.rawName() + " as a single property expression.",
          parsed.span());
    }
    BoundExpression child = bind(parsed.child());
    LogicalTypeId childType = child.type().id();
    if (childType != LogicalTypeId.NODE
        && childType != LogicalTypeId.REL
        && childType != LogicalTypeId.STRUCT
        && childType != LogicalTypeId.ANY) {
      throw new BinderException(
          BINDER
              + child.render()
              + " has data type "
              + child.type()
              + " but (NODE,REL,STRUCT,ANY) was expected.",
          parsed.span());
    }
    if (state.bindOrderByAfterAggregate || !isPattern(child)) {
      return bindStructExtract(child, parsed.propertyName(), parsed.rawName(), parsed.span());
    }
    if (upper(parsed.propertyName()).equals("ROWID")) {
      // Native bindNodeOrRelPropertyExpression: OFFSET of the internal ID, aliased "a.rowid".
      return offsetOf(
          internalId(child), child.render() + "." + parsed.propertyName(), parsed.span());
    }
    if (upper(parsed.propertyName()).equals(PropertyExpression.INTERNAL_ID)) {
      throw new BinderException(
          BINDER
              + parsed.propertyName()
              + " is reserved for system usage. External access is not allowed.",
          parsed.span());
    }
    PropertyExpression property = nodeOrRelProperty(child, parsed.propertyName(), parsed.span());
    return parsed.child() instanceof ParsedVariableExpression variable
        ? property.writtenAs(variable.variableName())
        : property;
  }

  /** Native {@code bindNodeOrRelPropertyExpression}: a copy of the pattern's property. */
  PropertyExpression nodeOrRelProperty(
      BoundExpression pattern, String propertyName, SourceSpan span) {
    if (upper(propertyName).equals("ROWID")) {
      UnsupportedBuiltin.reject("ROWID property " + propertyName);
    }
    if (propertyName.equals(PropertyExpression.INTERNAL_ID)
        && pattern instanceof NodeExpression node) {
      return node.internalId().at(span);
    }
    List<PropertyExpression> properties =
        pattern instanceof NodeExpression node
            ? node.properties()
            : ((RelExpression) pattern).properties();
    for (PropertyExpression property : properties) {
      if (io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames.equal(
          property.propertyName(), propertyName)) {
        LogicalType type = property.type();
        // Differing declarations (ANY) and parameterized types queries do not take, such as
        // DECIMAL(18, 3), STRUCT(a INT64), or INT32[], are rejected at their first use; a list or
        // array whose every descendant is query-admitted binds with its complete type.
        if (type.id() == LogicalTypeId.ANY
            || (type.extraTypeInfo() != LogicalType.None.NONE
                && !TypeAdmission.isQueryAdmitted(type))) {
          String rejected =
              type.id() == LogicalTypeId.ANY ? null : TypeAdmission.firstRejectionPath(type);
          UnsupportedTypes.reject(
              "property "
                  + property.renderInternal()
                  + " of nested type"
                  + (rejected == null ? "" : ": " + rejected));
        }
        return property.at(span);
      }
    }
    throw new BinderException(
        BINDER + "Cannot find property " + propertyName + " for " + pattern.render() + ".", span);
  }

  /**
   * Native {@code bindParameterExpression}: the parameter typed by its supplied value, or by the
   * type an earlier static cast gave the same untyped-null parameter. It takes no expression ID.
   */
  private BoundExpression bindParameter(ParsedParameterExpression parsed) {
    BoundValue value = state.parameters.get(parsed.name());
    int index = state.parameterNames.indexOf(parsed.name());
    if (value == null || index < 0) {
      // Binder.bind checks every parameter of a parsed statement; a hand-built one may lack it.
      throw new BinderException("Parameter " + parsed.name() + " not found.", parsed.span());
    }
    LogicalType type =
        state.retypedParameters.getOrDefault(parsed.name(), ParameterValues.typeOf(value));
    return new ParameterExpression(
        parsed.name(), index, type, value instanceof BoundValue.NullValue, null, parsed.span());
  }

  /**
   * Native {@code Expression::cast} of a type-changeable expression: a null literal, or an untyped
   * null parameter, whose later occurrences then bind with {@code target}.
   */
  private BoundExpression castStatically(BoundExpression expression, LogicalType target) {
    if (expression instanceof ParameterExpression parameter) {
      state.retypedParameters.put(parameter.name(), target);
      return parameter.withType(target);
    }
    return ((LiteralExpression) expression).withType(target);
  }

  /** Native {@code bindLiteralExpression}: a typed constant named by its value rendering. */
  private BoundExpression bindLiteral(ParsedLiteralExpression parsed) {
    return switch (parsed.value()) {
      case LiteralValue.NullValue ignored ->
          new LiteralExpression(
              state.uniqueName("NULL"),
              new BoundValue.NullValue(),
              LogicalType.ANY,
              null,
              parsed.span());
      case LiteralValue.BooleanValue value ->
          literal(new BoundValue.BooleanValue(value.value()), LogicalType.BOOL, parsed.span());
      case LiteralValue.Int64Value value ->
          literal(BoundValue.IntegerValue.int64(value.value()), LogicalType.INT64, parsed.span());
      // Only native's default slice endpoints are INT32 literals; the slice casts them to INT64.
      case LiteralValue.Int32Value value ->
          literal(
              new BoundValue.IntegerValue(LogicalTypeId.INT32, value.value()),
              LogicalType.of(LogicalTypeId.INT32),
              parsed.span());
      case LiteralValue.StringValue value ->
          literal(
              new BoundValue.StringValue(state.constants.encode(value.value())),
              LogicalType.STRING,
              parsed.span());
      // Native transformDoubleLiteral: every decimal or exponent literal is a DOUBLE.
      case LiteralValue.DoubleValue value ->
          literal(
              new BoundValue.DoubleValue(value.value()),
              LogicalType.of(LogicalTypeId.DOUBLE),
              parsed.span());
      // Native transformIntegerLiteral: an integer outside INT64 is an INT128 constant.
      case LiteralValue.Int128Value value ->
          literal(
              BoundValue.Int128Value.of(value.value()),
              LogicalType.of(LogicalTypeId.INT128),
              parsed.span());
      // An integer beyond INT128 that fits UINT128 is a UINT128 constant.
      case LiteralValue.Uint128Value value ->
          literal(
              BoundValue.Uint128Value.of(value.value()),
              LogicalType.of(LogicalTypeId.UINT128),
              parsed.span());
    };
  }

  /**
   * Native {@code createLiteralExpression(Value)}: allocates an ID named by the value rendering.
   */
  LiteralExpression literal(BoundValue value, LogicalType type, SourceSpan span) {
    return new LiteralExpression(state.uniqueName(value.render()), value, type, null, span);
  }

  private BoundExpression bindVariable(ParsedVariableExpression parsed) {
    if (state.scope.contains(parsed.variableName())) {
      return state.scope.get(parsed.variableName());
    }
    throw new BinderException(
        BINDER + "Variable " + parsed.variableName() + " is not in scope.", parsed.span());
  }

  /**
   * A non-constant cast between {@code STRING} and {@code INTERVAL}, {@code BLOB}, {@code UUID} or
   * {@code JSON}, from {@code STRING} to {@code DATE} or a timestamp type, by the parsers constants
   * fold with, or to {@code STRING} from a {@code BOOL}, integer, 128-bit, floating, decimal,
   * {@code DATE} or timestamp value; {@code null} for any other cast. A cast from {@code STRING} to
   * a timestamp unit goes through {@code TIMESTAMP}.
   */
  private BoundExpression runTimeTextCast(
      BoundExpression expression, LogicalType target, SourceSpan span) {
    LogicalTypeId source = expression.type().id();
    String kernel;
    LogicalType result = target;
    if (source == LogicalTypeId.INTERVAL && target.id() == LogicalTypeId.STRING) {
      kernel = "_INTERVAL_TO_TEXT";
    } else if (source == LogicalTypeId.BLOB && target.id() == LogicalTypeId.STRING) {
      kernel = "_BLOB_TO_TEXT";
    } else if (source == LogicalTypeId.UUID && target.id() == LogicalTypeId.STRING) {
      kernel = "_UUID_TO_TEXT";
    } else if (source == LogicalTypeId.JSON && target.id() == LogicalTypeId.STRING) {
      kernel = "_JSON_TO_TEXT";
    } else if (target.id() == LogicalTypeId.STRING
        && (isPlainInteger(expression.type())
            || isPlainFloating(expression.type())
            || expression.type().equals(LogicalType.BOOL))) {
      kernel = "_CAST_TO_STRING";
    } else if (target.id() == LogicalTypeId.STRING && source == LogicalTypeId.DECIMAL) {
      kernel = "_DECIMAL_TO_TEXT";
    } else if (target.id() == LogicalTypeId.STRING && source == LogicalTypeId.DATE) {
      kernel = "_DATE_TO_TEXT";
    } else if (target.id() == LogicalTypeId.STRING && TimestampText.isTimestamp(source)) {
      kernel = "_" + source.name() + "_TO_TEXT";
    } else if (source != LogicalTypeId.STRING) {
      return null;
    } else if (target.id() == LogicalTypeId.BLOB) {
      kernel = "BLOB";
    } else if (target.id() == LogicalTypeId.UUID) {
      kernel = "UUID";
    } else if (target.id() == LogicalTypeId.JSON) {
      kernel = "_TEXT_TO_JSON";
    } else if (target.id() == LogicalTypeId.INTERVAL) {
      kernel = "_TEXT_TO_INTERVAL";
    } else if (target.id() == LogicalTypeId.DATE) {
      kernel = "TO_DATE";
    } else if (TimestampText.isTimestamp(target.id())) {
      kernel = "_PARSE_TIMESTAMP_TEXT";
      result = LogicalType.of(LogicalTypeId.TIMESTAMP);
    } else {
      return null;
    }
    List<FunctionOverload> overloads = state.registry.lookup(kernel).orElseThrow().overloads();
    FunctionOverload overload = overloads.getFirst();
    for (FunctionOverload candidate : overloads) {
      if (candidate.parameterTypes().getFirst() == source) {
        overload = candidate;
        break;
      }
    }
    BoundExpression cast =
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            overload,
            List.of(expression),
            result,
            expression.nullable(),
            null,
            span,
            "CAST(" + expression.uniqueName() + ", " + target + ")",
            "CAST(" + expression.render() + ", " + target + ")");
    return result.equals(target) ? cast : castTo(cast, target, span);
  }

  /**
   * The overload of {@code +} or {@code -} that keeps a {@code TIMESTAMP_TZ} operand an instant.
   */
  private Optional<FunctionOverload> instantOverload(String name, List<BoundExpression> children) {
    if (children.size() != 2 || (!name.equals("+") && !name.equals("-"))) {
      return Optional.empty();
    }
    List<LogicalTypeId> types = List.of(children.get(0).type().id(), children.get(1).type().id());
    if (!types.contains(LogicalTypeId.TIMESTAMP_TZ)) {
      return Optional.empty();
    }
    String internal = name.equals("+") ? "_INSTANT_PLUS" : "_INSTANT_MINUS";
    return state.registry.lookup(internal).orElseThrow().overloads().stream()
        .filter(overload -> overload.parameterTypes().equals(types))
        .findFirst();
  }

  /** {@code CASE WHEN condition THEN NULL ELSE value END}, of the type of {@code value}. */
  BoundExpression nullWhen(BoundExpression condition, BoundExpression value, SourceSpan span) {
    BoundExpression nullValue =
        implicitCast(
            new LiteralExpression(
                state.uniqueName("NULL"), new BoundValue.NullValue(), LogicalType.ANY, null, span),
            value.type());
    String rendering = value.render();
    return new CaseExpression(
        state.uniqueName(rendering),
        List.of(new CaseExpression.Alternative(condition, nullValue)),
        value,
        value.type(),
        rendering,
        span);
  }

  /** Whether a cast between an instant and a wall-clock type depends on a non-UTC session zone. */
  private boolean crossesSessionZone(LogicalTypeId source, LogicalTypeId target) {
    return state.timeZone != TimeZones.UTC
        && (source == LogicalTypeId.TIMESTAMP_TZ) != (target == LogicalTypeId.TIMESTAMP_TZ);
  }

  /**
   * A cast between {@code TIMESTAMP_TZ} and {@code DATE} or a wall-clock timestamp through the
   * session zone, as Spark converts between {@code TIMESTAMP} and {@code TIMESTAMP_NTZ}: the other
   * units go through {@code TIMESTAMP}.
   */
  private BoundExpression zonedCast(
      BoundExpression expression, LogicalType target, SourceSpan span) {
    LogicalType wallClock = LogicalType.of(LogicalTypeId.TIMESTAMP);
    LogicalType instant = LogicalType.of(LogicalTypeId.TIMESTAMP_TZ);
    BoundExpression zone =
        literal(
            new BoundValue.IntegerValue(LogicalTypeId.INT64, state.timeZone),
            LogicalType.INT64,
            span);
    boolean fromInstant = expression.type().id() == LogicalTypeId.TIMESTAMP_TZ;
    BoundExpression operand = fromInstant ? expression : castTo(expression, wallClock, span);
    String kernel = fromInstant ? "_INSTANT_TO_LOCAL" : "_LOCAL_TO_INSTANT";
    FunctionOverload overload = state.registry.lookup(kernel).orElseThrow().overloads().getFirst();
    String name = "CAST(" + expression.render() + ", " + target + ")";
    BoundExpression converted =
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            overload,
            List.of(zone, operand),
            fromInstant ? wallClock : instant,
            expression.nullable(),
            null,
            span,
            "CAST(" + expression.uniqueName() + ", " + target + ")",
            name);
    BoundExpression result = isConstant(converted) ? fold(converted) : converted;
    return fromInstant ? castTo(result, target, span) : result;
  }

  /**
   * {@code TIMESTAMP_TZ} plus or minus an {@code INTERVAL} in a non-UTC session zone, where days
   * and months keep the wall clock. At UTC the plain timestamp kernels give the same value.
   */
  private BoundExpression zonedArithmetic(ScalarFunctionExpression function) {
    ScalarImplementation implementation = function.overload().scalarImplementation();
    if (state.timeZone == TimeZones.UTC
        || function.type().id() != LogicalTypeId.TIMESTAMP_TZ
        || (implementation != ScalarImplementation.ADD
            && implementation != ScalarImplementation.SUBTRACT)) {
      return function;
    }
    boolean instantFirst = function.children().get(0).type().id() == LogicalTypeId.TIMESTAMP_TZ;
    BoundExpression instant = function.children().get(instantFirst ? 0 : 1);
    BoundExpression interval = function.children().get(instantFirst ? 1 : 0);
    String kernel =
        implementation == ScalarImplementation.ADD
            ? "_INSTANT_ADD_INTERVAL"
            : "_INSTANT_SUBTRACT_INTERVAL";
    BoundExpression zone =
        literal(
            new BoundValue.IntegerValue(LogicalTypeId.INT64, state.timeZone),
            LogicalType.INT64,
            function.span());
    BoundExpression zoned =
        new ScalarFunctionExpression(
            function.expressionType(),
            state.registry.lookup(kernel).orElseThrow().overloads().getFirst(),
            List.of(zone, instant, interval),
            function.type(),
            function.nullable(),
            function.alias(),
            function.span(),
            function.uniqueName(),
            function.render());
    return isConstant(zoned) ? fold(zoned) : zoned;
  }

  /**
   * Native {@code COALESCE} (one or more arguments) and {@code IFNULL} (exactly two): every
   * argument cast to the arguments' common type ({@code STRING} when all are untyped nulls), the
   * first non-null one. Bound as the flat {@code CASE WHEN v1 IS NOT NULL THEN v1 ... ELSE vn END},
   * so every backend shares the CASE evaluation: an argument is evaluated only on the rows where
   * the ones before it are null (native evaluates all of them on the whole batch; {@code
   * upstream-defects.md}). The column keeps native's name, {@code COALESCE(v1,...,vn)} over the
   * cast arguments.
   */
  private BoundExpression bindCoalesce(
      String name, List<BoundExpression> arguments, SourceSpan span) {
    if (arguments.isEmpty() && name.equals("COALESCE")) {
      throw new BinderException(BINDER + "COALESCE requires at least one argument", span);
    }
    if (name.equals("IFNULL") && arguments.size() != 2) {
      throw new BinderException(
          BINDER
              + "Function IFNULL did not receive correct arguments:\nActual:   ("
              + String.join(",", arguments.stream().map(a -> a.type().toString()).toList())
              + ")\nExpected: (ANY,ANY) -> ANY\n",
          span);
    }
    LogicalType common = ListFunctionBinder.tryCombineDataType(arguments);
    if (common == null) {
      throw new BinderException(
          BINDER + "Function " + name + " needs arguments of one common type.", span);
    }
    if (common.id() == LogicalTypeId.ANY) {
      common = LogicalType.STRING;
    }
    List<BoundExpression> values = new ArrayList<>();
    for (BoundExpression argument : arguments) {
      values.add(implicitCast(argument, common));
    }
    String rendering =
        name + "(" + String.join(",", values.stream().map(BoundExpression::render).toList()) + ")";
    if (values.size() == 1) {
      return values.getFirst().withAlias(rendering);
    }
    List<CaseExpression.Alternative> alternatives = new ArrayList<>();
    for (int i = 0; i < values.size() - 1; i++) {
      alternatives.add(
          new CaseExpression.Alternative(
              bindNullTest(ExpressionType.IS_NOT_NULL, values.get(i), span), values.get(i)));
    }
    return new CaseExpression(
        state.uniqueName(rendering), alternatives, values.getLast(), common, rendering, span);
  }

  /**
   * Native {@code NULLIF} rewrite: {@code CASE WHEN a = b THEN NULL ELSE a END}, of the type of
   * {@code a} (of {@code b} when {@code a} is an untyped null, where native fails at run time). The
   * column keeps native's name, the CASE rendering.
   */
  private BoundExpression bindNullIf(List<BoundExpression> arguments, SourceSpan span) {
    if (arguments.size() != 2) {
      throw new BinderException(
          BINDER
              + "Function NULLIF did not receive correct arguments:\nActual:   ("
              + String.join(",", arguments.stream().map(a -> a.type().toString()).toList())
              + ")\nExpected: (ANY,ANY) -> ANY\n",
          span);
    }
    BoundExpression value = arguments.get(0);
    BoundExpression other = arguments.get(1);
    if (value.type().id() == LogicalTypeId.ANY && other.type().id() != LogicalTypeId.ANY) {
      value = implicitCast(value, other.type());
    } else if (value.type().id() == LogicalTypeId.ANY) {
      value = implicitCast(value, LogicalType.STRING);
    }
    BoundExpression when = bindComparison(ExpressionType.EQUALS, List.of(value, other), span);
    BoundExpression nullValue =
        implicitCast(
            new LiteralExpression(
                state.uniqueName("NULL"), new BoundValue.NullValue(), LogicalType.ANY, null, span),
            value.type());
    return new CaseExpression(
        state.uniqueName("NULLIF"),
        List.of(new CaseExpression.Alternative(when, nullValue)),
        value,
        value.type(),
        null,
        span);
  }

  /**
   * {@code GREATEST} or {@code LEAST} of two or more arguments, as Spark: NULLs are skipped and the
   * result is NULL only when every argument is. It is a flat CASE over the existing comparisons, so
   * each operand is evaluated at most once per comparison and no new kernel is needed: the first
   * non-null argument that compares {@code comparison} to every other non-null argument wins.
   */
  BoundExpression bindExtremum(
      ExpressionType comparison,
      String name,
      List<BoundExpression> arguments,
      ParsedFunctionExpression parsed) {
    if (arguments.size() < 2) {
      throw new BinderException(
          BINDER + "Function " + name + " needs at least two arguments.", parsed.span());
    }
    LogicalType common = ListFunctionBinder.tryCombineDataType(arguments);
    if (common == null) {
      throw new BinderException(
          BINDER + "Function " + name + " needs arguments of one comparable type.", parsed.span());
    }
    if (common.id() == LogicalTypeId.ANY) {
      return literal(new BoundValue.NullValue(), LogicalType.ANY, parsed.span());
    }
    List<BoundExpression> values = new ArrayList<>();
    for (BoundExpression argument : arguments) {
      values.add(implicitCast(argument, common));
    }
    List<CaseExpression.Alternative> alternatives = new ArrayList<>();
    for (int i = 0; i < values.size() - 1; i++) {
      BoundExpression when = bindNullTest(ExpressionType.IS_NOT_NULL, values.get(i), parsed.span());
      for (int j = 0; j < values.size(); j++) {
        if (j == i) {
          continue;
        }
        BoundExpression wins =
            bindBoolean(
                ExpressionType.OR,
                List.of(
                    bindNullTest(ExpressionType.IS_NULL, values.get(j), parsed.span()),
                    bindComparison(
                        comparison, List.of(values.get(i), values.get(j)), parsed.span())),
                parsed.span());
        when = bindBoolean(ExpressionType.AND, List.of(when, wins), parsed.span());
      }
      alternatives.add(new CaseExpression.Alternative(when, values.get(i)));
    }
    String rendering =
        name
            + "("
            + String.join(",", arguments.stream().map(BoundExpression::render).toList())
            + ")";
    return new CaseExpression(
        state.uniqueName(rendering),
        alternatives,
        values.getLast(),
        common,
        rendering,
        parsed.span());
  }

  /**
   * Native {@code implicitCastIfNecessary}: equal types pass, null literals take the target type
   * statically, implicitly castable types become a runtime cast (unsupported), others fail.
   */
  BoundExpression implicitCast(BoundExpression expression, LogicalType target) {
    if (expression.type().equals(target) || target.id() == LogicalTypeId.ANY) {
      return expression;
    }
    if (canCastStatically(expression)) {
      return castStatically(expression, target);
    }
    if (ListFunctionBinder.isConstantStruct(expression)
        && ListFunctionBinder.compatible(expression, target)) {
      BoundExpression retyped = ListFunctionBinder.retype(expression, target);
      if (retyped != null) {
        // Named as native names its run-time cast of the literal, which gives the same value.
        return retyped.withAlias("CAST(" + expression.render() + ", " + target + ")");
      }
    }
    if (CastRules.nativeTypeEquals(expression.type(), target)) {
      // Native type equality ignores struct field names, so native passes the value on under the
      // target's names; Ladybug4j keeps one complete type per value and does not relabel.
      throw UnsupportedCasts.reject(
          "relabeling of " + expression.render() + " from " + expression.type() + " to " + target);
    }
    if (ListFunctionBinder.allowsTypeChange(expression)
        && ListFunctionBinder.compatible(expression, target)) {
      BoundExpression retyped = ListFunctionBinder.retype(expression, target);
      if (retyped != null) {
        return retyped;
      }
    }
    if (CastRules.hasImplicitCast(expression.type(), target)) {
      return forceCast(expression, target);
    }
    BoundExpression elementwise = castStringListElements(expression, target);
    if (elementwise != null) {
      return elementwise;
    }
    throw new BinderException(
        BINDER
            + "Expression "
            + expression.render()
            + " has data type "
            + expression.type()
            + " but expected "
            + target
            + ". Implicit cast is not supported.",
        expression.span());
  }

  /**
   * A list literal of string constants cast element by element to the list type {@code target},
   * when each string combines to its scalar element type, as one string literal casts in a
   * comparison: {@code u IN ['<uuid text>']} over a {@code UUID} casts each string to {@code UUID}.
   * Native casts the whole list instead; Ladybug4j has no list-to-list runtime cast. Else {@code
   * null}.
   */
  private BoundExpression castStringListElements(BoundExpression expression, LogicalType target) {
    if (target.id() != LogicalTypeId.LIST
        || !(expression instanceof ScalarFunctionExpression creation)
        || creation.overload().scalarImplementation() != ScalarImplementation.LIST_CREATION
        || !ListFunctionBinder.isConstantList(creation)) {
      return null;
    }
    LogicalType element = CastRules.elementType(target);
    List<BoundExpression> children = new ArrayList<>();
    for (BoundExpression child : creation.children()) {
      if (isNullLiteral(child)) {
        children.add(implicitCast(child, element));
      } else if (child.type().id() == LogicalTypeId.STRING
          && element.extraTypeInfo() == LogicalType.None.NONE
          && element.equals(CastRules.tryGetMaxLogicalType(child.type(), element))) {
        children.add(forceCast(child, element));
      } else {
        return null;
      }
    }
    return new ScalarFunctionExpression(
        creation.expressionType(),
        creation.overload(),
        children,
        target,
        creation.nullable(),
        creation.alias(),
        creation.span());
  }

  /**
   * Native {@code forceCast}: binds {@code CAST(expression, '<type>')}, whose type-name literal
   * consumes an expression ID even when the cast turns out static. A string literal cast to {@code
   * DATE} and an INT32 constant cast to {@code INT64} fold at bind time; every other runtime cast
   * is unsupported.
   */
  BoundExpression forceCast(BoundExpression expression, LogicalType target) {
    // Native's forceCast creates the type-name literal of its CAST call, which takes an ID.
    state.uniqueName(target.toString());
    return castTo(expression, target, expression.span());
  }

  /**
   * The cast of {@code expression} to {@code target}, as native's {@code CAST} binds it once the
   * target is known: no cast to the same type, a static cast of a null, a cast between integer
   * types over the internal {@code CAST} overload (folded for a constant, so a value outside the
   * target fails with native's overflow message), and a {@code STRING} constant folded to a {@code
   * DATE}. Any other runtime cast is unsupported.
   */
  private BoundExpression castTo(BoundExpression expression, LogicalType target, SourceSpan span) {
    if (expression.type().equals(target)) {
      return expression;
    }
    if (canCastStatically(expression)) {
      return castStatically(expression, target);
    }
    boolean numericCast = isPlainNumeric(expression.type()) && isPlainNumeric(target);
    // Native parses a STRING into any numeric type or BOOL; a constant folds, so malformed text
    // fails binding.
    boolean textCast =
        expression.type().equals(LogicalType.STRING)
            && (isPlainNumeric(target) || target.equals(LogicalType.BOOL));
    if ((expression.type().equals(LogicalType.BOOL) && isPlainNumeric(target))
        || (isPlainNumeric(expression.type()) && target.equals(LogicalType.BOOL))) {
      // Native defines no cast between BOOL and a number.
      throw new BinderException(
          "Conversion exception: Unsupported casting function from "
              + expression.type()
              + " to "
              + target
              + ".",
          span);
    }
    Optional<FunctionOverload> integerCast =
        numericCast || textCast
            ? state.registry.integerCast(expression.type().id(), target.id())
            : Optional.empty();
    if (integerCast.isPresent()) {
      BoundExpression cast =
          new ScalarFunctionExpression(
              ExpressionType.FUNCTION,
              integerCast.get(),
              List.of(expression),
              target,
              expression.nullable(),
              null,
              span);
      return isConstant(cast) ? fold(cast) : cast;
    }
    Optional<FunctionOverload> temporalCast =
        FunctionRegistry.isTemporal(expression.type().id())
                && FunctionRegistry.isTemporal(target.id())
            ? state.registry.integerCast(expression.type().id(), target.id())
            : Optional.empty();
    if (temporalCast.isPresent() && crossesSessionZone(expression.type().id(), target.id())) {
      return zonedCast(expression, target, span);
    }
    if (temporalCast.isPresent()) {
      BoundExpression cast =
          new ScalarFunctionExpression(
              ExpressionType.FUNCTION,
              temporalCast.get(),
              List.of(expression),
              target,
              expression.nullable(),
              null,
              span);
      return isConstant(cast) ? fold(cast) : cast;
    }
    if (expression instanceof LiteralExpression literal
        && literal.value() instanceof BoundValue.StringValue string
        && target.id() == LogicalTypeId.DATE) {
      BoundValue.DateValue date = parseDate(string, expression.span());
      return literal(date, LogicalType.DATE, expression.span())
          .withAlias("CAST(" + expression.render() + ", " + target + ")");
    }
    if (expression instanceof LiteralExpression literal
        && literal.value() instanceof BoundValue.StringValue string
        && TimestampText.isTimestamp(target.id())) {
      // Native keeps a comparison's cast of a STRING constant at run time; folding it here gives
      // the same value and name, and fails earlier on invalid text.
      BoundValue.TimestampValue timestamp = parseTimestamp(target.id(), string, span);
      return literal(timestamp, target, expression.span())
          .withAlias("CAST(" + expression.render() + ", " + target + ")");
    }
    if (expression instanceof LiteralExpression literal
        && literal.value() instanceof BoundValue.StringValue string
        && target.id() == LogicalTypeId.INTERVAL) {
      return literal(parseInterval(string, span), target, expression.span())
          .withAlias("CAST(" + expression.render() + ", " + target + ")");
    }
    if (expression instanceof LiteralExpression literal
        && literal.value() instanceof BoundValue.IntervalValue interval
        && target.id() == LogicalTypeId.STRING) {
      return literal(
              new BoundValue.StringValue(state.constants.encode(interval.render())),
              target,
              expression.span())
          .withAlias("CAST(" + expression.render() + ", " + target + ")");
    }
    BoundExpression runTime = runTimeTextCast(expression, target, span);
    if (runTime != null) {
      return runTime;
    }
    if ((expression.type().id() == LogicalTypeId.INTERVAL && target.id() != LogicalTypeId.STRING)
        || (target.id() == LogicalTypeId.INTERVAL
            && expression.type().id() != LogicalTypeId.STRING)) {
      // Native defines a cast of INTERVAL only to and from STRING.
      throw new BinderException(
          "Conversion exception: Unsupported casting function from "
              + expression.type()
              + " to "
              + target
              + ".",
          span);
    }
    boolean temporalSource = FunctionRegistry.isTemporal(expression.type().id());
    boolean temporalTarget = FunctionRegistry.isTemporal(target.id());
    if ((temporalSource && isPlainNumeric(target))
        || (isPlainNumeric(expression.type()) && temporalTarget)) {
      // Native defines no cast between a temporal and a numeric type.
      throw new BinderException(
          "Conversion exception: Unsupported casting function from "
              + expression.type()
              + " to "
              + target
              + ".",
          span);
    }
    throw UnsupportedCasts.reject(
        "runtime cast of " + expression.render() + " from " + expression.type() + " to " + target);
  }

  /**
   * A complete integer type: {@code INT8} to {@code UINT64}, {@code SERIAL}, {@code INT128} or
   * {@code UINT128}.
   */
  private static boolean isPlainInteger(LogicalType type) {
    boolean integer =
        FunctionRegistry.isKernelInteger(type.id())
            || type.id() == LogicalTypeId.INT128
            || type.id() == LogicalTypeId.UINT128;
    return integer && type.equals(LogicalType.of(type.id()));
  }

  /** {@code FLOAT} or {@code DOUBLE}. */
  private static boolean isPlainFloating(LogicalType type) {
    return FunctionRegistry.isFloating(type.id()) && type.equals(LogicalType.of(type.id()));
  }

  /** A type the numeric casts connect: a plain integer or floating type, or a decimal. */
  private static boolean isPlainNumeric(LogicalType type) {
    return isPlainInteger(type)
        || isPlainFloating(type)
        || type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo;
  }

  /**
   * Native {@code CAST(x AS T)} and {@code CAST(x, 'T')}: both children are bound, so the type-name
   * literal takes its ID, then the name resolves case-insensitively to a type and {@link #castTo}
   * binds the cast. A cast to the argument's own type is the argument.
   */
  private BoundExpression bindCast(ParsedFunctionExpression parsed) {
    List<BoundExpression> children = bindChildren(parsed);
    if (children.size() != 2
        || !(children.get(1) instanceof LiteralExpression literal)
        || !(literal.value() instanceof BoundValue.StringValue name)) {
      throw UnsupportedCasts.reject("CAST without a constant type name: " + parsed.rawName());
    }
    return castTo(children.get(0), castTarget(name.render(), parsed), parsed.span());
  }

  /**
   * Native {@code LogicalType::fromString} over the simple type names ({@code tryGetIDFromString}):
   * a name it does not know, and that is no user-defined type, fails with native's catalog message.
   * Parameterized and nested type names, and user-defined types, are unsupported cast targets here.
   */
  private LogicalType castTarget(String name, ParsedFunctionExpression parsed) {
    String trimmed = name.strip();
    String upper = trimmed.toUpperCase(java.util.Locale.ROOT);
    if (!upper.endsWith("]") && (upper.startsWith("DECIMAL") || upper.startsWith("NUMERIC"))) {
      return decimalType(trimmed, parsed);
    }
    if (upper.contains("(") || upper.contains("[")) {
      throw UnsupportedCasts.reject("cast to " + trimmed + ": " + parsed.rawName());
    }
    LogicalTypeId id =
        switch (upper) {
          case "INTERNAL_ID" -> LogicalTypeId.INTERNAL_ID;
          case "INT64" -> LogicalTypeId.INT64;
          case "INT32", "INT" -> LogicalTypeId.INT32;
          case "INT16" -> LogicalTypeId.INT16;
          case "INT8" -> LogicalTypeId.INT8;
          case "UINT64" -> LogicalTypeId.UINT64;
          case "UINT32" -> LogicalTypeId.UINT32;
          case "UINT16" -> LogicalTypeId.UINT16;
          case "UINT8" -> LogicalTypeId.UINT8;
          case "INT128" -> LogicalTypeId.INT128;
          case "UINT128" -> LogicalTypeId.UINT128;
          case "DOUBLE", "FLOAT8" -> LogicalTypeId.DOUBLE;
          case "FLOAT", "FLOAT4", "REAL" -> LogicalTypeId.FLOAT;
          case "DECIMAL", "NUMERIC" -> LogicalTypeId.DECIMAL;
          case "BOOLEAN", "BOOL" -> LogicalTypeId.BOOL;
          case "BYTEA", "BLOB" -> LogicalTypeId.BLOB;
          case "UUID" -> LogicalTypeId.UUID;
          case "STRING" -> LogicalTypeId.STRING;
          case "DATE" -> LogicalTypeId.DATE;
          case "TIMESTAMP" -> LogicalTypeId.TIMESTAMP;
          case "TIMESTAMP_NS" -> LogicalTypeId.TIMESTAMP_NS;
          case "TIMESTAMP_MS" -> LogicalTypeId.TIMESTAMP_MS;
          case "TIMESTAMP_SEC", "TIMESTAMP_S" -> LogicalTypeId.TIMESTAMP_SEC;
          case "TIMESTAMP_TZ" -> LogicalTypeId.TIMESTAMP_TZ;
          case "INTERVAL", "DURATION" -> LogicalTypeId.INTERVAL;
          case "SERIAL" -> LogicalTypeId.SERIAL;
          case "JSON" -> LogicalTypeId.JSON;
          default -> null;
        };
    if (id == null) {
      if (state.catalog.types().entryByName(trimmed) != null) {
        throw UnsupportedCasts.reject("cast to user-defined type " + trimmed);
      }
      throw new BinderException(
          CATALOG + trimmed + " is neither an internal type nor a user defined type.",
          parsed.span());
    }
    return LogicalType.of(id);
  }

  /**
   * Native {@code parseDecimalType} ({@code types.cpp}): {@code DECIMAL} and {@code NUMERIC}
   * without parameters are {@code DECIMAL(18, 3)}; otherwise the text between the last parentheses
   * holds the precision and scale, split at its last comma and read as C's {@code strtoll(text,
   * 0)}.
   */
  private static LogicalType decimalType(String trimmed, ParsedFunctionExpression parsed) {
    int left = trimmed.lastIndexOf('(');
    if (left < 0) {
      return LogicalType.decimal(18, 3);
    }
    int right = trimmed.lastIndexOf(')');
    String parameters =
        trimmed.substring(left + 1, right < left ? trimmed.length() : right).strip();
    int comma = parameters.lastIndexOf(',');
    if (comma < 0) {
      throw new BinderException(
          BINDER + "Only found 1 parameter for NUMERIC/DECIMAL type, expected 2", parsed.span());
    }
    long precision = strtoll(parameters.substring(0, comma).strip());
    long scale = strtoll(parameters.substring(comma + 1).strip());
    if (precision <= 0 || precision > LogicalType.MAX_DECIMAL_PRECISION) {
      throw new BinderException(
          BINDER + "Precision of DECIMAL/NUMERIC must be a positive integer no greater than 38",
          parsed.span());
    }
    if (scale < 0 || scale > precision) {
      throw new BinderException(
          BINDER
              + "Scale of DECIMAL/NUMERIC must be a nonnegative integer no greater than the"
              + " precision",
          parsed.span());
    }
    return LogicalType.decimal((int) precision, (int) scale);
  }

  /**
   * C's {@code strtoll(text, nullptr, 0)}: an optional sign, then a hexadecimal ({@code 0x}), octal
   * (leading {@code 0}) or decimal number read up to its first other character; 0 when no digit
   * follows, and the {@code long} limit on overflow.
   */
  static long strtoll(String text) {
    int i = 0;
    boolean negative = false;
    if (i < text.length() && (text.charAt(i) == '+' || text.charAt(i) == '-')) {
      negative = text.charAt(i) == '-';
      i++;
    }
    int radix = 10;
    if (text.startsWith("0x", i) || text.startsWith("0X", i)) {
      if (i + 2 < text.length() && asciiDigit(text.charAt(i + 2), 16) >= 0) {
        radix = 16;
        i += 2;
      }
    } else if (text.startsWith("0", i)) {
      radix = 8;
    }
    java.math.BigInteger value = java.math.BigInteger.ZERO;
    for (; i < text.length() && asciiDigit(text.charAt(i), radix) >= 0; i++) {
      value =
          value
              .multiply(java.math.BigInteger.valueOf(radix))
              .add(java.math.BigInteger.valueOf(asciiDigit(text.charAt(i), radix)));
    }
    if (negative) {
      value = value.negate();
    }
    return value.bitLength() < 64 ? value.longValue() : negative ? Long.MIN_VALUE : Long.MAX_VALUE;
  }

  /** The value of an ASCII digit or letter in {@code radix}, or -1. */
  private static int asciiDigit(char c, int radix) {
    int digit =
        c >= '0' && c <= '9'
            ? c - '0'
            : c >= 'a' && c <= 'z' ? c - 'a' + 10 : c >= 'A' && c <= 'Z' ? c - 'A' + 10 : -1;
    return digit < radix ? digit : -1;
  }

  /**
   * Native {@code ExpressionUtil::canCastStatically} over the values this tranche binds: a null
   * literal, or an untyped null parameter not yet retyped.
   */
  static boolean canCastStatically(BoundExpression expression) {
    return isNullLiteral(expression)
        || expression instanceof ParameterExpression parameter
            && parameter.type().id() == LogicalTypeId.ANY;
  }

  /**
   * Native {@code ExpressionUtil::tryCombineDataType}: null literals adapt to the others; every
   * other operand, string literals included, combines by {@code tryGetMaxLogicalType}.
   */
  private static LogicalTypeId tryCombineDataType(List<BoundExpression> children) {
    LogicalTypeId combined = LogicalTypeId.ANY;
    for (BoundExpression child : children) {
      if (isNullLiteral(child)) {
        continue;
      }
      combined = CastRules.tryGetMaxLogicalType(combined, child.type().id());
      if (combined == null) {
        return null;
      }
    }
    return combined;
  }

  /**
   * Native {@code simplifyExpression}: Boolean connectives, {@code CASE}, and arithmetic
   * identities.
   */
  private BoundExpression simplify(BoundExpression expression) {
    // Earlier clauses' expressions are recognised by identity, so a scope expression is never
    // simplified again, and no simplifier returns a part of one in place of its parent.
    if (inScope(expression)) {
      return expression;
    }
    if (expression instanceof CaseExpression caseExpression) {
      return simplifyCase(caseExpression);
    }
    if (!(expression instanceof ScalarFunctionExpression function)) {
      return expression;
    }
    ExpressionType type = function.expressionType();
    if (type == ExpressionType.AND || type == ExpressionType.OR || type == ExpressionType.NOT) {
      return simplifyBoolean(function);
    }
    if (type == ExpressionType.FUNCTION) {
      if (function.overload().scalarImplementation() == ScalarImplementation.CONTAINS) {
        return simplifyEmptyNeedle(function);
      }
      return simplifyArithmetic(function);
    }
    return expression;
  }

  /**
   * {@code x CONTAINS ''}: every value contains the empty needle, beyond native, so a constant
   * empty needle is decided here, once, as {@code IS_NOT_NULL(x) OR NULL}: true for a non-null
   * {@code x} and null for a null one, as the call is. The haystack is still evaluated, so its
   * errors stay. The rewrite keeps the call's unique name, nullability, alias and rendering (as a
   * fixed rendering, not an alias, so an unaliased {@code WITH} item still fails the alias check),
   * so column names and expression identity do not change, and its null literal reuses the needle's
   * unique name, so no unique-name ID is consumed. A constant haystack folds instead, and a
   * parameter needle is never read (its empty value is tested per row).
   */
  private BoundExpression simplifyEmptyNeedle(ScalarFunctionExpression function) {
    BoundExpression haystack = function.children().get(0);
    if (!(function.children().get(1) instanceof LiteralExpression needle)
        || !(needle.value() instanceof BoundValue.StringValue text)
        || text.value().length() != 0
        || isConstant(haystack)) {
      return function;
    }
    BoundExpression notNull =
        new ScalarFunctionExpression(
            ExpressionType.IS_NOT_NULL,
            operatorOverload(ExpressionType.IS_NOT_NULL.name()),
            List.of(haystack),
            LogicalType.BOOL,
            false,
            null,
            function.span());
    BoundExpression unknown =
        new LiteralExpression(
            needle.uniqueName(), new BoundValue.NullValue(), LogicalType.BOOL, null, needle.span());
    return new ScalarFunctionExpression(
        ExpressionType.OR,
        operatorOverload(ExpressionType.OR.name()),
        List.of(notNull, unknown),
        LogicalType.BOOL,
        function.nullable(),
        function.alias(),
        function.span(),
        function.uniqueName(),
        function.renderInternal());
  }

  /**
   * Native {@code simplifyCaseExpression}: an alternative whose WHEN is a null or {@code false}
   * literal is dropped; a {@code true} literal WHEN ends the alternatives, and as the first one it
   * replaces the CASE by its THEN; with no alternative left the CASE is its ELSE.
   */
  private BoundExpression simplifyCase(CaseExpression caseExpression) {
    BoundExpression elseExpression = simplify(caseExpression.elseExpression());
    boolean changed = elseExpression != caseExpression.elseExpression();
    List<CaseExpression.Alternative> kept = new ArrayList<>();
    List<CaseExpression.Alternative> alternatives = caseExpression.alternatives();
    for (int i = 0; i < alternatives.size(); i++) {
      CaseExpression.Alternative alternative = alternatives.get(i);
      BoundExpression when = simplify(alternative.when());
      BoundExpression then = simplify(alternative.then());
      if (isNullLiteral(when) || isBoolLiteral(when, false)) {
        changed = true;
        continue;
      }
      boolean same = when == alternative.when() && then == alternative.then();
      if (isBoolLiteral(when, true)) {
        if (kept.isEmpty()) {
          return keepingAggregates(caseExpression, then);
        }
        // Later alternatives are unreachable; report a change only when some are dropped, so
        // simplifying an already simplified CASE returns the same object.
        changed |= i + 1 < alternatives.size() || !same;
        kept.add(new CaseExpression.Alternative(when, then));
        break;
      }
      changed |= !same;
      kept.add(new CaseExpression.Alternative(when, then));
    }
    if (kept.isEmpty()) {
      return keepingAggregates(caseExpression, elseExpression);
    }
    return changed
        ? keepingAggregates(
            caseExpression,
            new CaseExpression(
                caseExpression.uniqueName(),
                kept,
                elseExpression,
                caseExpression.type(),
                caseExpression.alias(),
                caseExpression.span()))
        : caseExpression;
  }

  /**
   * {@code simplified}, unless simplifying {@code original} to it would drop an aggregate: then
   * {@code original}, so {@code CASE WHEN true THEN 0 ELSE count(*) END} or {@code false AND
   * count(*) > 0} still aggregates its input to one row. Native {@code v0.22.1} drops it and
   * returns a row per input; beyond native, as upstream {@code 7896b8c5d} fixed. Scope expressions
   * are not aggregates of this clause, as for {@code aggregatesOf}.
   */
  private BoundExpression keepingAggregates(BoundExpression original, BoundExpression simplified) {
    return containsAggregate(original) && !containsAggregate(simplified) ? original : simplified;
  }

  private boolean containsAggregate(BoundExpression expression) {
    if (inScope(expression)) {
      return false;
    }
    if (expression instanceof AggregateFunctionExpression) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (containsAggregate(child)) {
        return true;
      }
    }
    return false;
  }

  /** Native {@code BinderScope::contains(const Expression&)}: identity, not equality. */
  private boolean inScope(BoundExpression expression) {
    for (BoundExpression scoped : state.scope.expressions()) {
      if (scoped == expression) {
        return true;
      }
    }
    return false;
  }

  /**
   * Native {@code simplifyBooleanExpression}: {@code NOT} of a Boolean literal folds to the
   * opposite literal and {@code NOT NOT x} to {@code x}; {@code AND} and {@code OR} drop a
   * non-dominant literal operand and collapse to a dominant one.
   */
  private BoundExpression simplifyBoolean(ScalarFunctionExpression function) {
    if (function.expressionType() == ExpressionType.NOT) {
      BoundExpression child = simplify(function.children().get(0));
      if (isBoolLiteral(child, true) || isBoolLiteral(child, false)) {
        return literal(
            new BoundValue.BooleanValue(isBoolLiteral(child, false)),
            LogicalType.BOOL,
            function.span());
      }
      if (child instanceof ScalarFunctionExpression inner
          && inner.expressionType() == ExpressionType.NOT
          && !inScope(child)) {
        return inner.children().get(0);
      }
      if (child != function.children().get(0)) {
        return bindNot(child, function.span());
      }
      return function;
    }
    boolean conjunction = function.expressionType() == ExpressionType.AND;
    BoundExpression left = simplify(function.children().get(0));
    BoundExpression right = simplify(function.children().get(1));
    // AND: false dominates and true is neutral; OR the reverse.
    boolean dominant = !conjunction;
    if (isBoolLiteral(left, dominant)) {
      return keepingAggregates(function, left);
    }
    if (isBoolLiteral(right, dominant)) {
      return keepingAggregates(function, right);
    }
    if (isBoolLiteral(left, !dominant)) {
      return right;
    }
    if (isBoolLiteral(right, !dominant)) {
      return left;
    }
    if (!conjunction && (nullComplements(left, right) || nullComplements(right, left))) {
      // Beyond native (upstream #669): x IS NULL OR x IS NOT NULL is always true.
      return literal(new BoundValue.BooleanValue(true), LogicalType.BOOL, function.span())
          .withAlias(function.alias() != null ? function.alias() : function.render());
    }
    if (left != function.children().get(0) || right != function.children().get(1)) {
      return bindBoolean(function.expressionType(), List.of(left, right), function.span());
    }
    return function;
  }

  /**
   * Whether {@code isNull} is {@code IS_NULL(e)} and {@code isNotNull} is {@code IS_NOT_NULL(e)}
   * over one {@code e} that reads a property, node, relationship or variable: reading it raises no
   * error and holds no aggregate, so the pair can fold without dropping either.
   */
  private static boolean nullComplements(BoundExpression isNull, BoundExpression isNotNull) {
    if (!(isNull instanceof ScalarFunctionExpression first
        && first.expressionType() == ExpressionType.IS_NULL
        && isNotNull instanceof ScalarFunctionExpression second
        && second.expressionType() == ExpressionType.IS_NOT_NULL)) {
      return false;
    }
    BoundExpression operand = first.children().get(0);
    return operand.uniqueName().equals(second.children().get(0).uniqueName())
        && (operand instanceof PropertyExpression
            || operand instanceof NodeExpression
            || operand instanceof RelExpression
            || operand instanceof VariableExpression);
  }

  /**
   * Native {@code simplifyArithmeticExpression}: {@code x+0}, {@code 0+x}, {@code x-0} with an
   * integral zero, and {@code x*1}, {@code 1*x}, {@code x/1} with a numeric one, return the other
   * operand when its type is the result type and it is not a scope expression. The survivor keeps
   * the arithmetic's rendering as its alias, so the column name does not change.
   */
  private BoundExpression simplifyArithmetic(ScalarFunctionExpression function) {
    if (function.children().size() != 2) {
      return function;
    }
    String name = function.overload().name();
    BoundExpression left = function.children().get(0);
    BoundExpression right = function.children().get(1);
    BoundExpression survivor =
        switch (name) {
          case "+" ->
              isIntegralLiteral(right, 0) ? left : isIntegralLiteral(left, 0) ? right : null;
          case "-" -> isIntegralLiteral(right, 0) ? left : null;
          case "*" ->
              isIntegralLiteral(right, 1) ? left : isIntegralLiteral(left, 1) ? right : null;
          case "/" -> isIntegralLiteral(right, 1) ? left : null;
          default -> null;
        };
    if (survivor == null || !function.type().equals(survivor.type()) || inScope(survivor)) {
      return function;
    }
    if (survivor.alias() != null) {
      return survivor;
    }
    return survivor.withAlias(function.alias() != null ? function.alias() : function.render());
  }

  /**
   * Native {@code isIntegralZeroLiteral} ({@code value} 0) and {@code isNumericOneLiteral} ({@code
   * value} 1) over the literals this tranche binds: a non-null integer, {@code INT128} or {@code
   * UINT128} literal equal to {@code value}, and for 1 also a {@code FLOAT} or {@code DOUBLE}
   * literal equal to 1.
   */
  private static boolean isIntegralLiteral(BoundExpression expression, long value) {
    if (!(expression instanceof LiteralExpression literal)) {
      return false;
    }
    return switch (literal.value()) {
      case BoundValue.IntegerValue int64 -> int64.value() == value;
      case BoundValue.Int128Value int128 -> int128.low() == value && int128.high() == 0;
      case BoundValue.Uint128Value uint128 -> uint128.low() == value && uint128.high() == 0;
      case BoundValue.DoubleValue floating -> value == 1 && floating.value() == 1.0;
      case BoundValue.FloatValue floating -> value == 1 && floating.value() == 1.0f;
      // Native excludes decimals: their scaled form makes the check scale-dependent.
      case BoundValue.DecimalValue _,
          BoundValue.NullValue _,
          BoundValue.BooleanValue _,
          BoundValue.StringValue _,
          BoundValue.DateValue _,
          BoundValue.TimestampValue _,
          BoundValue.IntervalValue _,
          BoundValue.BlobValue _,
          BoundValue.UuidValue _,
          BoundValue.StringListValue _,
          BoundValue.ListValue _ ->
          false;
    };
  }

  /** Native {@code ConstantExpressionVisitor::needFold}. */
  private static boolean needsFold(BoundExpression expression) {
    return !(expression instanceof LiteralExpression) && isConstant(expression);
  }

  /**
   * Native {@code ConstantExpressionVisitor::isConstant}: literals, and functions whose children
   * all are; a lambda is never constant, so neither is a list lambda function.
   */
  static boolean isConstant(BoundExpression expression) {
    return switch (expression) {
      case LiteralExpression ignored -> true;
      // Native ConstantExpressionVisitor never folds over a parameter.
      case ParameterExpression ignored -> false;
      // A plugin function is never folded: it runs only through its plugin kernel.
      case ScalarFunctionExpression function ->
          !(function.overload().implementation() instanceof ScalarDefinition)
              && function.children().stream().allMatch(ExpressionBinder::isConstant);
      case CaseExpression caseExpression ->
          caseExpression.children().stream().allMatch(ExpressionBinder::isConstant);
      case NodeExpression _,
          RelExpression _,
          PathExpression _,
          PropertyExpression _,
          AggregateFunctionExpression _,
          VariableExpression _,
          LambdaExpression _,
          SubqueryExpression _ ->
          false;
    };
  }

  /**
   * Whether a constant evaluates through the execution engine: it involves a nested value (a list,
   * struct, map, or union function or a nested-typed node) or a string function.
   */
  private static boolean involvesLists(BoundExpression expression) {
    if (isNested(expression.type())
        || (expression instanceof ScalarFunctionExpression function
            && (function.overload().scalarImplementation().isList()
                || function.overload().scalarImplementation().isNested()
                || function.overload().scalarImplementation().isText()))) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (involvesLists(child)) {
        return true;
      }
    }
    return false;
  }

  /** {@code expression} folded to a literal when it is constant, as a bound call would be. */
  BoundExpression foldIfConstant(BoundExpression expression) {
    return isConstant(expression) ? fold(expression) : expression;
  }

  /**
   * Native {@code foldExpression}: a fresh literal keeping the original rendering as alias. A
   * constant involving list values evaluates through the execution engine; when its value is a
   * list, which has no literal form here, the expression stays as bound but still consumes the
   * folded literal's unique-name ID, so later unique names match native.
   */
  private BoundExpression fold(BoundExpression expression) {
    BoundValue value;
    if (involvesLists(expression)) {
      try {
        value = state.constantEvaluator.evaluate(expression, state.constants);
      } catch (FunctionValueException e) {
        throw new BinderException(e.nativeMessage(), expression.span());
      }
      if (value == null) {
        state.uniqueName(expression.render());
        return expression;
      }
    } else {
      value = ConstantFolder.evaluate(expression);
    }
    String alias = expression.alias() != null ? expression.alias() : expression.render();
    return literal(value, expression.type(), expression.span()).withAlias(alias);
  }

  /**
   * A STRING constant converted to the timestamp {@code type} by native's parser, with the UTC
   * offset applied for every type ({@code TIMESTAMP} beyond native).
   */
  static BoundValue.TimestampValue parseTimestamp(
      LogicalTypeId type, BoundValue.StringValue value, SourceSpan span) {
    try {
      return new BoundValue.TimestampValue(
          type, TimestampText.parse(type, value.value().copyBytes()));
    } catch (FunctionValueException e) {
      throw new BinderException(e.nativeMessage(), span);
    }
  }

  /** A STRING constant converted to {@code INTERVAL} by native's parser. */
  static BoundValue.IntervalValue parseInterval(BoundValue.StringValue value, SourceSpan span) {
    try {
      IntervalText.Parsed parsed = IntervalText.parse(value.value().copyBytes());
      return new BoundValue.IntervalValue(parsed.months(), parsed.days(), parsed.micros());
    } catch (FunctionValueException e) {
      throw new BinderException(e.nativeMessage(), span);
    }
  }

  static BoundValue.DateValue parseDate(BoundValue.StringValue value, SourceSpan span) {
    try {
      return new BoundValue.DateValue(DateParser.parse(value.value().copyBytes()));
    } catch (FunctionValueException e) {
      throw new BinderException(e.nativeMessage(), span);
    }
  }

  /**
   * Native {@code rewritePrimaryKeyToInternalID} ({@code bind_function_expression.cpp} at {@code
   * v0.22.1}): the primary key of a single-table native node counts like its internal ID, because
   * it is unique, never null, and null exactly when the node is unbound. The copy keeps the key's
   * text as its alias, so the aggregate still renders as {@code COUNT(p.ID)}; its unique name is
   * the internal ID's. Returns {@code null} when the rule does not apply.
   */
  private BoundExpression primaryKeyAsInternalId(BoundExpression child) {
    if (!(child instanceof PropertyExpression property)
        || !state.scope.contains(property.rawVariableName())
        || !(state.scope.get(property.rawVariableName()) instanceof NodeExpression node)
        || !node.uniqueName().equals(property.variableUniqueName())) {
      return null;
    }
    BoundExpression internalId = primaryKeyAsInternalId(property, node);
    if (internalId == null) {
      state.countedNodeProperties.add(child);
    }
    return internalId;
  }

  /**
   * The rewrite of {@link #primaryKeyAsInternalId(BoundExpression)} for {@code property} read on
   * {@code node}: also applied after label pruning, which can narrow {@code node} to one table.
   */
  static BoundExpression primaryKeyAsInternalId(PropertyExpression property, NodeExpression node) {
    if (property.infos().size() != 1
        || !property.infos().getFirst().primaryKey()
        || !node.uniqueName().equals(property.variableUniqueName())
        || node.entries().size() != 1) {
      return null;
    }
    CatalogEntry entry = node.entries().getFirst();
    if (entry.oid().value() != property.infos().getFirst().tableId()
        || !(entry.payload() instanceof CatalogEntry.NodeTablePayload payload)
        || payload.storageFormatCode() != 0
        || !payload.storage().isEmpty()) {
      return null;
    }
    return node.internalId().at(property.span()).withAlias(property.render());
  }

  BoundExpression internalId(BoundExpression pattern) {
    PropertyExpression id =
        pattern instanceof NodeExpression node
            ? node.internalId()
            : ((RelExpression) pattern).internalId();
    return id.at(pattern.span());
  }

  void requireBenchmarkType(BoundExpression expression, String operation) {
    if (expression.type().id().support() != TypeSupport.QUERY) {
      UnsupportedTypes.reject(
          operation + " over " + expression.type() + ": " + expression.render());
    }
  }

  private FunctionOverload operatorOverload(String name) {
    return state.registry.lookup(name).orElseThrow().overloads().get(0);
  }

  private static boolean nullable(FunctionOverload overload, List<BoundExpression> children) {
    if (overload.nullRule() != NullRule.PROPAGATE
        && overload.nullRule() != NullRule.THREE_VALUED_AND
        && overload.nullRule() != NullRule.THREE_VALUED_OR) {
      return false;
    }
    return children.stream().anyMatch(BoundExpression::nullable);
  }

  /**
   * Native {@code isNodePattern || isRelPattern}: a node or fixed relationship pattern; a recursive
   * relationship's type is {@code RECURSIVE_REL}, so it is not one.
   */
  static boolean isPattern(BoundExpression expression) {
    return expression instanceof NodeExpression
        || expression instanceof RelExpression rel && !rel.isRecursive();
  }

  static boolean isNullLiteral(BoundExpression expression) {
    return expression instanceof LiteralExpression literal && literal.isNull();
  }

  private static boolean isBoolLiteral(BoundExpression expression, boolean value) {
    return expression instanceof LiteralExpression literal
        && literal.type().equals(LogicalType.BOOL)
        && literal.value() instanceof BoundValue.BooleanValue bool
        && bool.value() == value;
  }

  private static List<LogicalTypeId> types(List<BoundExpression> expressions) {
    return expressions.stream().map(expression -> expression.type().id()).toList();
  }

  private static String renderCall(ExpressionType type, List<BoundExpression> children) {
    return type + "(" + BoundExpression.renderAll(children) + ")";
  }

  /** Native {@code StringUtils::getUpper}: ASCII letters only. */
  static String upper(String name) {
    StringBuilder out = new StringBuilder(name.length());
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      out.append(c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c);
    }
    return out.toString();
  }
}
