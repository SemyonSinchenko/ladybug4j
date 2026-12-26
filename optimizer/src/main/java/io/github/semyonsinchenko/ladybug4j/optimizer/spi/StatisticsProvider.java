package io.github.semyonsinchenko.ladybug4j.optimizer.spi;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;

/**
 * The planner statistics of a storage provider's tables. A storage handle that implements it gives
 * the optimizer exact or sampled statistics; without it a database plans from the empty statistics,
 * the optimizer's heuristic defaults.
 *
 * <p>Threading: called by every connection that prepares a statement, possibly at once.
 */
public interface StatisticsProvider {

  /**
   * The statistics of the tables {@code statement} reads, as of the storage's current state.
   *
   * @throws RuntimeException the provider's failure when its storage cannot be read
   */
  PlannerStatistics collect(BoundStatement statement);
}
