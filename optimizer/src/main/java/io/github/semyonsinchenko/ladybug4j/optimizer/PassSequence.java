package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * The fixed ordered pipeline of {@link Optimizer}: the native {@code v0.22.1} {@code
 * Optimizer::optimize} passes in native order, with the Ladybug4j steps at their documented
 * positions. Join order and the planner SIP prohibitions run first, because native takes them
 * inside its statistics-aware planner; the existence rewrite runs after top-k and before the second
 * relationship-count run; native {@code CardinalityUpdater} becomes estimate attach and always
 * runs. Native passes not implemented in this stage are placeholders.
 *
 * <p>Checkpoints belong to positions of the sequence, not to pass objects, so a replaced or
 * inserted pass cannot move or drop them. {@link OptimizerRules#sequence()} adds configured rules
 * to this sequence at their anchors.
 *
 * <p>Lifetime: immutable configuration ({@code IMMUTABLE_PLAN}).
 */
public final class PassSequence {

  private static final PassSequence NATIVE_ORDER = nativeSequence();

  private final List<OptimizerPass> passes;

  /** The checkpoint validated right after the pass at the same index, or {@code null}. */
  private final List<PlanValidator.Checkpoint> checkpointsAfter;

  private PassSequence(
      List<OptimizerPass> passes, List<PlanValidator.Checkpoint> checkpointsAfter) {
    this.passes = List.copyOf(passes);
    this.checkpointsAfter = Collections.unmodifiableList(new ArrayList<>(checkpointsAfter));
  }

  private static PassSequence nativeSequence() {
    List<OptimizerPass> passes =
        List.of(
            new JoinOrderStep(),
            new PlannerSipProhibitions(),
            new RemoveFactorizationRewriter(),
            new CorrelatedSubqueryUnnestSolver(),
            new RemoveUnnecessaryJoinOptimizer(),
            PlaceholderPass.of("UnwindDedupOptimizer"),
            new CountRelTableOptimizer(),
            PlaceholderPass.of("ForeignJoinPushDownOptimizer"),
            new BoolFoldingOptimizer(),
            new GroupKeyPredicatePushDownOptimizer(),
            new FilterPushDownOptimizer(),
            new ProjectionPushDownOptimizer(),
            PlaceholderPass.of("OrderByPushDownOptimizer"),
            new LimitPushDownOptimizer(),
            new HashJoinSipOptimizer(),
            new TopKOptimizer(),
            new ExistenceRewriter(),
            PlaceholderPass.of("CountRelTableOptimizer"),
            PlaceholderPass.of("AggKeyDependencyOptimizer"),
            new RemoveUnnecessaryDistinctOptimizer(),
            new UniqueKeysByMultiplicity(),
            new FactorizationRewriter(),
            new RemoveUnnecessaryOrderByOptimizer(),
            new TimeRespectingResultForm(),
            new EstimateAttach());
    List<PlanValidator.Checkpoint> checkpoints = new ArrayList<>();
    for (int i = 0; i < passes.size(); i++) {
      checkpoints.add(null);
    }
    for (int i = 0; i < passes.size(); i++) {
      if (passes.get(i) instanceof FactorizationRewriter) {
        checkpoints.set(i - 1, PlanValidator.Checkpoint.FLATTEN_FREE);
        checkpoints.set(i, PlanValidator.Checkpoint.FACTORIZED);
      }
    }
    return new PassSequence(passes, checkpoints);
  }

  /** The optimizer's pipeline. */
  public static PassSequence nativeOrder() {
    return NATIVE_ORDER;
  }

  /**
   * This pipeline with its join-order step tracing every retained subplan of every query graph,
   * with planning cardinality and cost, as reason lines.
   */
  public PassSequence withJoinOrderSubplanTrace() {
    return replace(
        "JoinOrder",
        named("JoinOrder") instanceof JoinOrderStep step
            ? step.withSubplanTrace()
            : new JoinOrderStep(true, false, false, false, false, false, false, false));
  }

  /**
   * A custom pipeline without intermediate checkpoints; only the before-physical-mapping checkpoint
   * at the end runs. Prefer {@link #replace}, {@link #insertBefore}, and {@link #insertAfter},
   * which keep the checkpoints at their positions.
   */
  public static PassSequence of(List<OptimizerPass> passes) {
    List<PlanValidator.Checkpoint> none = new ArrayList<>();
    for (int i = 0; i < passes.size(); i++) {
      none.add(null);
    }
    return new PassSequence(passes, none);
  }

  /**
   * This pipeline with the first pass named {@code name} replaced by {@code pass}. A checkpoint
   * after the replaced position stays there.
   *
   * @throws IllegalArgumentException when no pass has that name
   */
  public PassSequence replace(String name, OptimizerPass pass) {
    return replace(name, 0, pass);
  }

  /**
   * This pipeline with the pass named {@code name} at zero-based {@code occurrence} replaced by
   * {@code pass}, for a native pass that runs more than once.
   *
   * @throws IllegalArgumentException when fewer passes have that name
   */
  public PassSequence replace(String name, int occurrence, OptimizerPass pass) {
    List<OptimizerPass> replaced = new ArrayList<>(passes);
    replaced.set(indexOf(name, occurrence), pass);
    return new PassSequence(replaced, checkpointsAfter);
  }

  /**
   * This pipeline with {@code pass} inserted right before the first pass named {@code name}. The
   * inserted position has no checkpoint of its own; the next checkpoint validates its output.
   *
   * @throws IllegalArgumentException when no pass has that name
   */
  public PassSequence insertBefore(String name, OptimizerPass pass) {
    int index = indexOf(name, 0);
    List<OptimizerPass> inserted = new ArrayList<>(passes);
    inserted.add(index, pass);
    List<PlanValidator.Checkpoint> checkpoints = new ArrayList<>(checkpointsAfter);
    checkpoints.add(index, null);
    return new PassSequence(inserted, checkpoints);
  }

  /**
   * This pipeline with {@code pass} inserted right after the first pass named {@code name}. A
   * checkpoint after the named pass moves behind the inserted pass, so it still closes its phase.
   *
   * @throws IllegalArgumentException when no pass has that name
   */
  public PassSequence insertAfter(String name, OptimizerPass pass) {
    int index = indexOf(name, 0) + 1;
    List<OptimizerPass> inserted = new ArrayList<>(passes);
    inserted.add(index, pass);
    List<PlanValidator.Checkpoint> checkpoints = new ArrayList<>(checkpointsAfter);
    checkpoints.add(index, checkpoints.get(index - 1));
    checkpoints.set(index - 1, null);
    return new PassSequence(inserted, checkpoints);
  }

  /**
   * This pipeline with the configured rule {@code rule} at its placement: right before its anchor,
   * or after its anchor and the rules already placed after it, so rules at one anchor run in the
   * order they are added. A checkpoint after the anchor moves behind the rule, as {@link
   * #insertAfter} moves it.
   *
   * @throws IllegalArgumentException when no pass has the anchor's name
   */
  PassSequence withRule(RulePass rule) {
    OptimizerRule.Placement placement = rule.rule().placement();
    if (placement.side() == OptimizerRule.Placement.Side.BEFORE) {
      return insertBefore(placement.anchor(), rule);
    }
    int index = indexOf(placement.anchor(), 0) + 1;
    while (index < passes.size()
        && passes.get(index) instanceof RulePass placed
        && placed.rule().placement().equals(placement)) {
      index++;
    }
    List<OptimizerPass> inserted = new ArrayList<>(passes);
    inserted.add(index, rule);
    List<PlanValidator.Checkpoint> checkpoints = new ArrayList<>(checkpointsAfter);
    checkpoints.add(index, checkpoints.get(index - 1));
    checkpoints.set(index - 1, null);
    return new PassSequence(inserted, checkpoints);
  }

  /** The first pass named {@code name}. */
  OptimizerPass named(String name) {
    return passes.get(indexOf(name, 0));
  }

  private int indexOf(String name, int occurrence) {
    int seen = 0;
    for (int i = 0; i < passes.size(); i++) {
      if (passes.get(i).nativeName().equals(name) && seen++ == occurrence) {
        return i;
      }
    }
    throw new IllegalArgumentException("no pass named " + name + " at occurrence " + occurrence);
  }

  public List<OptimizerPass> passes() {
    return passes;
  }

  /**
   * The checkpoint validated right after the pass at {@code index}, if any. In the native order the
   * flatten-free checkpoint follows the pass right before {@code FactorizationRewriter}, the second
   * {@code CountRelTableOptimizer} run, and the after-factorization checkpoint follows {@code
   * FactorizationRewriter}.
   */
  public Optional<PlanValidator.Checkpoint> checkpointAfter(int index) {
    return Optional.ofNullable(checkpointsAfter.get(index));
  }

  /** The native passes in order, as native {@code Optimizer::optimize} runs them. */
  public List<String> nativePassNames() {
    List<String> names = new ArrayList<>();
    for (OptimizerPass pass : passes) {
      if (pass.isNative()) {
        names.add(pass.nativeName());
      }
    }
    return names;
  }
}
