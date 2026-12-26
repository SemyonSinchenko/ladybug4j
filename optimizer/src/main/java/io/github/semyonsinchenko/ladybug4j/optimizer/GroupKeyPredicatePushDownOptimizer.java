package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.PredicateForms;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Native {@code GroupKeyPredicatePushDownOptimizer}: bottom-up, a filter above zero or more
 * projections above an aggregate with grouping keys moves every conjunct that reads only grouping
 * keys and calls no random function below the aggregate, as deep as the operators between let it;
 * the other conjuncts stay above as filters. A keyless aggregate emits one row even for an empty
 * input, so it receives nothing. Filter pushdown, which runs later, moves the conjuncts further.
 */
final class GroupKeyPredicatePushDownOptimizer implements OptimizerRule {

  /** Native {@code ExpressionVisitor::isRandom} function names. */
  private static final Set<String> RANDOM_FUNCTIONS = Set.of("RAND", "GEN_RANDOM_UUID");

  @Override
  public String name() {
    return "GroupKeyPredicatePushDownOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root, operator -> operator instanceof Filter filter ? rewrite(filter, context) : operator);
  }

  private static LogicalOperator rewrite(Filter filter, RuleContext context) {
    Aggregate aggregate = aggregateThroughProjections(filter.child());
    if (aggregate == null || aggregate.keys().isEmpty()) {
      return filter;
    }
    Set<String> keyNames = new HashSet<>();
    for (BoundExpression key : aggregate.keys()) {
      keyNames.add(key.uniqueName());
    }
    for (BoundExpression payload : aggregate.payloads()) {
      keyNames.add(payload.uniqueName());
    }
    List<BoundExpression> toPush = new ArrayList<>();
    List<BoundExpression> toKeep = new ArrayList<>();
    for (BoundExpression conjunct : PredicateForms.conjuncts(filter.predicate())) {
      if (!containsRandomFunction(conjunct) && composedFromKeys(conjunct, keyNames)) {
        toPush.add(conjunct);
      } else {
        toKeep.add(conjunct);
      }
    }
    if (toPush.isEmpty()) {
      return filter;
    }
    LogicalOperator aggregateChild = aggregate.child();
    for (BoundExpression conjunct : toPush) {
      aggregateChild = push(aggregateChild, conjunct);
    }
    LogicalOperator result = replaceAggregateChild(filter.child(), aggregateChild);
    for (BoundExpression conjunct : toKeep) {
      result = new Filter(conjunct, result);
    }
    context.reason(
        Describe.operator(filter)
            + ": "
            + toPush.size()
            + " grouping-key conjunct(s) moved below the aggregate");
    return result;
  }

  /** Native {@code findAggregateThroughProjections}. */
  private static Aggregate aggregateThroughProjections(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current instanceof Projection projection) {
      current = projection.child();
    }
    return current instanceof Aggregate aggregate ? aggregate : null;
  }

  /** The projections down to the aggregate, rebuilt over the aggregate with {@code child}. */
  private static LogicalOperator replaceAggregateChild(
      LogicalOperator operator, LogicalOperator child) {
    if (operator instanceof Aggregate aggregate) {
      return PlanRewrites.replaceChild(aggregate, 0, child);
    }
    return PlanRewrites.replaceChild(
        operator, 0, replaceAggregateChild(operator.children().getFirst(), child));
  }

  /**
   * Native {@code isComposedFromGroupKeys}. A key's unique name is checked first: an aggregate
   * projected by an earlier part is an ordinary grouping key here.
   */
  private static boolean composedFromKeys(BoundExpression expression, Set<String> keyNames) {
    if (keyNames.contains(expression.uniqueName())) {
      return true;
    }
    if (expression instanceof LiteralExpression
        || expression instanceof BoundExpression.ParameterExpression) {
      return true;
    }
    if (expression instanceof AggregateFunctionExpression) {
      return false;
    }
    List<BoundExpression> children = expression.children();
    if (children.isEmpty()) {
      return false;
    }
    for (BoundExpression child : children) {
      if (!composedFromKeys(child, keyNames)) {
        return false;
      }
    }
    return true;
  }

  private static boolean containsRandomFunction(BoundExpression expression) {
    if (expression instanceof ScalarFunctionExpression function
        && RANDOM_FUNCTIONS.contains(function.overload().name())) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (containsRandomFunction(child)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Native {@code pushPredicate}: through projections, filters, label filters and regular
   * accumulates whose input can evaluate the conjunct, and into the one side of an inner hash join
   * (or the probe of a left join) that can; otherwise a filter directly above.
   */
  private static LogicalOperator push(LogicalOperator operator, BoundExpression conjunct) {
    if (operator instanceof Projection
        || operator instanceof Filter
        || operator instanceof NodeLabelFilter) {
      if (operator.children().getFirst().schema().evaluable(conjunct)) {
        return PlanRewrites.replaceChild(
            operator, 0, push(operator.children().getFirst(), conjunct));
      }
    } else if (operator instanceof Accumulate accumulate) {
      if (accumulate.accumulateType() == AccumulateType.REGULAR
          && accumulate.child().schema().evaluable(conjunct)) {
        return PlanRewrites.replaceChild(accumulate, 0, push(accumulate.child(), conjunct));
      }
    } else if (operator instanceof HashJoin join) {
      boolean inProbe = join.probe().schema().evaluable(conjunct);
      boolean inBuild = join.build().schema().evaluable(conjunct);
      if (inProbe
          && !inBuild
          && (join.joinType() == JoinType.INNER || join.joinType() == JoinType.LEFT)) {
        return PlanRewrites.replaceChild(join, 0, push(join.probe(), conjunct));
      }
      if (!inProbe && inBuild && join.joinType() == JoinType.INNER) {
        return PlanRewrites.replaceChild(join, 1, push(join.build(), conjunct));
      }
    }
    return new Filter(conjunct, operator);
  }
}
