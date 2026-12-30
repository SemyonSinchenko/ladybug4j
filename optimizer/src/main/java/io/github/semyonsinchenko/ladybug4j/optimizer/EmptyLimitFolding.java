package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import java.util.List;

/**
 * Beyond native (upstream #2048): a limit of 0, with or without a skip, returns no row, so the
 * projection or distinct that ends its projection body is kept over an empty result, as a filter
 * that folds to false is replaced, and the limit and everything below that operator go: nothing of
 * the part or earlier parts runs. A limit parameter is a number at bind, so a parameter that is 0
 * folds too. Runs directly after {@code BoolFoldingOptimizer}, before limit pushdown, the top-k
 * rewrite and the distinct cap could act on the limit.
 */
final class EmptyLimitFolding implements OptimizerRule {

  @Override
  public String name() {
    return "EmptyLimitFolding";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (operator instanceof Limit limit
              && limit.limit().isPresent()
              && limit.limit().getAsLong() == 0) {
            context.reason(Describe.operator(limit) + ": limit 0; empty result");
            return bodyOverEmpty(limit);
          }
          return operator;
        });
  }

  /**
   * The projection or distinct that ends the limit's projection body, now over an empty result of
   * its input's schema, so a final part still ends in its projection; the limit itself, if no such
   * operator is found.
   */
  private static LogicalOperator bodyOverEmpty(Limit limit) {
    LogicalOperator body = limit.child();
    while (body instanceof MultiplicityReducer || body instanceof Flatten) {
      body = body.children().getFirst();
    }
    if (body instanceof Projection || body instanceof Distinct) {
      LogicalOperator input = body.children().getFirst();
      return body.withChildren(List.of(new EmptyResult(input.schema())));
    }
    return new EmptyResult(limit.schema());
  }
}
