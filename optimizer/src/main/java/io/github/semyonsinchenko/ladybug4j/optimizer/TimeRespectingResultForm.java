package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition;
import io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition.ResultForm;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The result form of each time-respecting extend, a Ladybug4j step after the last native rewrite.
 * An extend is marked when every operator between it and its consumer maps a set of input rows to
 * the same set of output rows whatever their multiplicities (filters, projections, flattens, the
 * probe side of inner and left hash joins), and the consumer depends on the set of its input only
 * (a {@code DISTINCT}, or an aggregate of only {@code DISTINCT} aggregates, {@code min} and {@code
 * max}). Its rows may then come once per passing state instead of once per walk ({@code
 * distinct-endpoints}), since every state carries its real endpoints and length; when nothing reads
 * the neighbour or the length, once per source ({@code distinct-sources}). Any other operator on
 * the way leaves the extend unmarked: this is an allow list, so an operator kind added later is
 * never looked through by accident.
 */
final class TimeRespectingResultForm implements OptimizerRule {

  @Override
  public String name() {
    return "TimeRespectingResultForm";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, null, context);
  }

  /**
   * {@code operator} with its time-respecting extends marked. {@code read}, when not null, holds
   * the names read between {@code operator} and a multiplicity-insensitive consumer above it.
   */
  private static LogicalOperator mark(
      LogicalOperator operator, Set<String> read, RuleContext context) {
    return switch (operator) {
      case RecursiveExtend extend -> markExtend(extend, read, context);
      case Aggregate aggregate -> {
        Set<String> consumer = null;
        if (setOnly(aggregate.aggregates())) {
          consumer = new HashSet<>();
          collectAll(aggregate.keys(), consumer);
          collectAll(aggregate.payloads(), consumer);
          collectAll(aggregate.aggregates(), consumer);
        }
        yield withChildren(aggregate, List.of(mark(aggregate.child(), consumer, context)));
      }
      case Distinct distinct -> {
        Set<String> consumer = new HashSet<>();
        collectAll(distinct.keys(), consumer);
        collectAll(distinct.payloads(), consumer);
        yield withChildren(distinct, List.of(mark(distinct.child(), consumer, context)));
      }
      case Filter filter ->
          withChildren(
              filter, List.of(mark(filter.child(), reading(read, filter.predicate()), context)));
      case Projection projection ->
          withChildren(
              projection,
              List.of(mark(projection.child(), reading(read, projection.expressions()), context)));
      case Flatten flatten -> withChildren(flatten, List.of(mark(flatten.child(), read, context)));
      case HashJoin join -> {
        Set<String> probeRead = null;
        if (read != null
            && (join.joinType() == JoinType.INNER || join.joinType() == JoinType.LEFT)) {
          probeRead = new HashSet<>(read);
          for (var condition : join.conditions()) {
            collect(condition.probeKey(), probeRead);
            collect(condition.buildKey(), probeRead);
          }
        }
        yield withChildren(
            join,
            List.of(mark(join.probe(), probeRead, context), mark(join.build(), null, context)));
      }
      case LogicalOperator.ScanNodeTable _,
          LogicalOperator.Unwind _,
          LogicalOperator.Extend _,
          LogicalOperator.PathPropertyProbe _,
          LogicalOperator.NodeLabelFilter _,
          LogicalOperator.OrderBy _,
          LogicalOperator.MultiplicityReducer _,
          LogicalOperator.Limit _,
          LogicalOperator.Intersect _,
          LogicalOperator.Union _,
          LogicalOperator.CrossProduct _,
          LogicalOperator.SemiMasker _,
          LogicalOperator.Accumulate _,
          LogicalOperator.CountRelTable _,
          LogicalOperator.CountExtendChain _,
          LogicalOperator.CountAntiEdgeChain _,
          LogicalOperator.QueryPrimaryKeyLookup _,
          LogicalOperator.DummyScan _,
          LogicalOperator.TableFunctionCall _,
          LogicalOperator.ExpressionsScan _,
          LogicalOperator.EmptyResult _ -> {
        List<LogicalOperator> children = new ArrayList<>();
        for (LogicalOperator child : operator.children()) {
          children.add(mark(child, null, context));
        }
        yield withChildren(operator, children);
      }
    };
  }

  private static LogicalOperator markExtend(
      RecursiveExtend extend, Set<String> read, RuleContext context) {
    LogicalOperator marked = extend;
    if (extend.timeRespectingApplied()) {
      TimeRespectingCondition condition = extend.timeRespecting().get();
      ResultForm form = read == null ? ResultForm.WALKS : formOf(extend, read);
      if (form != condition.form()) {
        context.reason(Describe.operator(extend) + ": result form " + form.label());
        marked = extend.withTimeRespecting(Optional.of(condition.withForm(form)));
      }
    }
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : marked.children()) {
      children.add(mark(child, null, context));
    }
    return withChildren(marked, children);
  }

  /** {@code distinct-sources} when nothing above reads the neighbour or the length. */
  private static ResultForm formOf(RecursiveExtend extend, Set<String> read) {
    NodeExpression neighbour = extend.nbrNode();
    boolean neighbourRead = read.contains(neighbour.internalId().uniqueName());
    for (PropertyExpression property : neighbour.properties()) {
      neighbourRead |= read.contains(property.uniqueName());
    }
    boolean lengthRead = read.contains(extend.recursive().length().uniqueName());
    return neighbourRead || lengthRead
        ? ResultForm.DISTINCT_ENDPOINTS
        : ResultForm.DISTINCT_SOURCES;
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

  private static Set<String> reading(Set<String> read, BoundExpression expression) {
    return reading(read, List.of(expression));
  }

  private static Set<String> reading(Set<String> read, List<BoundExpression> expressions) {
    if (read == null) {
      return null;
    }
    Set<String> extended = new HashSet<>(read);
    collectAll(expressions, extended);
    return extended;
  }

  private static void collectAll(List<? extends BoundExpression> expressions, Set<String> out) {
    for (BoundExpression expression : expressions) {
      collect(expression, out);
    }
  }

  /** The unique names of {@code expression} and every expression under it. */
  private static void collect(BoundExpression expression, Set<String> out) {
    out.add(expression.uniqueName());
    if (expression instanceof NodeExpression node) {
      out.add(node.internalId().uniqueName());
      for (PropertyExpression property : node.properties()) {
        out.add(property.uniqueName());
      }
    }
    for (BoundExpression child : expression.children()) {
      collect(child, out);
    }
  }

  private static LogicalOperator withChildren(
      LogicalOperator operator, List<LogicalOperator> children) {
    return operator.withChildren(children);
  }
}
