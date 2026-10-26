package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;

/**
 * Native {@code TopKOptimizer}: {@code LIMIT -> MULTIPLICITY_REDUCER -> [PROJECTION ->] ORDER_BY}
 * becomes the order-by carrying the skip and limit, under its projection. A skip-only limit stays.
 */
final class TopKOptimizer extends NativePass {

  @Override
  public String nativeName() {
    return "TopKOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof Limit limit)
              || limit.limit().isEmpty()
              || !(limit.child() instanceof MultiplicityReducer reducer)) {
            return operator;
          }
          LogicalOperator projectionOrOrderBy = reducer.child();
          OrderBy orderBy =
              switch (projectionOrOrderBy) {
                case OrderBy direct -> direct;
                case Projection projection when projection.child() instanceof OrderBy below ->
                    below;
                default -> null;
              };
          if (orderBy == null) {
            return operator;
          }
          OrderBy topK =
              new OrderBy(
                  orderBy.keys(),
                  orderBy.ascending(),
                  limit.skip(),
                  limit.limit(),
                  orderBy.child());
          context.reason(Describe.operator(limit) + ": folded into " + Describe.operator(topK));
          return projectionOrOrderBy == orderBy
              ? topK
              : PlanRewrites.replaceChild(projectionOrOrderBy, 0, topK);
        });
  }
}
