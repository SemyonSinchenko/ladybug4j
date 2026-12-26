package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.WalkRows;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The built-in opt-in rule that makes plain walk extends emit each (source, destination, length)
 * once instead of once per walk, when every consumer depends on the set of its input rows only: a
 * {@code DISTINCT}, or an aggregate of only {@code DISTINCT} aggregates, {@code min} and {@code
 * max}. Between the extend and that consumer it looks only through operators that map duplicated
 * input rows to duplicated output rows of the same set: filters, projections, flattens, semi
 * maskers, plain extends, both sides of inner and left hash joins and the probe side of mark and
 * count joins (a count join's count would see build duplicates). Anything else, {@code LIMIT} and
 * {@code SKIP} included, stops the look: this is an allow list, so an operator kind added later is
 * never looked through by accident. Native emits every walk; the marked extend emits only the walk
 * counts' support, so the operators above process fewer rows and return the same result.
 */
final class DistinctRecursiveWalks implements OptimizerRule {

  @Override
  public String name() {
    return "DistinctRecursiveWalks";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("FactorizationRewriter"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, false, context);
  }

  /** {@code operator} with its walk extends marked; {@code setOnly} is the consumer's property. */
  private static LogicalOperator mark(
      LogicalOperator operator, boolean setOnly, RuleContext context) {
    return switch (operator) {
      case RecursiveExtend extend -> {
        LogicalOperator marked = extend;
        if (setOnly && extend.plainWalk() && !extend.distinctWalks()) {
          context.reason(Describe.operator(extend) + ": distinct walks");
          marked = extend.withWalkRows(WalkRows.DISTINCT);
        }
        yield withChildren(marked, false, context);
      }
      case Aggregate aggregate -> withChildren(aggregate, setOnly(aggregate.aggregates()), context);
      case LogicalOperator.Distinct distinct -> withChildren(distinct, true, context);
      case LogicalOperator.Filter _,
          LogicalOperator.Projection _,
          LogicalOperator.Flatten _,
          LogicalOperator.SemiMasker _,
          LogicalOperator.Extend _ ->
          withChildren(operator, setOnly, context);
      case HashJoin join -> {
        boolean build =
            setOnly && (join.joinType() == JoinType.INNER || join.joinType() == JoinType.LEFT);
        yield join.withChildren(
            List.of(mark(join.probe(), setOnly, context), mark(join.build(), build, context)));
      }
      case LogicalOperator.ScanNodeTable _,
          LogicalOperator.Unwind _,
          LogicalOperator.PathPropertyProbe _,
          LogicalOperator.NodeLabelFilter _,
          LogicalOperator.OrderBy _,
          LogicalOperator.MultiplicityReducer _,
          LogicalOperator.Limit _,
          LogicalOperator.Intersect _,
          LogicalOperator.Union _,
          LogicalOperator.CrossProduct _,
          LogicalOperator.Accumulate _,
          LogicalOperator.CountRelTable _,
          LogicalOperator.CountExtendChain _,
          LogicalOperator.CountAntiEdgeChain _,
          LogicalOperator.QueryPrimaryKeyLookup _,
          LogicalOperator.DummyScan _,
          LogicalOperator.TableFunctionCall _,
          LogicalOperator.ExpressionsScan _,
          LogicalOperator.EmptyResult _ ->
          withChildren(operator, false, context);
    };
  }

  private static LogicalOperator withChildren(
      LogicalOperator operator, boolean setOnly, RuleContext context) {
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      children.add(mark(child, setOnly, context));
    }
    return operator.withChildren(children);
  }

  /** Whether every aggregate depends on the set of its input only. */
  private static boolean setOnly(List<AggregateFunctionExpression> aggregates) {
    for (AggregateFunctionExpression aggregate : aggregates) {
      String name = aggregate.overload().name();
      if (!aggregate.distinct() && !name.equals("MIN") && !name.equals("MAX")) {
        return false;
      }
    }
    return true;
  }
}
