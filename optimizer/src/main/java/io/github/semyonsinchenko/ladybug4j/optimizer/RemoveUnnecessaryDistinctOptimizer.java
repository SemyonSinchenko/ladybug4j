package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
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
 * Native {@code RemoveUnnecessaryDistinctOptimizer}, before factorization: a distinct whose every
 * key is a primary key or an internal ID, over a chain of non-multiplying single-child operators
 * (projection, filter, multiplicity reducer, limit, node-label filter) ending at a node scan,
 * already sees each key once and is bypassed. It runs on the flatten-free plan, so the following
 * factorization places no flatten for a removed distinct.
 *
 * <p>Divergence from native: a primary key is unique only within one table, so the rule accepts a
 * primary-key key only when the scan covers a single table. Native {@code isPrimaryKey} accepts a
 * property that is the primary key of every bound table, which keeps colliding values of a
 * multi-table scan such as {@code MATCH (n) RETURN DISTINCT n.ID}. Internal IDs are unique across
 * tables.
 */
final class RemoveUnnecessaryDistinctOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "RemoveUnnecessaryDistinctOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    LogicalOperator result =
        PlanRewrites.transformUp(
            root,
            operator -> {
              if (!(operator instanceof Distinct distinct)) {
                return operator;
              }
              ScanNodeTable scan = scanBelowNonMultiplyingChain(distinct.child());
              if (scan == null) {
                return operator;
              }
              for (BoundExpression key : distinct.keys()) {
                if (!(key instanceof PropertyExpression property)
                    || !(property.isInternalId() || primaryKeyOfOneTable(property, scan))) {
                  return operator;
                }
              }
              context.reason(
                  Describe.operator(distinct) + ": keys are unique over a scan; removed");
              return distinct.child();
            });
    return result;
  }

  private static boolean primaryKeyOfOneTable(PropertyExpression property, ScanNodeTable scan) {
    if (scan.tableIds().size() != 1) {
      return false;
    }
    for (PropertyInfo info : property.infos()) {
      if (!info.primaryKey()) {
        return false;
      }
    }
    return true;
  }

  /** The scan ending native {@code isChildMultiplicityOne}'s chain, or {@code null}. */
  private static ScanNodeTable scanBelowNonMultiplyingChain(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (true) {
      switch (current) {
        case ScanNodeTable scan -> {
          return scan;
        }
        case Projection ignored -> current = current.children().getFirst();
        case Filter ignored -> current = current.children().getFirst();
        case MultiplicityReducer ignored -> current = current.children().getFirst();
        case Limit ignored -> current = current.children().getFirst();
        case NodeLabelFilter ignored -> current = current.children().getFirst();
        case Extend _,
            LogicalOperator.Unwind _,
            RecursiveExtend _,
            PathPropertyProbe _,
            Flatten _,
            Aggregate _,
            Distinct _,
            OrderBy _,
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
            EmptyResult _ -> {
          return null;
        }
      }
    }
  }
}
