package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The built-in opt-in rule of ordered steps: it marks every time-respecting extend whose applied
 * condition has an order or a gap, so the physical mapper lets its steps read each bound node's
 * edges inside its range of the temporal adjacency, when that adjacency is available. Off by
 * default: it lost its gate on short adjacency lists and pays on dense and hub-heavy graphs. The
 * mark changes which edges are read, never which rows pass, so the rule preserves results.
 */
final class TimeRespectingOrderedSteps implements OptimizerRule {

  @Override
  public String name() {
    return "TimeRespectingOrderedSteps";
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
    if (operator instanceof RecursiveExtend extend && extend.timeRespectingApplied()) {
      TimeRespectingCondition condition = extend.timeRespecting().get();
      boolean bounded = condition.order().isPresent() || condition.gap().isPresent();
      if (!bounded) {
        context.reason(Describe.operator(extend) + ": no ordered steps, no order or gap");
      } else if (!condition.orderedSteps()) {
        context.reason(Describe.operator(extend) + ": ordered steps");
        marked = extend.withTimeRespecting(Optional.of(condition.withOrderedSteps()));
      }
    }
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : marked.children()) {
      children.add(mark(child, context));
    }
    return marked.withChildren(children);
  }
}
