package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The built-in opt-in rule that spreads a one-seed fan-out across the workers. A pipeline whose
 * source is a primary-key scan holds one row, so one worker runs every extension above it, however
 * far the rows fan out (LDBC-shaped ic12: one person, five extensions, 20,242 rows on one worker).
 * When such a seed is extended and the pipeline extends again above that, the rule materializes the
 * first extension's rows, with the neighbour's group flattened, in a regular accumulate marked to
 * spread its rows; the pipeline above then scans that table in slices of single rows on every
 * worker. The accumulate is a counted copy of the first hop's rows only.
 *
 * <p>Looked through on the way down from an extension to its seed: filters, projections and node
 * label filters; the seed is a primary-key scan of one table. In a subtree a join's semi masks may
 * target (the probe side of a join whose maskers sit on its build, and the reverse; LDBC-shaped
 * ic12, whose tag-class mask targets the fifth hop), the cut is still made unless a masker of the
 * plan could target the first hop itself: the seed, a primary-key scan, is never a target, so every
 * target stays above the cut, in the pipeline that scans the spread rows, which the physical mapper
 * schedules after the masker's pipeline as before. A first hop that a mask could target keeps the
 * plan, since the accumulate would move that target into an earlier pipeline. Placed after {@code
 * HashJoinSipOptimizer}, whose maskers it reads, and before {@code FactorizationRewriter}, which
 * flattens the neighbour's group below the accumulate.
 */
final class SpreadFanOut implements OptimizerRule {

  @Override
  public String name() {
    return "SpreadFanOut";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("FactorizationRewriter"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    List<SemiMasker> maskers = new ArrayList<>();
    collectMaskers(root, maskers);
    return visit(root, false, false, maskers, context);
  }

  private static void collectMaskers(LogicalOperator operator, List<SemiMasker> out) {
    if (operator instanceof SemiMasker masker) {
      out.add(masker);
    }
    for (LogicalOperator child : operator.children()) {
      collectMaskers(child, out);
    }
  }

  /** Whether a semi masker of the plan could filter {@code extend}'s neighbours. */
  private static boolean maskable(Extend extend, List<SemiMasker> maskers) {
    for (SemiMasker masker : maskers) {
      if (SemiMaskTargets.isTarget(extend, masker)) {
        return true;
      }
    }
    return false;
  }

  /**
   * {@code operator} rewritten; {@code extendsAbove} is whether an extension of the same pipeline
   * lies above it, {@code masked} whether a semi mask may target an operator below it, and {@code
   * maskers} every semi masker of the plan.
   */
  private static LogicalOperator visit(
      LogicalOperator operator,
      boolean extendsAbove,
      boolean masked,
      List<SemiMasker> maskers,
      RuleContext context) {
    if (operator instanceof Extend extend) {
      if (extendsAbove && seed(extend.child()) && !(masked && maskable(extend, maskers))) {
        context.reason(
            Describe.operator(extend)
                + ": spread the fan-out of a one-row seed across workers below a further"
                + " extension"
                + (masked ? "; the semi masks of this side keep their targets above the cut" : ""));
        List<BoundExpression> flat = List.of(extend.nbrNode().internalId());
        return Accumulate.spreading(flat, extend);
      }
      return extend.withChildren(List.of(visit(extend.child(), true, masked, maskers, context)));
    }
    if (operator instanceof HashJoin join) {
      SemiMaskPosition position = join.sipInfo().position();
      return join.withChildren(
          List.of(
              visit(
                  join.probe(),
                  extendsAbove,
                  masked || position == SemiMaskPosition.ON_BUILD,
                  maskers,
                  context),
              visit(
                  join.build(),
                  false,
                  masked || position == SemiMaskPosition.ON_PROBE,
                  maskers,
                  context)));
    }
    if (operator instanceof Intersect intersect) {
      SemiMaskPosition position = intersect.sipInfo().position();
      List<LogicalOperator> children = new ArrayList<>();
      children.add(
          visit(
              intersect.probe(),
              true,
              masked || position == SemiMaskPosition.ON_BUILD,
              maskers,
              context));
      for (LogicalOperator build : intersect.builds()) {
        children.add(
            visit(build, false, masked || position == SemiMaskPosition.ON_PROBE, maskers, context));
      }
      return intersect.withChildren(children);
    }
    if (operator instanceof LogicalOperator.Filter
        || operator instanceof LogicalOperator.Projection
        || operator instanceof LogicalOperator.NodeLabelFilter) {
      return operator.withChildren(
          List.of(visit(operator.children().getFirst(), extendsAbove, masked, maskers, context)));
    }
    // Every other operator ends its child's pipeline or is not looked through.
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      children.add(visit(child, false, masked, maskers, context));
    }
    return operator.withChildren(children);
  }

  /** Whether {@code operator} is a primary-key scan of one table under filters and projections. */
  private static boolean seed(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current instanceof LogicalOperator.Filter
        || current instanceof LogicalOperator.Projection
        || current instanceof LogicalOperator.NodeLabelFilter) {
      current = current.children().getFirst();
    }
    return current instanceof ScanNodeTable scan
        && scan.scanType() == ScanNodeTableType.PRIMARY_KEY_SCAN
        && scan.tableIds().size() == 1;
  }
}
