package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;

/**
 * Native {@code RemoveUnnecessaryJoinOptimizer}: an inner node-ID join whose build side, then whose
 * probe side, is a bare plain scan of no property only re-binds the key node, so that side is
 * dropped. Native skips only {@code MARK} and {@code LEFT} joins and does not check the scan type,
 * because every scan is plain at its position; requiring {@code INNER} and {@code SCAN} keeps a
 * {@code COUNT} join or a primary-key scan, whose lookup filters rows, from being dropped. As
 * native {@code keptSideKeysCanBeNull}, a side is dropped only when the kept side's join keys can
 * never be null: joining with the full scan would drop the null-keyed rows an optional match left.
 */
final class RemoveUnnecessaryJoinOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "RemoveUnnecessaryJoinOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof HashJoin join) || join.joinType() != JoinType.INNER) {
            return operator;
          }
          if (bare(join.build()) && !keptSideKeysCanBeNull(join, join.probe(), true)) {
            context.reason(Describe.operator(join) + ": build side is a bare scan; dropped");
            return join.probe();
          }
          if (bare(join.probe()) && !keptSideKeysCanBeNull(join, join.build(), false)) {
            context.reason(Describe.operator(join) + ": probe side is a bare scan; dropped");
            return join.build();
          }
          return operator;
        });
  }

  private static boolean keptSideKeysCanBeNull(
      HashJoin join, LogicalOperator kept, boolean probeKept) {
    for (JoinCondition condition : join.conditions()) {
      if (canBeNull(kept, probeKept ? condition.probeKey() : condition.buildKey())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Native {@code canBeNull}: {@code key} comes from the build side of a left join, or from an
   * {@code OPTIONAL_} cross product's build side or accumulate, somewhere in {@code operator}.
   */
  static boolean canBeNull(LogicalOperator operator, BoundExpression key) {
    if (operator instanceof HashJoin join
        && join.joinType() == JoinType.LEFT
        && !join.probe().schema().inScope(key)
        && join.build().schema().inScope(key)) {
      return true;
    }
    if (operator instanceof CrossProduct crossProduct
        && crossProduct.accumulateType() == AccumulateType.OPTIONAL_
        && crossProduct.build().schema().inScope(key)) {
      return true;
    }
    if (operator instanceof Accumulate accumulate
        && accumulate.accumulateType() == AccumulateType.OPTIONAL_
        && accumulate.child().schema().inScope(key)) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (canBeNull(child, key)) {
        return true;
      }
    }
    return false;
  }

  private static boolean bare(LogicalOperator side) {
    return side instanceof ScanNodeTable scan
        && scan.scanType() == ScanNodeTableType.SCAN
        && scan.properties().isEmpty();
  }
}
