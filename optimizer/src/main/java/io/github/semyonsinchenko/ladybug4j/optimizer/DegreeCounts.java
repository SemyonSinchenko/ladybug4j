package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.DegreeCountCandidate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The built-in opt-in rule that lets an extension below an aggregate read each bound node's degree
 * from list lengths instead of decoding its neighbours, when nothing reads the neighbour or the
 * relationship: the aggregate's keys, payloads and arguments, and every projection and filter
 * between it and the extension, read bound-side values only, and the extension carries no property
 * or pushed predicate. Such a query, a neighbour count grouped by the bound node or its properties
 * such as {@code RETURN p.id, count(*)}, needs only how many neighbours each bound node has; the
 * marked extension emits one batch per bound node with that many as its multiplicity, which the
 * aggregate applies to every aggregate as it applies any batch multiplicity. Between the aggregate
 * and the extension only projections and filters are looked through.
 */
final class DegreeCounts implements OptimizerRule {

  @Override
  public String name() {
    return "DegreeCounts";
  }

  @Override
  public Placement placement() {
    return Placement.before("FactorizationRewriter");
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, context);
  }

  private static LogicalOperator mark(LogicalOperator operator, RuleContext context) {
    if (operator instanceof Aggregate aggregate) {
      Set<String> read = new HashSet<>();
      collect(aggregate.keys(), read);
      collect(aggregate.payloads(), read);
      collect(aggregate.aggregates(), read);
      return aggregate.withChildren(List.of(below(aggregate.child(), read, context)));
    }
    return withChildren(operator, context);
  }

  /**
   * {@code operator}, a descendant of an aggregate reached through projections and filters whose
   * expressions read the variables {@code read}, with its extension marked when it reads neither of
   * the extension's neighbour and relationship.
   */
  private static LogicalOperator below(
      LogicalOperator operator, Set<String> read, RuleContext context) {
    if (operator instanceof LogicalOperator.Projection projection) {
      Set<String> more = new HashSet<>(read);
      collect(projection.expressions(), more);
      return projection.withChildren(List.of(below(projection.child(), more, context)));
    }
    if (operator instanceof LogicalOperator.Filter filter) {
      Set<String> more = new HashSet<>(read);
      collect(filter.predicate(), more);
      return filter.withChildren(List.of(below(filter.child(), more, context)));
    }
    if (operator instanceof Extend extend && countsDegrees(extend, read)) {
      context.reason(Describe.operator(extend) + ": degree count");
      List<PhysicalAlternative> alternatives = new ArrayList<>(extend.alternatives());
      alternatives.add(new DegreeCountCandidate());
      return new Extend(
          extend.boundNode(),
          extend.nbrNode(),
          extend.rel(),
          extend.direction(),
          extend.extendFromSource(),
          extend.properties(),
          extend.pushedPredicates(),
          mark(extend.child(), context),
          alternatives,
          null);
    }
    return mark(operator, context);
  }

  /**
   * Whether {@code extend} reads nothing of its neighbour or relationship and nothing above does.
   */
  private static boolean countsDegrees(Extend extend, Set<String> read) {
    return extend.properties().isEmpty()
        && extend.pushedPredicates().isEmpty()
        && !read.contains(extend.nbrNode().uniqueName())
        && !read.contains(extend.rel().uniqueName())
        && extend.alternatives().stream().noneMatch(DegreeCountCandidate.class::isInstance);
  }

  private static LogicalOperator withChildren(LogicalOperator operator, RuleContext context) {
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      children.add(mark(child, context));
    }
    return operator.withChildren(children);
  }

  private static void collect(List<? extends BoundExpression> expressions, Set<String> out) {
    for (BoundExpression expression : expressions) {
      collect(expression, out);
    }
  }

  /** The node, relationship and path variables {@code expression} reads, into {@code out}. */
  private static void collect(BoundExpression expression, Set<String> out) {
    if (expression instanceof PropertyExpression property) {
      out.add(property.variableUniqueName());
    } else if (expression instanceof NodeExpression node) {
      out.add(node.uniqueName());
    } else if (expression instanceof RelExpression rel) {
      out.add(rel.uniqueName());
    } else if (expression instanceof PathExpression path) {
      out.add(path.uniqueName());
    } else {
      for (BoundExpression child : expression.children()) {
        collect(child, out);
      }
    }
  }
}
