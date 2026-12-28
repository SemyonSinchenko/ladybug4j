package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * What a logical operator reads from its input, as native {@code ProjectionPushDownOptimizer}
 * collects it. {@link #expressions} lists the expressions an operator evaluates other than a
 * projection's expressions and a hash join's keys, which callers take from those operators
 * directly.
 */
public final class OperatorReads {

  private OperatorReads() {}

  /** The expressions an operator evaluates over its input. */
  public static List<BoundExpression> expressions(LogicalOperator operator) {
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

  /**
   * Native {@code collectExpressionsInUse}: the unique names of the properties {@code expression}
   * reads, with every property and the internal ID of a node or relationship value it reads.
   */
  public static void collect(BoundExpression expression, Set<String> out) {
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
}
