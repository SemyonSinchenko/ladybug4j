package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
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
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * The one per-operator table of the groups each operator needs flat in each child. The planner
 * places flattens with it, {@link Factorization#reconstruct} re-inserts them with it, and {@link
 * PlanValidator} checks flatness with it, so {@code reconstruct(strip(p))} equals every
 * planner-produced {@code p}.
 */
public final class FlattenRules {

  private FlattenRules() {}

  /**
   * The still-unflat groups of {@code childSchema} that {@code operator} needs flat in child {@code
   * childIndex}. For a projection this is every group some expression would flatten against {@code
   * childSchema} as given; {@link #flattenProjectionInput} applies the rule expression by
   * expression.
   */
  public static SortedSet<Integer> childFlattens(
      LogicalOperator operator, int childIndex, Schema childSchema) {
    return switch (operator) {
      case Filter filter -> OperatorSchemas.filterFlattens(childSchema, filter.predicate());
      case Projection projection -> {
        SortedSet<Integer> result = new TreeSet<>();
        for (BoundExpression expression : projection.expressions()) {
          result.addAll(OperatorSchemas.projectionFlattens(childSchema, expression));
        }
        yield result;
      }
      case Aggregate aggregate ->
          OperatorSchemas.aggregateFlattens(
              childSchema,
              keysAndPayloads(aggregate.keys(), aggregate.payloads()),
              aggregate.aggregates());
      case Distinct distinct ->
          OperatorSchemas.distinctFlattens(
              childSchema, keysAndPayloads(distinct.keys(), distinct.payloads()));
      case OrderBy orderBy -> OperatorSchemas.orderByFlattens(childSchema, orderBy.keys());
      case Limit ignored -> OperatorSchemas.limitFlattens(childSchema);
      case Extend extend ->
          OperatorSchemas.extendFlattens(childSchema, extend.boundNode(), extend.alternatives());
      case HashJoin join ->
          childIndex == 0
              ? OperatorSchemas.hashJoinProbeFlattens(childSchema, join)
              : OperatorSchemas.hashJoinBuildFlattens(childSchema, join);
      case Intersect intersect ->
          OperatorSchemas.keyGroupFlattens(
              childSchema,
              childIndex == 0
                  ? intersect.keyNodeIds()
                  : List.of(intersect.keyNodeIds().get(childIndex - 1)));
      case QueryPrimaryKeyLookup lookup ->
          OperatorSchemas.queryPrimaryKeyLookupFlattens(childSchema, lookup.key());
      // Native LogicalUnwind::getGroupsPosToFlatten: FlattenAll over the list expression.
      case LogicalOperator.Unwind unwind ->
          GroupDependencyAnalyzer.flattenAll(childSchema, List.of(unwind.in()));
      // Native LogicalAccumulate::getGroupPositionsToFlatten: FlattenAll over its flat expressions.
      case Accumulate accumulate ->
          GroupDependencyAnalyzer.flattenAll(childSchema, accumulate.flatExpressions());
      case ScanNodeTable _,
          NodeLabelFilter _,
          Flatten _,
          MultiplicityReducer _,
          LogicalOperator.Union _,
          CrossProduct _,
          RecursiveExtend _,
          PathPropertyProbe _,
          SemiMasker _,
          CountRelTable _,
          CountExtendChain _,
          CountAntiEdgeChain _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ ->
          new TreeSet<>();
    };
  }

  /**
   * {@code operator} with each child flattened as its rule requires, probe rules before build
   * rules. Returns {@code operator} itself when nothing needs flattening.
   */
  public static LogicalOperator flattenChildren(LogicalOperator operator) {
    List<LogicalOperator> children = operator.children();
    List<LogicalOperator> flattened = new ArrayList<>(children.size());
    for (int i = 0; i < children.size(); i++) {
      LogicalOperator child = children.get(i);
      flattened.add(
          operator instanceof Projection projection
              ? flattenProjectionInput(child, projection.expressions())
              : flattens(child, childFlattens(operator, i, child.schema())));
    }
    return operator.withChildren(flattened);
  }

  /** Native {@code appendProjection}: FlattenAllButOne one expression at a time. */
  static LogicalOperator flattenProjectionInput(
      LogicalOperator child, List<BoundExpression> expressions) {
    LogicalOperator result = child;
    for (BoundExpression expression : expressions) {
      result = flattens(result, OperatorSchemas.projectionFlattens(result.schema(), expression));
    }
    return result;
  }

  /** One {@link Flatten} per still-unflat group, in ascending group order. */
  public static LogicalOperator flattens(LogicalOperator plan, SortedSet<Integer> groups) {
    LogicalOperator result = plan;
    for (int pos : groups) {
      if (!result.schema().group(pos).flat()) {
        result = new Flatten(pos, result);
      }
    }
    return result;
  }

  /** A payload is flattened with its key: it lives in the key's group. */
  private static List<BoundExpression> keysAndPayloads(
      List<BoundExpression> keys, List<BoundExpression> payloads) {
    if (payloads.isEmpty()) {
      return keys;
    }
    List<BoundExpression> result = new ArrayList<>(keys);
    result.addAll(payloads);
    return result;
  }
}
