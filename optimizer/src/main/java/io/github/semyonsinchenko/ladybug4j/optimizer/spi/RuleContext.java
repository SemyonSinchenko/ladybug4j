package io.github.semyonsinchenko.ladybug4j.optimizer.spi;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import java.util.Optional;

/**
 * The read-only inputs of an {@link OptimizerRule}: the bound statement, the statistics snapshot
 * when it is usable with its state line, the optimization's planning cardinality estimator, and the
 * reason lines of the trace. It offers nothing that reaches storage, native memory, execution state
 * or another rule's state; an architecture test keeps it so.
 *
 * <p>Lifetime: confined to one optimization on one thread ({@code WORKER_LOCAL}); a rule must not
 * keep it after {@link OptimizerRule#apply} returns.
 */
public interface RuleContext {

  BoundStatement statement();

  /** The statistics snapshot, present only when usable for the optimized database snapshot. */
  Optional<PlannerStatistics> statistics();

  /**
   * {@code statistics usable for snapshot <n>}, {@code statistics missing}, or {@code statistics
   * stale: ...}, as the trace's first line shows it.
   */
  String statisticsState();

  /**
   * The optimization's planning estimator, present only with usable statistics; its identity cache
   * spans the optimization, so every rule sees the same estimates.
   */
  Optional<CardinalityEstimator> estimator();

  /** Records one decision the running rule took or declined, as a reason line of the trace. */
  void reason(String reason);
}
