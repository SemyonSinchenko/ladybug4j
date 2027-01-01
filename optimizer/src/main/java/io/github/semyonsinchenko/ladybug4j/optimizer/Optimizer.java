package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.planner.MatchMerging;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.ShortWalkUnrolling;
import io.github.semyonsinchenko.ladybug4j.planner.StatementPlanning;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The optimizer entry point: plans one bound statement, or takes its already planned reference
 * plan, then runs {@link PassSequence#nativeOrder()}, or a sequence configured with {@link
 * OptimizerRules}, over it. The returned plan passed the before-physical-mapping checkpoint, and it
 * carries an estimate per operator when the statistics were usable.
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
    if (holds(sequence, MergePassThroughMatches.class)) {
      // Like the unrolling below, the merge changes the query graph; it runs first so a walk of a
      // merged clause is unrolled in its merged pattern.
      BoundStatement merged = MatchMerging.apply(statement);
      if (merged != statement) {
        statement = merged;
        reference = Planner.plan(statement);
      }
    }
    if (holds(sequence, UnrollShortWalks.class)) {
      // The rewrite changes the query graph, which every pass and estimate reads, so it is planned
      // before the passes run rather than inside one of them.
      BoundStatement unrolled = ShortWalkUnrolling.apply(statement);
      if (unrolled != statement) {
        statement = unrolled;
        reference = Planner.plan(statement);
      }
    }
    PassContext context = PassContext.create(statement, statistics, snapshotId);
    StatementPlanning planning = StatementPlanning.of(statement);
    LogicalOperator root = reference.root();
    String lastChanged = "optimizer pass planner";
    List<OptimizerTrace.Entry> entries = new ArrayList<>();
    List<PassSequence.Step> steps = sequence.steps();
    for (int i = 0; i < steps.size(); i++) {
      PassSequence.Step step = steps.get(i);
      OptimizerRule rule = step.rule();
      LogicalOperator before = root;
      String label =
          step.origin().isEmpty()
              ? "optimizer pass " + step.name()
              : "optimizer rule " + step.name() + " (" + step.origin().get().label() + ")";
      try {
        root = rule.apply(root, context);
      } catch (RuntimeException failure) {
        // A configured rule's failure of any kind names the rule; a pass's invariant failure names
        // the pass, and its other failures propagate unchanged.
        if (step.origin().isPresent()) {
          throw new PlannerInvariantException(label + " failed: " + failure, failure);
        }
        if (failure instanceof PlannerInvariantException e) {
          throw new PlannerInvariantException(label + ": " + e.getMessage(), e);
        }
        throw failure;
      }
      if (root == null) {
        throw new PlannerInvariantException(label + " returned no plan");
      }
      boolean changed = root != before;
      if (changed) {
        lastChanged = label;
      }
      entries.add(
          new OptimizerTrace.Entry(
              i + 1,
              step.name(),
              step.nativePass(),
              step.status(),
              step.origin()
                  .map(origin -> new OptimizerTrace.Rule(origin, rule.placement().orElseThrow())),
              changed,
              context.takeReasons()));
      Optional<PlanValidator.Checkpoint> checkpoint = sequence.checkpointAfter(i);
      if (checkpoint.isPresent()) {
        validate(
            new LogicalPlan(root, reference.result()), planning, checkpoint.get(), lastChanged);
      }
    }
    LogicalPlan plan = new LogicalPlan(root, reference.result());
    if (context.estimates(root).isPresent()) {
      plan = plan.withEstimates(context.estimates(root).get());
    } else if (context.estimatesAttached()) {
      throw new PlannerInvariantException(
          lastChanged + ": changed the plan after estimate attach, so its estimates would be lost");
    }
    if (context.estimator().isPresent()) {
      // The order of each scan's predicate stages, from native's selectivities.
      plan = ScanPredicateEstimates.attach(plan, context.estimator().get());
    }
    validate(plan, planning, PlanValidator.Checkpoint.PHYSICAL_MAPPING, lastChanged);
    return new OptimizedPlan(plan, new OptimizerTrace(context.statisticsState(), entries));
  }

  private static boolean holds(PassSequence sequence, Class<? extends OptimizerRule> rule) {
    for (PassSequence.Step step : sequence.steps()) {
      if (rule.isInstance(step.rule())) {
        return true;
      }
    }
    return false;
  }

  private static void validate(
      LogicalPlan plan,
      StatementPlanning planning,
      PlanValidator.Checkpoint checkpoint,
      String lastChanged) {
    try {
      PlanValidator.validate(plan, planning, checkpoint);
    } catch (PlannerInvariantException e) {
      throw new PlannerInvariantException(lastChanged + ": " + e.getMessage(), e);
    }
  }
}
