package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import java.util.Optional;

/**
 * The rule, on by default, that gives native {@code CountRelTableOptimizer}'s basic rewrite to a
 * relationship of several tables: an untyped {@code MATCH (s)-[p]->(o) RETURN count(*)}, or {@code
 * [:A|B]}, counts each matching table's edges from its bound-side node table and sums the counts,
 * where native declines a multi-labelled relationship and enumerates every edge. Every other
 * condition of the basic rewrite holds as native states it, the constant-{@code SUM} form included;
 * a single-table relationship is left to the native pass.
 */
final class MultiTableRelCounts implements OptimizerRule {

  @Override
  public String name() {
    return "MultiTableRelCounts";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("ForeignJoinPushDownOptimizer"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof Aggregate aggregate)
              || !aggregate.keys().isEmpty()
              || aggregate.aggregates().size() != 1
              || !multiLabelled(aggregate.child())) {
            return operator;
          }
          AggregateFunctionExpression function = aggregate.aggregates().getFirst();
          String name = function.overload().name();
          boolean counts =
              !function.distinct() && (name.equals("COUNT_STAR") || name.equals("COUNT"));
          if (!counts && !ConstantSums.isConstantSum(function)) {
            return operator;
          }
          return CountRelTableOptimizer.directCount(aggregate, function, true, "", context);
        });
  }

  /** Whether the extension below projections reads a relationship of several tables. */
  private static boolean multiLabelled(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current instanceof Projection) {
      current = current.children().getFirst();
    }
    return current instanceof Extend extend && extend.rel().internalId().infos().size() > 1;
  }
}
