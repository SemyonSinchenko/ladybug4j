package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;

/**
 * Native {@code CardinalityUpdater} as estimate attach (design D3): after the last rewrite, every
 * operator of the final plan gets the {@link CardinalityEstimator.Mode#FINAL} cardinality and the
 * native cost of its subtree. Native runs it only for {@code EXPLAIN LOGICAL}; here it always runs
 * when statistics are usable.
 */
final class EstimateAttach extends NativePass {

  @Override
  public String nativeName() {
    return "CardinalityUpdater";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    if (context.statistics().isEmpty()) {
      context.reason(context.statisticsState() + ": no estimates attached");
      return root;
    }
    CardinalityEstimator estimator =
        CardinalityEstimator.of(
            context.statement(), context.statistics().get(), CardinalityEstimator.Mode.FINAL);
    LogicalPlan plan = new LogicalPlan(root, context.statement().statementResult());
    context.attachEstimates(root, estimator.estimates(plan));
    context.reason(
        "estimates attached to "
            + plan.operators().size()
            + " operators; root cost "
            + estimator.cost(root));
    java.util.SortedSet<String> heuristics = new java.util.TreeSet<>(estimator.heuristics());
    context.planningEstimator().ifPresent(planning -> heuristics.addAll(planning.heuristics()));
    for (String heuristic : heuristics) {
      context.reason("heuristic: " + heuristic);
    }
    return root;
  }
}
