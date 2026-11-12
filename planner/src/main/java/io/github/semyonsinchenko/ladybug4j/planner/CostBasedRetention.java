package io.github.semyonsinchenko.ladybug4j.planner;

import java.util.Objects;

/**
 * Native {@code SubgraphPlans::addPlan}: one plan per factorization key, replaced only by a
 * strictly cheaper plan, so ties keep the first offered plan. Once more than {@link
 * CanonicalRetention#MAX_NUM_PLANS} plans are kept, every further candidate is rejected, including
 * a cheaper plan for a known key. The model is called exactly once per offered candidate.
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
    if (retained.size() > CanonicalRetention.MAX_NUM_PLANS) {
      return false;
    }
    int index = retained.indexOfKey(candidate.factorizationKey());
    if (index < 0) {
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

  /** No intersections until the processor executes them (change 147). */
  @Override
  public boolean offersIntersections() {
    return false;
  }
}
