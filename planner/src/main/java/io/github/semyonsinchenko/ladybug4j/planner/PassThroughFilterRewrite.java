package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.CaseExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Plans the predicate of a {@code WITH} that only passes rows through as part of the {@code MATCH}
 * before it, so {@code MATCH … WITH * WHERE c} join-orders with {@code c} as {@code MATCH … WHERE
 * c} does.
 *
 * <p>A part qualifies when its projection keeps every row ({@code DISTINCT}, aggregates, {@code
 * ORDER BY}, {@code SKIP} and {@code LIMIT} absent), it is not the last part, and its last reading
 * clause is a plain (not optional) {@code MATCH}: every row the {@code WITH} filters is then
 * exactly one row of that match, so filtering the match is the same as filtering the projection. A
 * conjunct moves when it cannot raise an error (the match may now evaluate it on rows its joins or
 * other conjuncts would have removed) and reads no projected item other than a variable, a
 * property, a literal or a parameter (a computed item would be evaluated twice, which a
 * non-deterministic function notices). The other conjuncts stay on the {@code WITH}.
 */
final class PassThroughFilterRewrite {

  private static final FunctionOverload AND =
      FunctionRegistry.builtIn().lookup("AND").orElseThrow().overloads().getFirst();

  private PassThroughFilterRewrite() {}

  /** {@code query} with every qualifying {@code WITH} predicate moved; the same object if none. */
  static BoundRegularQuery apply(BoundRegularQuery query) {
    List<NormalizedSingleQuery> singles = new ArrayList<>();
    boolean changed = false;
    for (NormalizedSingleQuery single : query.singleQueries()) {
      NormalizedSingleQuery rewritten = apply(single);
      changed |= rewritten != single;
      singles.add(rewritten);
    }
    if (!changed) {
      return query;
    }
    return new BoundRegularQuery(
        singles,
        query.statementResult(),
        query.dependencies(),
        query.parameterSignature(),
        query.valueDependent(),
        query.unionAll());
  }

  private static NormalizedSingleQuery apply(NormalizedSingleQuery single) {
    List<NormalizedQueryPart> parts = new ArrayList<>(single.queryParts());
    boolean changed = false;
    for (int i = 0; i < parts.size() - 1; i++) {
      NormalizedQueryPart rewritten = apply(parts.get(i));
      if (rewritten != parts.get(i)) {
        parts.set(i, rewritten);
        changed = true;
      }
    }
    return changed ? new NormalizedSingleQuery(parts, single.statementResult()) : single;
  }

  private static NormalizedQueryPart apply(NormalizedQueryPart part) {
    List<BoundReadingClause> readings = part.readingClauses();
    if (part.projectionBodyPredicate().isEmpty()
        || !keepsRows(part.projectionBody())
        || readings.isEmpty()
        || !(readings.getLast() instanceof BoundMatchClause match)
        || match.matchClauseType() != MatchClauseType.MATCH) {
      return part;
    }
    List<BoundExpression> computed = new ArrayList<>();
    for (BoundExpression item : part.projectionBody().projectionExpressions()) {
      if (!isReference(item)) {
        computed.add(item);
      }
    }
    List<BoundExpression> moved = new ArrayList<>();
    List<BoundExpression> kept = new ArrayList<>();
    for (BoundExpression conjunct :
        PropertyCollector.splitOnAnd(part.projectionBodyPredicate().get())) {
      (cannotRaise(conjunct) && !readsAny(conjunct, computed) ? moved : kept).add(conjunct);
    }
    if (moved.isEmpty()) {
      return part;
    }
    List<BoundExpression> matchConjuncts = new ArrayList<>();
    match.predicate().ifPresent(matchConjuncts::add);
    matchConjuncts.addAll(moved);
    List<BoundReadingClause> clauses = new ArrayList<>(readings);
    clauses.set(
        clauses.size() - 1,
        new BoundMatchClause(
            match.collection(),
            and(matchConjuncts),
            match.matchClauseType(),
            match.timeRespecting()));
    return new NormalizedQueryPart(clauses, part.projectionBody(), and(kept));
  }

  private static boolean keepsRows(BoundProjectionBody body) {
    return !body.distinct()
        && !body.hasAggregates()
        && body.orderByExpressions().isEmpty()
        && body.skip().isEmpty()
        && body.limit().isEmpty();
  }

  /** Whether a projected item only names a value the match already binds or a constant. */
  private static boolean isReference(BoundExpression item) {
    return switch (item) {
      case BoundExpression.NodeExpression _,
          BoundExpression.RelExpression _,
          BoundExpression.PathExpression _,
          BoundExpression.PropertyExpression _,
          BoundExpression.VariableExpression _,
          BoundExpression.LiteralExpression _,
          BoundExpression.ParameterExpression _ ->
          true;
      case ScalarFunctionExpression _,
          BoundExpression.AggregateFunctionExpression _,
          BoundExpression.LambdaExpression _,
          SubqueryExpression _,
          CaseExpression _ ->
          false;
    };
  }

  /**
   * Whether evaluating {@code expression} never raises: references and constants, functions
   * declared error-free over such children, {@code CASE} over such children, and subqueries whose
   * own predicate is such.
   */
  private static boolean cannotRaise(BoundExpression expression) {
    return switch (expression) {
      case BoundExpression.NodeExpression _,
          BoundExpression.RelExpression _,
          BoundExpression.PathExpression _,
          BoundExpression.PropertyExpression _,
          BoundExpression.VariableExpression _,
          BoundExpression.LiteralExpression _,
          BoundExpression.ParameterExpression _ ->
          true;
      case ScalarFunctionExpression function ->
          function.overload().errorBehavior() == ErrorBehavior.NEVER
              && allCannotRaise(function.children());
      case CaseExpression caseExpression -> allCannotRaise(caseExpression.children());
      case SubqueryExpression subquery ->
          subquery.predicate() == null || cannotRaise(subquery.predicate());
      case BoundExpression.AggregateFunctionExpression _, BoundExpression.LambdaExpression _ ->
          false;
    };
  }

  private static boolean allCannotRaise(List<BoundExpression> expressions) {
    for (BoundExpression expression : expressions) {
      if (!cannotRaise(expression)) {
        return false;
      }
    }
    return true;
  }

  private static boolean readsAny(BoundExpression expression, List<BoundExpression> items) {
    for (BoundExpression item : items) {
      if (expression.uniqueName().equals(item.uniqueName())) {
        return true;
      }
    }
    if (expression instanceof SubqueryExpression subquery
        && subquery.predicate() != null
        && readsAny(subquery.predicate(), items)) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (readsAny(child, items)) {
        return true;
      }
    }
    return false;
  }

  private static Optional<BoundExpression> and(List<BoundExpression> conjuncts) {
    if (conjuncts.isEmpty()) {
      return Optional.empty();
    }
    BoundExpression result = conjuncts.getFirst();
    for (int i = 1; i < conjuncts.size(); i++) {
      BoundExpression next = conjuncts.get(i);
      result =
          new ScalarFunctionExpression(
              ExpressionType.AND,
              AND,
              List.of(result, next),
              LogicalType.BOOL,
              result.nullable() || next.nullable(),
              null,
              next.span());
    }
    return Optional.of(result);
  }
}
