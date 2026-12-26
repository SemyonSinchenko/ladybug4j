package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountExtendChain;
import java.util.Optional;

/**
 * The built-in opt-in rule that counts a keyless {@code COUNT(*)} over a tree of extensions, such
 * as the star of LSQB q4 around a message, as a {@link CountExtendChain} of tree hops instead of
 * enumerating it: per node offset, the product over the node's hops of the sums of their targets'
 * products, where a hop into a leaf contributes the node's degree read from the CSR list lengths
 * without decoding neighbours, and a one-relationship {@code OPTIONAL MATCH} on a node (LSQB q7)
 * contributes at least one. Native counts linear chains only ({@code CountRelTableOptimizer}, which
 * runs just before this rule and leaves a tree's aggregate unchanged); {@link
 * CountChains#extendTree} states the accepted shapes.
 */
final class CountExtendTrees implements OptimizerRule {

  @Override
  public String name() {
    return "CountExtendTrees";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("ForeignJoinPushDownOptimizer"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof Aggregate aggregate)
              || !aggregate.keys().isEmpty()
              || !aggregate.payloads().isEmpty()
              || aggregate.aggregates().size() != 1) {
            return operator;
          }
          AggregateFunctionExpression count = aggregate.aggregates().getFirst();
          if (count.distinct()
              || !count.overload().name().equals("COUNT_STAR")
              || !count.children().isEmpty()) {
            return operator;
          }
          CountChains.Match tree = CountChains.extendTree(aggregate.child(), count);
          if (tree.rewritten() == null) {
            context.reason(Describe.operator(aggregate) + ": declined, " + tree.declined());
            return operator;
          }
          CountExtendChain counted = (CountExtendChain) tree.rewritten();
          context.reason(
              Describe.operator(aggregate)
                  + ": COUNT_EXTEND_CHAIN of a tree of "
                  + counted.hops().size()
                  + " hops from "
                  + counted.nodes().getFirst().render());
          return counted;
        });
  }
}
