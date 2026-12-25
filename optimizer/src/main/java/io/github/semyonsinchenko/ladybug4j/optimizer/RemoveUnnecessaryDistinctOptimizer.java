package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.TableFunctionCall;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;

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
