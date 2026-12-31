package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import java.util.Optional;

/**
 * Native {@code CountRelTableOptimizer}, first run, basic rewrite only: a keyless aggregate of one
 * non-distinct {@code COUNT(*)} or {@code COUNT(rel._ID)} over {@code PROJECTION* -> EXTEND ->
 * SCAN_NODE_TABLE}, where the extension reads one single-label relationship in one direction and no
 * property but its ID, and the scan reads no property, becomes {@code COUNT_REL_TABLE} in place of
 * the aggregate. No filter can sit in that chain. The scan must also be a plain {@code SCAN}
 * without pushed predicates, as the native anti-edge and degree variants require; at the first run
 * native sees only plain scans.
 *
 * <p>Before the basic rewrite, a keyless {@code COUNT(*)} is tried, in native order, as the
 * anti-edge chain and the extend chain ({@link CountChains}). When the aggregate stays, the trace
 * names the condition that declined each chain rewrite the plan's shape reaches: the extend chain
 * over two or more extensions, the anti-edge chain over a negated mark join. The basic rewrite also
 * takes native's constant-{@code SUM} form ({@link ConstantSums}). The reachable, active-bound, and
 * sorted-offset count variants are placeholder sub-rules.
 */
final class CountRelTableOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "CountRelTableOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof Aggregate aggregate)
              || !aggregate.keys().isEmpty()
              || aggregate.aggregates().size() != 1) {
            return operator;
          }
          AggregateFunctionExpression function = aggregate.aggregates().getFirst();
          if (ConstantSums.isConstantSum(function)) {
            return directCount(aggregate, function, false, "", context);
          }
          AggregateFunctionExpression count = function;
          String name = count.overload().name();
          String chainReasons = "";
          if (count.distinct() || (!name.equals("COUNT_STAR") && !name.equals("COUNT"))) {
            return operator;
          }
          if (name.equals("COUNT_STAR") && count.children().isEmpty()) {
            // Native tries the anti-edge chain, then the extend chain, before the basic rewrite.
            CountChains.Match anti = CountChains.antiEdgeChain(aggregate.child(), count);
            if (anti.rewritten() != null) {
              LogicalOperator.CountAntiEdgeChain chain =
                  (LogicalOperator.CountAntiEdgeChain) anti.rewritten();
              context.reason(
                  Describe.operator(aggregate)
                      + ": COUNT_ANTI_EDGE_CHAIN of "
                      + chain.antiRelName()
                      + " with "
                      + chain.suffixHops().size()
                      + " suffix hops");
              return chain;
            }
            CountChains.Match extendChain = CountChains.extendChain(aggregate.child(), count);
            if (extendChain.rewritten() != null) {
              LogicalOperator.CountExtendChain chain =
                  (LogicalOperator.CountExtendChain) extendChain.rewritten();
              context.reason(
                  Describe.operator(aggregate)
                      + ": COUNT_EXTEND_CHAIN of "
                      + chain.hops().size()
                      + " hops"
                      + (chain.unequalEnds() ? " with unequal ends" : ""));
              return chain;
            }
            chainReasons =
                (extensions(aggregate.child()) >= 2
                        ? "; COUNT_EXTEND_CHAIN declined, " + extendChain.declined()
                        : "")
                    + (negatedMarkJoins(aggregate.child()) == 1
                        ? "; COUNT_ANTI_EDGE_CHAIN declined, " + anti.declined()
                        : "");
          }
          return directCount(aggregate, count, false, chainReasons, context);
        });
  }

  /**
   * The basic rewrite of {@code aggregate}, whose one aggregate is {@code function}, a row count or
   * a constant {@code SUM}, into {@code COUNT_REL_TABLE}; {@code aggregate} itself when it
   * declines, with the trace naming why. {@code multiLabel} lets the relationship span several
   * tables, as {@link MultiTableRelCounts} does beyond native.
   */
  static LogicalOperator directCount(
      Aggregate aggregate,
      AggregateFunctionExpression function,
      boolean multiLabel,
      String chainReasons,
      RuleContext context) {
    boolean constantSum = ConstantSums.isConstantSum(function);
    AggregateFunctionExpression count = constantSum ? ConstantSums.rowCount(function) : function;
    String declined = decline(aggregate, count, multiLabel);
    if (declined == null) {
      Extend extend = extendBelow(aggregate);
      Optional<CountRelTable> relCount = CountRelTable.of(extend, count);
      if (relCount.isPresent()) {
        context.reason(
            Describe.operator(aggregate)
                + ": COUNT_REL_TABLE of "
                + extend.rel().render()
                + (relCount.get().relTableIds().size() > 1
                    ? " over " + relCount.get().relTableIds().size() + " tables"
                    : "")
                + (constantSum ? " for constant " + function.render() : ""));
        return constantSum ? ConstantSums.sumOver(relCount.get(), function, count) : relCount.get();
      }
      declined = "no inner relationship table matches the pattern's node tables";
    }
    context.reason(
        Describe.operator(aggregate)
            + ": COUNT_REL_TABLE declined, "
            + declined
            + chainReasons
            + "; degree and reachable count rewrites are placeholders");
    return aggregate;
  }

  /** The extensions below {@code operator}, subquery build sides included. */
  private static int extensions(LogicalOperator operator) {
    int count = operator instanceof Extend ? 1 : 0;
    for (LogicalOperator child : operator.children()) {
      count += extensions(child);
    }
    return count;
  }

  /**
   * The mark joins below {@code operator} whose mark a filter above them negates: native's
   * anti-edge chain rewrite (LSQB q9) starts from exactly one.
   */
  private static int negatedMarkJoins(LogicalOperator operator) {
    int count = 0;
    if (operator instanceof LogicalOperator.Filter filter
        && filter.predicate() instanceof BoundExpression.ScalarFunctionExpression not
        && not.overload().scalarImplementation() == ScalarImplementation.NOT) {
      BoundExpression operand = filter.predicate().children().getFirst();
      LogicalOperator input = filter.child();
      while (input instanceof LogicalOperator.Flatten || input instanceof LogicalOperator.Filter) {
        input = input.children().getFirst();
      }
      if (input instanceof LogicalOperator.HashJoin join
          && join.joinType() == JoinType.MARK
          && join.mark().uniqueName().equals(operand.uniqueName())) {
        count++;
      }
    }
    for (LogicalOperator child : operator.children()) {
      count += negatedMarkJoins(child);
    }
    return count;
  }

  /** Why native {@code canOptimize} rejects the aggregate, or {@code null}. */
  private static String decline(
      Aggregate aggregate, AggregateFunctionExpression count, boolean multiLabel) {
    LogicalOperator current = aggregate.child();
    while (current instanceof Projection) {
      current = current.children().getFirst();
    }
    if (!(current instanceof Extend extend)) {
      return "the input is not an extension below projections";
    }
    if (extend.direction() == ExtendDirection.BOTH) {
      return "the extension reads both directions";
    }
    if (!multiLabel && extend.rel().internalId().infos().size() != 1) {
      return "the relationship is multi-labelled";
    }
    boolean countsRows =
        count.children().isEmpty()
            || (count.overload().name().equals("COUNT")
                && count.children().size() == 1
                && count.children().getFirst().equals(extend.rel().internalId()));
    if (!countsRows) {
      return "the count is neither COUNT(*) nor a count of the relationship ID";
    }
    for (PropertyExpression property : extend.properties()) {
      if (!property.equals(extend.rel().internalId())) {
        return "the extension reads relationship property " + property.render();
      }
    }
    LogicalOperator projected = aggregate.child();
    while (projected instanceof Projection projection) {
      for (BoundExpression expression : projection.expressions()) {
        if (!(expression instanceof AggregateFunctionExpression)
            && !(expression instanceof LiteralExpression)
            && !expression.equals(extend.rel().internalId())) {
          return "a projection computes " + expression.render();
        }
      }
      projected = projection.child();
    }
    if (!(extend.child() instanceof ScanNodeTable scan)) {
      return "the extension's input is not a node scan";
    }
    if (!scan.properties().isEmpty()) {
      return "the node scan reads properties";
    }
    if (scan.scanType() != ScanNodeTableType.SCAN) {
      return "the node scan is a " + scan.scanType() + ", not a plain scan";
    }
    if (!scan.pushedPredicates().isEmpty() || !extend.pushedPredicates().isEmpty()) {
      return "a scan carries pushed predicates";
    }
    return null;
  }

  private static Extend extendBelow(Aggregate aggregate) {
    LogicalOperator current = aggregate.child();
    while (current instanceof Projection) {
      current = current.children().getFirst();
    }
    return (Extend) current;
  }
}
