package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * The link from every expressions scan to the accumulate it reads, as native {@code
 * CorrelatedSubqueryUnnestSolver} sets it. A correlated leg, of an optional match or of a subquery,
 * is a hash join of any type whose probe side, below its flattens, is an accumulate: every
 * expressions scan of its build side reads that accumulate, and the accumulate's own input links to
 * the enclosing one. Operators are keyed by identity, because equal records may stand at different
 * places in a plan.
 */
public final class CorrelatedScans {

  private CorrelatedScans() {}

  /**
   * Every expressions scan of {@code root} mapped to the accumulate it reads.
   *
   * @throws PlannerInvariantException for an expressions scan outside the build side of such a join
   */
  public static Map<ExpressionsScan, Accumulate> link(LogicalOperator root) {
    Map<ExpressionsScan, Accumulate> links = new IdentityHashMap<>();
    visit(root, null, links);
    return links;
  }

  /**
   * The accumulate of {@code join} when its probe side, below flattens, is one (native's solver
   * checks no join type), otherwise {@code null}.
   */
  public static Accumulate outerAccumulate(HashJoin join) {
    if (SemiMaskTargets.belowFlattens(join.probe()) instanceof Accumulate accumulate) {
      return accumulate;
    }
    return null;
  }

  private static void visit(
      LogicalOperator operator, Accumulate enclosing, Map<ExpressionsScan, Accumulate> links) {
    if (operator instanceof HashJoin join && outerAccumulate(join) != null) {
      Accumulate accumulate = outerAccumulate(join);
      visit(join.build(), accumulate, links);
      visit(accumulate.child(), enclosing, links);
      return;
    }
    if (operator instanceof ExpressionsScan scan) {
      if (enclosing == null) {
        throw new PlannerInvariantException(
            "EXPRESSIONS_SCAN of " + scan.printExpressions() + " reads no outer accumulate");
      }
      links.put(scan, enclosing);
      return;
    }
    for (LogicalOperator child : operator.children()) {
      visit(child, enclosing, links);
    }
  }
}
