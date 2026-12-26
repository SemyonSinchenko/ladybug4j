package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The built-in opt-in rule that moves a top-k's boundary check below the joins of its pipeline:
 * when a top-k's first key is a property, and walking down its pipeline (through projections,
 * filters, flattens, extends, semi maskers, node label filters, and the probe side of hash joins
 * and intersections) reaches a flatten of the group that holds that property, the rule marks the
 * flatten with the key. The flatten then drops, per input batch, the rows whose key orders strictly
 * after its worker's top-k boundary, before the joins above repeat them. Every operator on the way
 * keeps or repeats a row's key, so a dropped row has no output row in the top k; ties pass, so the
 * rows and their order are those of the default sequence. Placed after {@code
 * TimeRespectingResultForm}, once the factorization rewriter has placed the flattens.
 */
final class TopKBoundaryFlatten implements OptimizerRule {

  @Override
  public String name() {
    return "TopKBoundaryFlatten";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.after("TimeRespectingResultForm"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, context);
  }

  private static LogicalOperator mark(LogicalOperator operator, RuleContext context) {
    if (operator instanceof OrderBy orderBy
        && orderBy.topK()
        && orderBy.keys().getFirst() instanceof PropertyExpression key) {
      return orderBy.withChildren(List.of(below(orderBy.child(), key, context)));
    }
    return withChildren(operator, context);
  }

  /**
   * {@code operator}, in the top-k's pipeline, with the first flatten of the key's group marked.
   */
  private static LogicalOperator below(
      LogicalOperator operator, BoundExpression key, RuleContext context) {
    if (operator instanceof Flatten flatten
        && flatten.topKBoundaryKey() == null
        && flatten.child().schema().inScope(key)
        && flatten.child().schema().groupPos(key) == flatten.groupPos()) {
      context.reason(Describe.operator(flatten) + ": top-k boundary on " + key.render());
      Flatten rebuilt = (Flatten) flatten.withChildren(List.of(mark(flatten.child(), context)));
      return rebuilt.withTopKBoundaryKey(key);
    }
    if (operator instanceof HashJoin || operator instanceof Intersect) {
      // The probe side runs in the top-k's pipeline; build sides are pipelines of their own.
      List<LogicalOperator> children = new ArrayList<>();
      children.add(below(operator.children().getFirst(), key, context));
      for (LogicalOperator build : operator.children().subList(1, operator.children().size())) {
        children.add(mark(build, context));
      }
      return operator.withChildren(children);
    }
    if (operator instanceof LogicalOperator.Projection
        || operator instanceof LogicalOperator.Filter
        || operator instanceof Flatten
        || operator instanceof LogicalOperator.Extend
        || operator instanceof LogicalOperator.SemiMasker
        || operator instanceof LogicalOperator.NodeLabelFilter) {
      return operator.withChildren(List.of(below(operator.children().getFirst(), key, context)));
    }
    return mark(operator, context);
  }

  private static LogicalOperator withChildren(LogicalOperator operator, RuleContext context) {
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      children.add(mark(child, context));
    }
    return operator.withChildren(children);
  }
}
