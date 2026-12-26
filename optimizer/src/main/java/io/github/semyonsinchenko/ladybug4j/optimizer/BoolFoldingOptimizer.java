package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.BooleanFolding;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;

/**
 * Native {@code BoolFoldingOptimizer} with three-valued logic: a filter whose predicate folds to
 * true is removed, and one that folds to false or null replaces its subtree with an empty result
 * keeping the subtree's schema. Only whole predicates fold; the optimizer creates no expression, so
 * a partially foldable predicate stays as it is.
 */
final class BoolFoldingOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "BoolFoldingOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof Filter filter)) {
            return operator;
          }
          return switch (BooleanFolding.fold(filter.predicate())) {
            case TRUE -> {
              context.reason(Describe.operator(filter) + ": folds to true; removed");
              yield filter.child();
            }
            case FALSE, NULL -> {
              context.reason(Describe.operator(filter) + ": folds to false or null; empty result");
              yield new EmptyResult(filter.schema());
            }
            case UNKNOWN -> filter;
          };
        });
  }
}
