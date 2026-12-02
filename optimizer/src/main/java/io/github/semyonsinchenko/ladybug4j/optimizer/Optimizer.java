package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The optimizer entry point (design D1, D3): plans one bound statement, or takes its already
 * planned reference plan, then runs {@link PassSequence#nativeOrder()}, or a sequence configured
 * with {@link OptimizerRules}, over it. The returned plan passed the before-physical-mapping
 * checkpoint, and it carries an estimate per operator when the statistics were usable.
 *
 * <p>The optimizer reads statistics only from the immutable snapshot it is given; it reads no
 * storage, allocates no native memory, and mutates neither the statement, the statistics, nor any
 * plan. Concurrent optimizations share no state. A checkpoint violation throws {@link
 * PlannerInvariantException} naming the last pass or rule that changed the plan, and a rule that
 * throws fails with one naming the rule; no partial plan is returned.
 */
public final class Optimizer {

  private Optimizer() {}

  /**
   * Optimizes {@code statement} for the database snapshot {@code snapshotId}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for an
   *     unsupported statement
   * @throws PlannerInvariantException for a pass that produced an invalid plan
   */
  public static OptimizedPlan optimize(
      BoundStatement statement, Optional<PlannerStatistics> statistics, long snapshotId) {
    return optimize(statement, statistics, snapshotId, PassSequence.nativeOrder());
  }

  /**
   * Optimizes {@code reference}, the {@link Planner#plan} result of {@code statement}, so callers
   * can time planning and optimization separately.
   */
  public static OptimizedPlan optimize(
      BoundStatement statement,
      LogicalPlan reference,
      Optional<PlannerStatistics> statistics,
      long snapshotId) {
    return optimize(statement, reference, statistics, snapshotId, PassSequence.nativeOrder());
  }

  /** {@link #optimize(BoundStatement, Optional, long)} with an explicit pipeline. */
  public static OptimizedPlan optimize(
      BoundStatement statement,
      Optional<PlannerStatistics> statistics,
      long snapshotId,
      PassSequence sequence) {
    return optimize(statement, Planner.plan(statement), statistics, snapshotId, sequence);
  }

  /** {@link #optimize(BoundStatement, LogicalPlan, Optional, long)} with an explicit pipeline. */
  public static OptimizedPlan optimize(
      BoundStatement statement,
      LogicalPlan reference,
      Optional<PlannerStatistics> statistics,
      long snapshotId,
      PassSequence sequence) {
    PassContext context = PassContext.create(statement, statistics, snapshotId);
    LogicalOperator root = reference.root();
    String lastChanged = "optimizer pass planner";
    List<OptimizerTrace.Entry> entries = new ArrayList<>();
    List<OptimizerPass> passes = sequence.passes();
    for (int i = 0; i < passes.size(); i++) {
      OptimizerPass pass = passes.get(i);
      RulePass rule = pass instanceof RulePass configured ? configured : null;
      LogicalOperator before = root;
      try {
        root = pass.apply(root, context);
      } catch (PlannerInvariantException e) {
        if (rule != null) {
          throw e;
        }
        throw new PlannerInvariantException(
            "optimizer pass " + pass.nativeName() + ": " + e.getMessage(), e);
      }
      boolean changed = root != before;
      if (changed) {
        lastChanged =
            rule == null
                ? "optimizer pass " + pass.nativeName()
                : "optimizer rule " + pass.nativeName() + " (" + rule.origin().label() + ")";
      }
      entries.add(
          new OptimizerTrace.Entry(
              i + 1,
              pass.nativeName(),
              pass.isNative(),
              pass.status(),
              rule == null
                  ? Optional.empty()
                  : Optional.of(new OptimizerTrace.Rule(rule.origin(), rule.rule().placement())),
              changed,
              context.takeReasons()));
      Optional<PlanValidator.Checkpoint> checkpoint = sequence.checkpointAfter(i);
      if (checkpoint.isPresent()) {
        validate(
            new LogicalPlan(root, reference.result()), statement, checkpoint.get(), lastChanged);
      }
    }
    LogicalPlan plan = new LogicalPlan(root, reference.result());
    if (context.estimates(root).isPresent()) {
      plan = plan.withEstimates(context.estimates(root).get());
    } else if (context.estimatesAttached()) {
      throw new PlannerInvariantException(
          lastChanged + ": changed the plan after estimate attach, so its estimates would be lost");
    }
    if (context.planningEstimator().isPresent()) {
      // Change 135.8: the order of each scan's predicate stages, from native's selectivities.
      plan = ScanPredicateEstimates.attach(plan, context.planningEstimator().get());
    }
    validate(plan, statement, PlanValidator.Checkpoint.PHYSICAL_MAPPING, lastChanged);
    return new OptimizedPlan(plan, new OptimizerTrace(context.statisticsState(), entries));
  }

  private static void validate(
      LogicalPlan plan,
      BoundStatement statement,
      PlanValidator.Checkpoint checkpoint,
      String lastChanged) {
    try {
      PlanValidator.validate(plan, statement, checkpoint);
    } catch (PlannerInvariantException e) {
      throw new PlannerInvariantException(lastChanged + ": " + e.getMessage(), e);
    }
  }
}
