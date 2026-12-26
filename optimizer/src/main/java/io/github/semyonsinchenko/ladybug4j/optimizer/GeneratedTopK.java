package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The built-in opt-in rule of the generated top-k stage: it marks every top-k order-by, so the code
 * generation backend builds the generated top-k stage for its sink. Off by default: the stage
 * rejects the same rows as the interpreted pre-filter and encode, but lost its gate at 1.055 eager
 * and 1.081 adaptive on typed single-key top-k with no measured win. The mark chooses the backend,
 * never the rows, so the rule preserves results.
 */
final class GeneratedTopK implements OptimizerRule {

  @Override
  public String name() {
    return "GeneratedTopK";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.after("TimeRespectingResultForm"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, context);
  }

  private static LogicalOperator mark(LogicalOperator operator, RuleContext context) {
    LogicalOperator marked = operator;
    if (operator instanceof OrderBy orderBy && orderBy.topK() && !orderBy.generatedStage()) {
      context.reason(Describe.operator(orderBy) + ": generated top-k stage");
      marked = orderBy.withGeneratedStage();
    }
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : marked.children()) {
      children.add(mark(child, context));
    }
    return marked.withChildren(children);
  }
}
