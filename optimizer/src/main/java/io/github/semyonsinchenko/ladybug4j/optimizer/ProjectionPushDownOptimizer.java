package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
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
import io.github.semyonsinchenko.ladybug4j.planner.plan.PushedPredicate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Native {@code ProjectionPushDownOptimizer} with the divergences below. Properties a scan or
 * extension reads but no operator above it uses are dropped; native keeps scan properties, so this
 * part is a Ladybug4j divergence. As native does, a hash join's build side gets a projection that
 * drops payload properties no operator above the join uses. Node internal IDs are schema entries
 * rather than listed properties, so joins, masks, and results keep them; a listed property, a
 * relationship ID included, stays only while an operator above uses it. Like native, the properties
 * in use restart at every projection, which bounds what operators above it can read.
 */
final class ProjectionPushDownOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "ProjectionPushDownOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return prune(root, Set.of(), context);
  }

  /** {@code operator} with the properties no operator in {@code used} reads dropped below it. */
  static LogicalOperator prune(LogicalOperator operator, Set<String> used, RuleContext context) {
    return switch (operator) {
      case ScanNodeTable scan -> {
        List<PropertyExpression> kept = kept(scan.properties(), used);
        if (kept.size() == scan.properties().size()) {
          yield scan;
        }
        context.reason(Describe.operator(scan) + ": reads " + names(kept));
        yield new ScanNodeTable(
            scan.node(),
            scan.tableIds(),
            kept,
            scan.scanType(),
            scan.primaryKeyScan(),
            hints(scan.pushedPredicates(), kept),
            scan.alternatives(),
            null);
      }
      case Extend extend -> {
        List<PropertyExpression> kept = kept(extend.properties(), used);
        LogicalOperator child = prune(extend.child(), used, context);
        if (kept.size() == extend.properties().size() && child == extend.child()) {
          yield extend;
        }
        if (kept.size() != extend.properties().size()) {
          context.reason(Describe.operator(extend) + ": reads " + names(kept));
        }
        yield new Extend(
            extend.boundNode(),
            extend.nbrNode(),
            extend.rel(),
            extend.direction(),
            extend.extendFromSource(),
            kept,
            hints(extend.pushedPredicates(), kept),
            child,
            extend.alternatives(),
            null);
      }
      case Projection projection -> {
        Set<String> inUse = new HashSet<>();
        for (BoundExpression expression : projection.expressions()) {
          collect(expression, inUse);
        }
        yield projection.withChildren(List.of(prune(projection.child(), inUse, context)));
      }
      case HashJoin join -> {
        Set<String> inUse = new HashSet<>(used);
        Set<String> buildKeys = new HashSet<>(used);
        for (JoinCondition condition : join.conditions()) {
          collect(condition.probeKey(), inUse);
          collect(condition.buildKey(), inUse);
          collect(condition.buildKey(), buildKeys);
        }
        LogicalOperator probe = prune(join.probe(), inUse, context);
        LogicalOperator build = prune(join.build(), inUse, context);
        // Native projects no payload of a mark join's build side: it materializes none.
        yield join.withChildren(
            List.of(
                probe,
                join.joinType() == JoinType.MARK
                    ? build
                    : prunedPayload(join, build, buildKeys, context)));
      }
      // Native visitAccumulate leaves a non-regular accumulate alone.
      case Accumulate accumulate when accumulate.accumulateType() != AccumulateType.REGULAR ->
          operator;
      case NodeLabelFilter _,
          LogicalOperator.Unwind _,
          Flatten _,
          Filter _,
          Aggregate _,
          Distinct _,
          OrderBy _,
          MultiplicityReducer _,
          Limit _,
          RecursiveExtend _,
          PathPropertyProbe _,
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
        Set<String> inUse = new HashSet<>(used);
        for (BoundExpression expression : expressions(operator)) {
          collect(expression, inUse);
        }
        List<LogicalOperator> children = new ArrayList<>();
        for (LogicalOperator child : operator.children()) {
          children.add(prune(child, inUse, context));
        }
        yield operator.withChildren(children);
      }
    };
  }

  /**
   * The build side under a projection of its join keys and the payload used above the join, when
   * some payload property is not.
   */
  private static LogicalOperator prunedPayload(
      HashJoin join, LogicalOperator build, Set<String> used, RuleContext context) {
    List<BoundExpression> payload = build.schema().expressionsInScope();
    List<BoundExpression> kept = new ArrayList<>();
    for (BoundExpression expression : payload) {
      boolean property =
          expression instanceof PropertyExpression candidate && !candidate.isInternalId();
      if (!property || used.contains(expression.uniqueName())) {
        kept.add(expression);
      }
    }
    if (kept.size() == payload.size()) {
      return build;
    }
    context.reason(Describe.operator(join) + ": build payload projected to " + names(kept));
    return new Projection(kept, build);
  }

  /** The expressions an operator evaluates over its input. */
  private static List<BoundExpression> expressions(LogicalOperator operator) {
    List<BoundExpression> result = new ArrayList<>();
    switch (operator) {
      case Filter filter -> result.add(filter.predicate());
      case NodeLabelFilter filter -> result.add(filter.nodeId());
      case Aggregate aggregate -> {
        result.addAll(aggregate.keys());
        result.addAll(aggregate.payloads());
        result.addAll(aggregate.aggregates());
      }
      case Distinct distinct -> {
        result.addAll(distinct.keys());
        result.addAll(distinct.payloads());
      }
      case OrderBy orderBy -> result.addAll(orderBy.keys());
      case Intersect intersect -> {
        result.add(intersect.intersectNodeId());
        result.addAll(intersect.keyNodeIds());
      }
      // Native keeps the lookup's properties and collects its key and node ID.
      case QueryPrimaryKeyLookup lookup -> result.add(lookup.key());
      // Native collects the unwound list expression.
      case LogicalOperator.Unwind unwind -> result.add(unwind.in());
      // The probe reads every property of its elements' values from its build sides, and their
      // element-ID columns from the tracking extend.
      case PathPropertyProbe probe -> {
        result.add(probe.pathNodeIds());
        result.add(probe.pathRelIds());
        result.add(probe.recursive().node().internalId());
        result.add(probe.recursive().rel().internalId());
        result.addAll(probe.recursive().nodeProperties());
        result.addAll(probe.recursive().relProperties());
      }
      case ScanNodeTable _,
          Extend _,
          RecursiveExtend _,
          Flatten _,
          Projection _,
          MultiplicityReducer _,
          Limit _,
          HashJoin _,
          LogicalOperator.Union _,
          CrossProduct _,
          SemiMasker _,
          Accumulate _,
          CountRelTable _,
          CountExtendChain _,
          CountAntiEdgeChain _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ -> {}
    }
    return result;
  }

  /** Native {@code collectExpressionsInUse}: properties, and every property of a pattern. */
  private static void collect(BoundExpression expression, Set<String> out) {
    switch (expression) {
      case PropertyExpression property -> out.add(property.uniqueName());
      case NodeExpression node -> {
        for (PropertyExpression property : node.properties()) {
          out.add(property.uniqueName());
        }
        out.add(node.internalId().uniqueName());
      }
      case RelExpression rel -> {
        for (PropertyExpression property : rel.properties()) {
          out.add(property.uniqueName());
        }
        out.add(rel.internalId().uniqueName());
        if (rel.undirected() && !rel.isRecursive()) {
          out.add(rel.direction().uniqueName());
        }
      }
      case LiteralExpression _,
          BoundExpression.ParameterExpression _,
          ScalarFunctionExpression _,
          AggregateFunctionExpression _,
          BoundExpression.PathExpression _,
          BoundExpression.LambdaExpression _,
          BoundExpression.SubqueryExpression _,
          BoundExpression.VariableExpression _,
          BoundExpression.CaseExpression _ -> {
        for (BoundExpression child : expression.children()) {
          collect(child, out);
        }
      }
    }
  }

  private static List<PropertyExpression> kept(
      List<PropertyExpression> properties, Set<String> used) {
    List<PropertyExpression> result = new ArrayList<>();
    for (PropertyExpression property : properties) {
      if (used.contains(property.uniqueName())) {
        result.add(property);
      }
    }
    return result;
  }

  private static List<PushedPredicate> hints(
      List<PushedPredicate> hints, List<PropertyExpression> kept) {
    List<PushedPredicate> result = new ArrayList<>();
    for (PushedPredicate hint : hints) {
      if (kept.contains(hint.property())) {
        result.add(hint);
      }
    }
    return result;
  }

  private static String names(List<? extends BoundExpression> expressions) {
    List<String> names = new ArrayList<>();
    for (BoundExpression expression : expressions) {
      names.add(expression.render());
    }
    return names.toString();
  }
}
