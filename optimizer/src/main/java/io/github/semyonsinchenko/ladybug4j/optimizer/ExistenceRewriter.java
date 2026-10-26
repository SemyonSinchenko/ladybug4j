package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.ExistenceCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Ladybug4j step after native {@code TopKOptimizer} (design D6; native {@code v0.21.1} has no
 * existence rewrite): a keyless {@code COUNT} or {@code COUNT(DISTINCT)} consumed only as {@code >
 * 0} (the planner's existence candidate) reads {@code LIMIT 1 -> MULTIPLICITY_REDUCER -> input}.
 * When the counted expression is {@code *} or non-null on every row, a count over at most one row
 * is zero exactly when the input is empty, so the result is unchanged. The proof accepts an
 * internal ID, a property that is the existing primary key of every bound table, or a binder
 * non-null expression; otherwise the rewrite declines, since the optimizer creates no {@code IS NOT
 * NULL} filter. SIP decisions were taken on the unlimited plan, as for a user {@code LIMIT}.
 */
final class ExistenceRewriter implements OptimizerPass {

  @Override
  public String nativeName() {
    return "ExistenceRewriter";
  }

  @Override
  public boolean isNative() {
    return false;
  }

  @Override
  public Status status() {
    return Status.IMPLEMENTED;
  }

  @Override
  public Optional<PlanValidator.Checkpoint> checkpoint() {
    return Optional.of(PlanValidator.Checkpoint.FLATTEN_FREE);
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof Aggregate aggregate) || !hasCandidate(aggregate)) {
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
          return new Aggregate(aggregate.keys(), aggregate.aggregates(), limited, alternatives);
        });
  }

  private static boolean hasCandidate(Aggregate aggregate) {
    for (PhysicalAlternative alternative : aggregate.alternatives()) {
      if (alternative instanceof ExistenceCandidate) {
        return aggregate.keys().isEmpty() && aggregate.aggregates().size() == 1;
      }
    }
    return false;
  }

  /** The design D6 non-null proof. */
  private static boolean nonNull(BoundExpression expression) {
    if (expression instanceof PropertyExpression property) {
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
