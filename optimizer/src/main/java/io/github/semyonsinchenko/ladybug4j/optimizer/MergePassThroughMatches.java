package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.MatchMerging;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The built-in rule, on by default, that plans plain {@code MATCH} clauses separated only by a
 * pass-through {@code WITH}, or adjacent in a part with optional clauses or unwinds, as one pattern
 * ({@link MatchMerging}). The rewrite changes the query graph, which every pass and estimate reads,
 * so {@link Optimizer} applies it to the statement and plans the rewritten statement before the
 * passes run when this rule is in the sequence; its own pass changes no plan and only records the
 * choice in the trace.
 */
final class MergePassThroughMatches implements OptimizerRule {

  @Override
  public String name() {
    return "MergePassThroughMatches";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason(
        "plain MATCH clauses separated only by a WITH that passes rows and variables through are"
            + " planned as one pattern");
    return root;
  }
}
