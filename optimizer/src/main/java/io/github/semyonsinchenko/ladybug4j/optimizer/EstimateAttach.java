package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Native {@code CardinalityUpdater} as estimate attach (design D3): after the last rewrite, every
 * operator of the final plan gets the {@link CardinalityEstimator.Mode#FINAL} cardinality, and the
 * native cost formulas evaluated over those final cardinalities for its subtree. Native runs it
 * only for {@code EXPLAIN LOGICAL} and recomputes no cost; the final-plan costs are a Ladybug4j
 * divergence, while join order is chosen with the planner-time {@link NativeCostModel}.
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
    // The planning estimator holds the node domains planning rectified for correlated scans.
    CardinalityEstimator estimator =
        context
            .planningEstimator()
            .map(planning -> planning.withMode(CardinalityEstimator.Mode.FINAL))
            .orElseGet(
                () ->
                    CardinalityEstimator.of(
                        context.statement(),
                        context.statistics().get(),
                        CardinalityEstimator.Mode.FINAL));
    LogicalPlan plan = new LogicalPlan(root, context.statement().statementResult());
    context.attachEstimates(root, estimator.estimates(plan));
    context.reason(
        "estimates attached to "
            + plan.operators().size()
            + " operators; root cost "
            + estimator.cost(root));
    SortedSet<String> heuristics = new TreeSet<>(estimator.heuristics());
    context.planningEstimator().ifPresent(planning -> heuristics.addAll(planning.heuristics()));
    for (String heuristic : heuristics) {
      context.reason("heuristic: " + heuristic);
    }
    return root;
  }
}
