package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The plans one subgraph retains, with each plan's fingerprint, factorization key, and cost in
 * parallel lists. Duplicate detection compares fingerprints and calls structural {@code equals}
 * only on a fingerprint match. Mutable and confined to one enumeration.
 */
public final class RetainedPlans {

  private final List<LogicalOperator> plans = new ArrayList<>();
  private final List<Integer> fingerprints = new ArrayList<>();
  private final List<Long> keys = new ArrayList<>();
  private final List<Long> costs = new ArrayList<>();

  /** The retained plans in retention order, as a read-only view. */
  public List<LogicalOperator> plans() {
    return Collections.unmodifiableList(plans);
  }

  public int size() {
    return plans.size();
  }

  public long factorizationKey(int index) {
    return keys.get(index);
  }

  public long cost(int index) {
    return costs.get(index);
  }

  /** The index of the plan retained for {@code factorizationKey}, or {@code -1}. */
  public int indexOfKey(long factorizationKey) {
    return keys.indexOf(factorizationKey);
  }

  /** Whether a structurally equal plan is already retained. */
  public boolean containsDuplicate(SubgraphPlanRetention.Candidate candidate) {
    for (int i = 0; i < plans.size(); i++) {
      if (fingerprints.get(i) == candidate.fingerprint() && plans.get(i).equals(candidate.plan())) {
        return true;
      }
    }
    return false;
  }

  public void add(SubgraphPlanRetention.Candidate candidate, long cost) {
    plans.add(candidate.plan());
    fingerprints.add(candidate.fingerprint());
    keys.add(candidate.factorizationKey());
    costs.add(cost);
  }

  public void replace(int index, SubgraphPlanRetention.Candidate candidate, long cost) {
    plans.set(index, candidate.plan());
    fingerprints.set(index, candidate.fingerprint());
    keys.set(index, candidate.factorizationKey());
    costs.set(index, cost);
  }
}
