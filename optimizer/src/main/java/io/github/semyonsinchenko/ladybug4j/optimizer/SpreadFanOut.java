package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskPosition;
import java.util.ArrayList;
import java.util.List;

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
 * label filters; the seed is a primary-key scan of one table. The rule leaves alone any subtree a
 * join's semi masks may target (the probe side of a join whose maskers sit on its build, and the
 * reverse), since the accumulate would move the masked scan into an earlier pipeline. Placed before
 * {@code FactorizationRewriter}, which flattens the neighbour's group below the accumulate.
 */
final class SpreadFanOut implements OptimizerRule {

  @Override
  public String name() {
    return "SpreadFanOut";
  }

  @Override
  public Placement placement() {
    return Placement.before("FactorizationRewriter");
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return visit(root, false, false, context);
  }

  /**
   * {@code operator} rewritten; {@code extendsAbove} is whether an extension of the same pipeline
   * lies above it, and {@code masked} whether a semi mask may target a scan below it.
   */
  private static LogicalOperator visit(
      LogicalOperator operator, boolean extendsAbove, boolean masked, RuleContext context) {
    if (operator instanceof Extend extend) {
      if (extendsAbove && !masked && seed(extend.child())) {
        context.reason(
            Describe.operator(extend)
                + ": spread the fan-out of a one-row seed across workers below a further"
                + " extension");
        List<BoundExpression> flat = List.of(extend.nbrNode().internalId());
        return Accumulate.spreading(flat, extend);
      }
      return extend.withChildren(List.of(visit(extend.child(), true, masked, context)));
    }
    if (operator instanceof HashJoin join) {
      SemiMaskPosition position = join.sipInfo().position();
      return join.withChildren(
          List.of(
              visit(
                  join.probe(),
                  extendsAbove,
                  masked || position == SemiMaskPosition.ON_BUILD,
                  context),
              visit(
                  join.build(), false, masked || position == SemiMaskPosition.ON_PROBE, context)));
    }
    if (operator instanceof Intersect intersect) {
      SemiMaskPosition position = intersect.sipInfo().position();
      List<LogicalOperator> children = new ArrayList<>();
      children.add(
          visit(intersect.probe(), true, masked || position == SemiMaskPosition.ON_BUILD, context));
      for (LogicalOperator build : intersect.builds()) {
        children.add(visit(build, false, masked || position == SemiMaskPosition.ON_PROBE, context));
      }
      return intersect.withChildren(children);
    }
    if (operator instanceof LogicalOperator.Filter
        || operator instanceof LogicalOperator.Projection
        || operator instanceof LogicalOperator.NodeLabelFilter) {
      return operator.withChildren(
          List.of(visit(operator.children().getFirst(), extendsAbove, masked, context)));
    }
    // Every other operator ends its child's pipeline or is not looked through.
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      children.add(visit(child, false, masked, context));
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
