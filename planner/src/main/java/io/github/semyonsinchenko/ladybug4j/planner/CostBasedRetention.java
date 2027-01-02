package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code SubgraphPlans::addPlan}: one plan per factorization key, replaced only by a
 * strictly cheaper plan, so ties keep the first offered plan. Once more than {@link
 * CanonicalRetention#MAX_NUM_PLANS} plans are kept, a candidate with a new key is rejected as
 * truncation; a strictly cheaper plan for a kept key still replaces it, where native rejects it
 * too, so native's kept plan depends on the order of offers. The model is called exactly once per
 * offered candidate.
 *
 * <p>With a tie order, a plan of equal cost replaces the kept plan of its key when the order puts
 * it first, so the kept plan no longer depends on the order of offers (truncation still does).
 */
public final class CostBasedRetention implements SubgraphPlanRetention {

  private final PlanCostModel model;

  /** Breaks cost ties, or {@code null} to keep the first offered plan. */
  private final Comparator<LogicalOperator> ties;

  public CostBasedRetention(PlanCostModel model) {
    this(model, null);
  }

  /** Retention whose cost ties {@code ties} breaks; {@code null} keeps the first offered plan. */
  public CostBasedRetention(PlanCostModel model, Comparator<LogicalOperator> ties) {
    this.model = Objects.requireNonNull(model, "model");
    this.ties = ties;
  }

  @Override
  public boolean offer(RetainedPlans retained, Candidate candidate) {
    long cost = model.cost(candidate.plan());
    if (cost < 0) {
      throw new PlannerInvariantException("negative plan cost " + cost);
    }
    int index = retained.indexOfKey(candidate.factorizationKey());
    if (index < 0) {
      if (retained.size() > CanonicalRetention.MAX_NUM_PLANS) {
        return false;
      }
      retained.add(candidate, cost);
    } else if (cost < retained.cost(index)
        || (ties != null
            && cost == retained.cost(index)
            && ties.compare(candidate.plan(), retained.plans().get(index)) < 0)) {
      retained.replace(index, candidate, cost);
    }
    return true;
  }

  /** Cost-based enumeration offers only native transitions, as native's DP does. */
  @Override
  public boolean seedsReferencePlan() {
    return false;
  }

  @Override
  public Optional<Comparator<LogicalOperator>> tieOrder() {
    return Optional.ofNullable(ties);
  }
}
