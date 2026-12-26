package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.TableFunctionCall;

/**
 * Native {@code TopKOptimizer}: {@code LIMIT -> MULTIPLICITY_REDUCER -> [PROJECTION ->] ORDER_BY}
 * becomes the order-by carrying the skip and limit, under its projection. A skip-only limit stays.
 */
final class TopKOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "TopKOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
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
                case ScanNodeTable _,
                    Extend _,
                    LogicalOperator.Unwind _,
                    RecursiveExtend _,
                    PathPropertyProbe _,
                    NodeLabelFilter _,
                    Flatten _,
                    Filter _,
                    Projection _,
                    Aggregate _,
                    Distinct _,
                    MultiplicityReducer _,
                    Limit _,
                    HashJoin _,
                    Intersect _,
                    LogicalOperator.Union _,
                    CrossProduct _,
                    SemiMasker _,
                    Accumulate _,
                    CountRelTable _,
                    CountExtendChain _,
                    CountAntiEdgeChain _,
                    QueryPrimaryKeyLookup _,
                    DummyScan _,
                    TableFunctionCall _,
                    ExpressionsScan _,
                    EmptyResult _ ->
                    null;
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
