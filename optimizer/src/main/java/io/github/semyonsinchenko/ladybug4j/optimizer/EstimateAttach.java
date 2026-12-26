package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Native {@code CardinalityUpdater} as estimate attach: after the last rewrite, every operator of
 * the final plan gets the {@link CardinalityEstimator.Mode#FINAL} cardinality, and the native cost
 * formulas evaluated over those final cardinalities for its subtree. Native runs it only for {@code
 * EXPLAIN LOGICAL} and recomputes no cost; the final-plan costs are a Ladybug4j divergence, while
 * join order is chosen with the planner-time {@link NativeCostModel}.
 */
final class EstimateAttach implements OptimizerRule {

  @Override
  public String name() {
    return "CardinalityUpdater";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext rules) {
    // The one step that writes optimizer state: it runs only inside the optimizer's own context.
    if (!(rules instanceof PassContext context)) {
      throw new IllegalStateException("estimate attach runs only inside the optimizer");
    }
    if (context.statistics().isEmpty()) {
      context.reason(context.statisticsState() + ": no estimates attached");
      return root;
    }
    // The planning estimator holds the node domains planning rectified for correlated scans.
    CardinalityEstimator estimator =
        context
            .estimator()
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
    context.estimator().ifPresent(planning -> heuristics.addAll(planning.heuristics()));
    for (String heuristic : heuristics) {
      context.reason("heuristic: " + heuristic);
    }
    return root;
  }
}
