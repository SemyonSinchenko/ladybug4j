package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import java.util.Arrays;

/**
 * Estimated cardinality and cost per operator ID of one plan instance, as native {@code
 * cardinality_t} and plan cost: non-negative integers, saturating at {@link Long#MAX_VALUE}. An
 * operator without an estimate reports {@code -1}. A rewrite produces a new plan without estimates;
 * estimates are never carried across positions.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public final class PlanEstimates {

  private static final long NONE = -1;

  private final long[] cardinality;
  private final long[] cost;

  private PlanEstimates(long[] cardinality, long[] cost) {
    this.cardinality = cardinality;
    this.cost = cost;
  }

  /** An empty table for {@code plan}. */
  public static Builder builder(LogicalPlan plan) {
    return new Builder(plan.operators().size());
  }

  /** The number of operator positions the table covers. */
  public int size() {
    return cardinality.length;
  }

  /**
   * Whether operator {@code id} has an estimate.
   *
   * @throws PlannerInvariantException for an ID outside the plan
   */
  public boolean has(int id) {
    return cardinality[checkId(id, cardinality.length)] != NONE;
  }

  /**
   * The estimated cardinality of operator {@code id}, or {@code -1}.
   *
   * @throws PlannerInvariantException for an ID outside the plan
   */
  public long cardinality(int id) {
    return cardinality[checkId(id, cardinality.length)];
  }

  /**
   * The estimated cost of operator {@code id}, or {@code -1}.
   *
   * @throws PlannerInvariantException for an ID outside the plan
   */
  public long cost(int id) {
    return cost[checkId(id, cost.length)];
  }

  private static int checkId(int id, int size) {
    if (id < 0 || id >= size) {
      throw new PlannerInvariantException("no operator #" + id + " in a plan of " + size);
    }
    return id;
  }

  /** Collects estimates for one plan; not thread-safe. */
  public static final class Builder {

    private final long[] cardinality;
    private final long[] cost;

    private Builder(int size) {
      cardinality = new long[size];
      cost = new long[size];
      Arrays.fill(cardinality, NONE);
      Arrays.fill(cost, NONE);
    }

    /**
     * Sets the estimate of operator {@code id}.
     *
     * @throws PlannerInvariantException for an ID outside the plan or a negative value
     */
    public Builder set(int id, long cardinality, long cost) {
      checkId(id, this.cardinality.length);
      if (cardinality < 0 || cost < 0) {
        throw new PlannerInvariantException(
            "negative estimate for operator #" + id + ": " + cardinality + ", " + cost);
      }
      this.cardinality[id] = cardinality;
      this.cost[id] = cost;
      return this;
    }

    public PlanEstimates build() {
      return new PlanEstimates(cardinality.clone(), cost.clone());
    }
  }
}
