package io.github.semyonsinchenko.ladybug4j.planner;

import java.util.Objects;

/**
 * Native {@code SubgraphPlans::addPlan}: one plan per factorization key, replaced only by a
 * strictly cheaper plan, so ties keep the first offered plan. Once more than {@link
 * CanonicalRetention#MAX_NUM_PLANS} plans are kept, a candidate with a new key is rejected as
 * truncation; a strictly cheaper plan for a kept key still replaces it (change 135.15, N3), where
 * native rejects it too, so native's kept plan depends on the order of offers. The model is called
 * exactly once per offered candidate.
 */
public final class CostBasedRetention implements SubgraphPlanRetention {

  private final PlanCostModel model;

  public CostBasedRetention(PlanCostModel model) {
    this.model = Objects.requireNonNull(model, "model");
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
    } else if (cost < retained.cost(index)) {
      retained.replace(index, candidate, cost);
    }
    return true;
  }

  /** Cost-based enumeration offers only native transitions, as native's DP does. */
  @Override
  public boolean seedsReferencePlan() {
    return false;
  }

  /** No intersections until the processor executes them (change 141). */
  @Override
  public boolean offersIntersections() {
    return false;
  }
}
