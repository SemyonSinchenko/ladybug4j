package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import java.util.OptionalDouble;

/**
 * The native planning estimates the join-order enumerator's primary-key lookup-join candidate reads
 * (native {@code tryPlanLookupJoin}): the statistics-free planner cannot compute them, so the
 * optimizer supplies its estimator-backed implementation. Without one, no lookup join is offered.
 */
public interface LookupJoinEstimates {

  /** Native {@code LogicalPlan::getCardinality} of a subgraph plan, at planning time. */
  long cardinality(LogicalOperator plan);

  /** Native {@code LogicalPlan::getCost} of a subgraph plan; non-negative. */
  long cost(LogicalOperator plan);

  /**
   * Native {@code getExtendFanoutUncertainty}: the worst maximum-to-average degree ratio over the
   * extension's inner relationship tables and directions, at least 1. Empty when a table or
   * direction has no degree statistics or no relationships, which makes the outer side untrusted.
   */
  OptionalDouble extendFanoutUncertainty(Extend extend);
}
