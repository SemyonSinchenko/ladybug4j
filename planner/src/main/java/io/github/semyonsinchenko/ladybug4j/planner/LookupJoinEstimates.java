package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import java.util.List;
import java.util.OptionalDouble;

/**
 * The native planning estimates the join-order enumerator's primary-key lookup-join candidate
 * (native {@code tryPlanLookupJoin}) and hash-join cost gate (native {@code planInnerHashJoin})
 * read: the statistics-free planner cannot compute them, so the optimizer supplies its
 * estimator-backed implementation. Without one, no lookup join is offered and no hash join is
 * gated.
 */
public interface LookupJoinEstimates {

  /** Native {@code LogicalPlan::getCardinality} of a subgraph plan, at planning time. */
  long cardinality(LogicalOperator plan);

  /** Native {@code LogicalPlan::getCost} of a subgraph plan; non-negative. */
  long cost(LogicalOperator plan);

  /**
   * Native {@code computeHashJoinCost} of a hash-join candidate over the unflattened {@code probe}
   * and {@code build} subgraph plans, with its output estimated on them; non-negative.
   */
  long hashJoinCandidateCost(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys);

  /**
   * Native {@code getExtendFanoutUncertainty}: the worst maximum-to-average degree ratio over the
   * extension's inner relationship tables and directions, at least 1. Empty when a table or
   * direction has no degree statistics or no relationships, which makes the outer side untrusted.
   */
  OptionalDouble extendFanoutUncertainty(Extend extend);
}
