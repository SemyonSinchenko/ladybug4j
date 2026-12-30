package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.ShortWalkUnrolling;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The opt-in rule that plans a short fixed-length walk whose path nothing reads as a chain of plain
 * extensions ({@link ShortWalkUnrolling}). The rewrite changes the query graph, which every pass
 * and estimate reads, so {@link Optimizer} applies it to the statement and plans the rewritten
 * statement before the passes run when this rule is in the sequence; its own pass changes no plan
 * and only records the choice in the trace.
 */
final class UnrollShortWalks implements OptimizerRule {

  @Override
  public String name() {
    return "UnrollShortWalks";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason(
        "walks of 1 to "
            + ShortWalkUnrolling.MAX_LENGTH
            + " steps whose path is not read are planned as extension chains");
    return root;
  }
}
