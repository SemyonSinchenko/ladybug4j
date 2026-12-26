package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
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
 * Native {@code RemoveUnnecessaryOrderByOptimizer}, after factorization: below a keyless aggregate
 * of only {@code COUNT(*)} aggregates, an order-by reached through projections, multiplicity
 * reducers, and limits does not affect the result and is removed. A fused top-k limit stays as a
 * limit over a new multiplicity reducer, because a limit cannot cut a flat row of multiplicity m.
 * Any other operator, a filter or a flatten included, stops the search, as natively. The plan is
 * then re-factorized.
 */
final class RemoveUnnecessaryOrderByOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "RemoveUnnecessaryOrderByOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    LogicalOperator result =
        PlanRewrites.transformUp(
            root,
            operator -> {
              if (!(operator instanceof Aggregate aggregate)
                  || !aggregate.keys().isEmpty()
                  || !countsRowsOnly(aggregate)) {
                return operator;
              }
              LogicalOperator child = strip(aggregate.child());
              if (child == aggregate.child()) {
                return operator;
              }
              context.reason(Describe.operator(aggregate) + ": order-by below it removed");
              return PlanRewrites.replaceChild(aggregate, 0, child);
            });
    return result == root ? root : Factorization.reconstruct(Factorization.strip(result));
  }

  /** Native {@code countsRowsOnly}: every aggregate is {@code COUNT(*)}. */
  private static boolean countsRowsOnly(Aggregate aggregate) {
    for (AggregateFunctionExpression function : aggregate.aggregates()) {
      if (!function.overload().name().equals("COUNT_STAR")) {
        return false;
      }
    }
    return true;
  }

  /** Native {@code stripOrderByBelow}. */
  private static LogicalOperator strip(LogicalOperator operator) {
    return switch (operator) {
      case OrderBy orderBy ->
          orderBy.limit().isPresent()
              ? new Limit(orderBy.skip(), orderBy.limit(), new MultiplicityReducer(orderBy.child()))
              : orderBy.child();
      case Projection ignored -> passThrough(operator);
      case MultiplicityReducer ignored -> passThrough(operator);
      case Limit ignored -> passThrough(operator);
      case ScanNodeTable _,
          Filter _,
          Extend _,
          LogicalOperator.Unwind _,
          RecursiveExtend _,
          PathPropertyProbe _,
          NodeLabelFilter _,
          Flatten _,
          Aggregate _,
          Distinct _,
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
          operator;
    };
  }

  private static LogicalOperator passThrough(LogicalOperator operator) {
    LogicalOperator child = operator.children().getFirst();
    LogicalOperator stripped = strip(child);
    return stripped == child ? operator : PlanRewrites.replaceChild(operator, 0, stripped);
  }
}
