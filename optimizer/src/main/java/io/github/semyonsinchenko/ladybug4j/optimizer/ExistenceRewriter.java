package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.ExistenceCandidate;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * Ladybug4j step after native {@code TopKOptimizer} (native {@code v0.22.1} has no existence
 * rewrite): a keyless {@code COUNT} or {@code COUNT(DISTINCT)} consumed only as {@code > 0} (the
 * planner's existence candidate) reads {@code LIMIT 1 -> MULTIPLICITY_REDUCER -> input}. When the
 * counted expression is {@code *} or non-null on every row, a count over at most one row is zero
 * exactly when the input is empty, so the result is unchanged. The proof accepts an internal ID, a
 * property that is the existing primary key of every bound table, or a binder non-null expression;
 * otherwise the rewrite declines, since the optimizer creates no {@code IS NOT NULL} filter. SIP
 * decisions were taken on the unlimited plan, as for a user {@code LIMIT}.
 */
final class ExistenceRewriter implements OptimizerRule {

  @Override
  public String name() {
    return "ExistenceRewriter";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof Aggregate aggregate) || !hasCandidate(aggregate)) {
            return operator;
          }
          if (containsRecursiveExtend(aggregate.child())) {
            context.reason(
                Describe.operator(aggregate)
                    + ": existence rewrite declined, the input contains a recursive extend");
            return operator;
          }
          AggregateFunctionExpression count = aggregate.aggregates().getFirst();
          if (!count.children().isEmpty() && !nonNull(count.children().getFirst())) {
            context.reason(
                Describe.operator(aggregate)
                    + ": existence rewrite declined, the counted expression "
                    + count.children().getFirst().render()
                    + " may be null");
            return operator;
          }
          List<PhysicalAlternative> alternatives = new ArrayList<>();
          for (PhysicalAlternative alternative : aggregate.alternatives()) {
            if (!(alternative instanceof ExistenceCandidate)) {
              alternatives.add(alternative);
            }
          }
          LogicalOperator limited =
              new Limit(
                  OptionalLong.empty(),
                  OptionalLong.of(1),
                  new MultiplicityReducer(aggregate.child()));
          context.reason(
              Describe.operator(aggregate) + ": existence check reads LIMIT 1 of its input");
          return new Aggregate(
              aggregate.keys(),
              aggregate.payloads(),
              aggregate.aggregates(),
              limited,
              alternatives);
        });
  }

  /** Native's existence rewrite is a row-count shortcut; a recursive extend keeps its plan. */
  private static boolean containsRecursiveExtend(LogicalOperator operator) {
    if (operator instanceof RecursiveExtend) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (containsRecursiveExtend(child)) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasCandidate(Aggregate aggregate) {
    for (PhysicalAlternative alternative : aggregate.alternatives()) {
      if (alternative instanceof ExistenceCandidate) {
        return aggregate.keys().isEmpty() && aggregate.aggregates().size() == 1;
      }
    }
    return false;
  }

  /**
   * The non-null proof. Internal IDs and existing primary keys are non-null unless their variable
   * was first bound by an {@code OPTIONAL MATCH}, whose null extension nulls both.
   */
  private static boolean nonNull(BoundExpression expression) {
    if (expression instanceof PropertyExpression property) {
      if (property.optionalVariable()) {
        return false;
      }
      if (property.isInternalId()) {
        return true;
      }
      boolean everyPrimaryKey = !property.infos().isEmpty();
      for (PropertyInfo info : property.infos()) {
        everyPrimaryKey &= info.exists() && info.primaryKey();
      }
      if (everyPrimaryKey) {
        return true;
      }
    }
    return !expression.nullable();
  }
}
