package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PredicateForms;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The built-in opt-in rule of adaptive conjunct order: it marks every error-free filter that sits
 * directly on or under another error-free filter, so the physical mapper evaluates each such run of
 * filters as one adaptive filter whose conjunct order follows the pass rates and costs it observes
 * (processor {@code AdaptiveFilter}). The estimator gives every comparison of two properties the
 * same fixed selectivity, so a plan-time order cannot tell a narrow time window from a loose amount
 * test; an observed order can. Only error-free conjuncts are marked, so every order keeps the rows
 * and raises nothing the plan would not: the rule preserves results. Off by default: its win is
 * measured on stacked cross-group filters only (design of the change that added it).
 */
final class AdaptiveConjunctOrder implements OptimizerRule {

  @Override
  public String name() {
    return "AdaptiveConjunctOrder";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.after("TimeRespectingResultForm"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, false, context);
  }

  /**
   * {@code operator} with its marked filters; {@code underErrorFreeFilter} says whether its parent
   * is an error-free filter, so a run's lowest filter is marked too.
   */
  private static LogicalOperator mark(
      LogicalOperator operator, boolean underErrorFreeFilter, RuleContext context) {
    boolean errorFreeFilter =
        operator instanceof Filter filter && PredicateForms.errorFree(filter.predicate());
    LogicalOperator marked = operator;
    if (operator instanceof Filter filter && errorFreeFilter && !filter.adaptiveOrder()) {
      boolean overErrorFreeFilter =
          filter.child() instanceof Filter below && PredicateForms.errorFree(below.predicate());
      if (underErrorFreeFilter || overErrorFreeFilter) {
        context.reason(Describe.operator(filter) + ": adaptive conjunct order");
        marked = filter.withAdaptiveOrder();
      }
    }
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : marked.children()) {
      children.add(mark(child, errorFreeFilter, context));
    }
    return marked.withChildren(children);
  }
}
