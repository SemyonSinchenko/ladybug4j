package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlanEstimates;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The inputs one optimization shares between its passes: the bound statement, the statistics
 * snapshot when it is usable, one {@link CardinalityEstimator.Mode#PLANNING} estimator whose
 * identity cache spans the optimization, the reason lines of the running pass, and the estimates
 * the final pass attaches.
 *
 * <p>Statistics are usable only when present and tagged with the optimized database snapshot;
 * otherwise they are reported missing or stale and every cardinality-based decision is skipped.
 *
 * <p>Its {@link RuleContext} view is what configured rules see; the planning estimator and the
 * attached estimates stay internal to the passes.
 *
 * <p>Lifetime: confined to one optimization on one thread ({@code WORKER_LOCAL}).
 */
public final class PassContext implements RuleContext {

  private final BoundStatement statement;
  private final PlannerStatistics statistics;
  private final String statisticsState;
  private final CardinalityEstimator planning;
  private final List<String> reasons = new ArrayList<>();
  private LogicalOperator estimatedRoot;
  private PlanEstimates estimates;

  private PassContext(
      BoundStatement statement, PlannerStatistics statistics, String statisticsState) {
    this.statement = statement;
    this.statistics = statistics;
    this.statisticsState = statisticsState;
    this.planning =
        statistics == null
            ? null
            : CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING);
  }

  /**
   * A context for optimizing {@code statement} against the database snapshot {@code snapshotId}.
   * Statistics tagged with another snapshot are stale and unused.
   */
  public static PassContext create(
      BoundStatement statement, Optional<PlannerStatistics> statistics, long snapshotId) {
    Objects.requireNonNull(statement, "statement");
    Objects.requireNonNull(statistics, "statistics");
    if (statistics.isEmpty()) {
      return new PassContext(statement, null, "statistics missing");
    }
    if (statistics.get().snapshotId() != snapshotId) {
      return new PassContext(
          statement,
          null,
          "statistics stale: collected for snapshot "
              + statistics.get().snapshotId()
              + ", optimizing snapshot "
              + snapshotId);
    }
    return new PassContext(
        statement, statistics.get(), "statistics usable for snapshot " + snapshotId);
  }

  @Override
  public BoundStatement statement() {
    return statement;
  }

  /** The statistics snapshot, present only when usable. */
  @Override
  public Optional<PlannerStatistics> statistics() {
    return Optional.ofNullable(statistics);
  }

  /** {@code usable}, {@code missing}, or {@code stale}, with the snapshot tags. */
  @Override
  public String statisticsState() {
    return statisticsState;
  }

  /** The optimization's planning estimator, present only with usable statistics. */
  @Override
  public Optional<CardinalityEstimator> estimator() {
    return Optional.ofNullable(planning);
  }

  /** Records one decision the running pass took or declined. */
  @Override
  public void reason(String reason) {
    reasons.add(Objects.requireNonNull(reason, "reason"));
  }

  /** The reasons recorded since the last call. */
  List<String> takeReasons() {
    List<String> result = List.copyOf(reasons);
    reasons.clear();
    return result;
  }

  /** The estimates the estimate-attach pass computed for exactly {@code root}, if any. */
  Optional<PlanEstimates> estimates(LogicalOperator root) {
    return root == estimatedRoot ? Optional.ofNullable(estimates) : Optional.empty();
  }

  /** Whether estimate attach ran, whatever root it estimated. */
  boolean estimatesAttached() {
    return estimatedRoot != null;
  }

  void attachEstimates(LogicalOperator root, PlanEstimates estimates) {
    this.estimatedRoot = root;
    this.estimates = estimates;
  }
}
