package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The built-in opt-in rule that batches the matches of flat probe tuples: it marks every inner hash
 * join whose build keys may repeat, so the factorization rewrite that follows places the join's new
 * build expressions in one new unflat group whenever the probe keys are flat. Native puts them in
 * the probe key's flat group and emits one match per batch; the marked join emits up to a batch of
 * one probe tuple's matches at once, and its consumers see them unflat. A join whose new build
 * expressions include an unflat non-key group keeps native factorization (each match is a list). It
 * runs after join ordering, whose retained plans are keyed by group flatness, so it never changes
 * the join order; the rule changes factorization only, never the rows.
 */
final class BatchFlatMatches implements OptimizerRule {

  @Override
  public String name() {
    return "BatchFlatMatches";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("FactorizationRewriter"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, context);
  }

  private static LogicalOperator mark(LogicalOperator operator, RuleContext context) {
    LogicalOperator marked = operator;
    if (operator instanceof HashJoin join
        && join.joinType() == JoinType.INNER
        && !join.batchFlatMatches()
        && join.buildKeysMayRepeat()) {
      context.reason(Describe.operator(join) + ": flat probe matches batched");
      marked = join.withBatchedFlatMatches();
    }
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : marked.children()) {
      children.add(mark(child, context));
    }
    return marked.withChildren(children);
  }
}
