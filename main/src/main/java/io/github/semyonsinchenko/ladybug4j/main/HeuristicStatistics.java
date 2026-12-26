package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.StatisticsProvider;
import java.util.Map;

/**
 * The statistics of a storage handle that provides none: no table has statistics, so the optimizer
 * plans every table from its heuristic defaults.
 */
final class HeuristicStatistics implements StatisticsProvider {

  static final HeuristicStatistics INSTANCE = new HeuristicStatistics();

  private static final PlannerStatistics EMPTY = new PlannerStatistics(0, Map.of(), Map.of());

  private HeuristicStatistics() {}

  @Override
  public PlannerStatistics collect(BoundStatement statement) {
    return EMPTY;
  }
}
