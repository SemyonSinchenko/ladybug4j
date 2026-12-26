package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The pass estimates of the filters directly above a node scan or an extend, which the physical
 * mapper uses to order the scan's predicate stages. Each filter's conjunct gets {@link
 * CardinalityEstimator#passFraction}; the ordered comparisons of one property against literals in
 * one chain form a range group that shares the fraction of their intersection.
 */
final class ScanPredicateEstimates {

  private ScanPredicateEstimates() {}

  /** {@code plan} with the pass estimates of its scan filter chains attached. */
  static LogicalPlan attach(LogicalPlan plan, CardinalityEstimator estimator) {
    Map<LogicalOperator.Filter, LogicalPlan.PassEstimate> estimates = new IdentityHashMap<>();
    int[] nextGroup = {0};
    for (LogicalOperator operator : plan.operators()) {
      if (operator instanceof LogicalOperator.Filter top && !estimates.containsKey(top)) {
        estimateChain(top, estimator, estimates, nextGroup);
      }
    }
    return estimates.isEmpty() ? plan : plan.withPassEstimates(estimates);
  }

  private static void estimateChain(
      LogicalOperator.Filter top,
      CardinalityEstimator estimator,
      Map<LogicalOperator.Filter, LogicalPlan.PassEstimate> estimates,
      int[] nextGroup) {
    List<LogicalOperator.Filter> chain = new ArrayList<>();
    LogicalOperator current = top;
    while (current instanceof LogicalOperator.Filter filter) {
      chain.add(filter);
      current = filter.child();
    }
    if (!(current instanceof LogicalOperator.ScanNodeTable)
        && !(current instanceof LogicalOperator.Extend)) {
      return;
    }
    Map<String, List<LogicalOperator.Filter>> groups = new LinkedHashMap<>();
    for (LogicalOperator.Filter filter : chain) {
      String key = CardinalityEstimator.rangeGroupKey(filter.predicate());
      if (key != null) {
        groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(filter);
      }
    }
    for (LogicalOperator.Filter filter : chain) {
      double fromStatistics = estimator.statisticsPassFraction(filter.predicate());
      estimates.put(
          filter,
          new LogicalPlan.PassEstimate(
              estimator.passFraction(filter.predicate()), -1, !Double.isNaN(fromStatistics)));
    }
    for (List<LogicalOperator.Filter> members : groups.values()) {
      if (members.size() < 2) {
        continue;
      }
      List<BoundExpression> predicates = new ArrayList<>();
      double fallback = 1.0;
      for (LogicalOperator.Filter member : members) {
        predicates.add(member.predicate());
        fallback = Math.min(fallback, estimates.get(member).passFraction());
      }
      double fraction = estimator.rangeGroupPassFraction(predicates);
      int group = nextGroup[0]++;
      for (LogicalOperator.Filter member : members) {
        estimates.put(
            member,
            new LogicalPlan.PassEstimate(
                Double.isNaN(fraction) ? fallback : fraction, group, !Double.isNaN(fraction)));
      }
    }
  }
}
