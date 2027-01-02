package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The ordered pipeline of {@link Optimizer}: a declared list of {@link OptimizerRule} steps. The
 * default sequence is the native {@code v0.22.1} {@code Optimizer::optimize} passes in native
 * order, with the Ladybug4j steps at their documented positions. Join order and the planner SIP
 * prohibitions run first, because native takes them inside its statistics-aware planner; the
 * existence rewrite runs after top-k and before the second relationship-count run; native {@code
 * CardinalityUpdater} becomes estimate attach and always runs. Native passes not implemented in
 * this stage are placeholders.
 *
 * <p>Every step is an {@link OptimizerRule}, the interface plugin rules implement; what only the
 * sequence knows about a step (native or Ladybug4j, its status, the origin of a configured rule)
 * lives in its {@link Step}. Checkpoints belong to positions of the sequence, not to rules, so a
 * replaced or inserted step cannot move or drop them: the flatten-free checkpoint closes the phase
 * before {@code FactorizationRewriter} and the factorized checkpoint follows it. {@link
 * OptimizerRules#sequence()} adds configured rules at their placements.
 *
 * <p>Lifetime: immutable configuration ({@code IMMUTABLE_PLAN}).
 */
public final class PassSequence {

  /**
   * Whether a step is implemented, implemented with disclosed placeholder sub-rules ({@link
   * OptimizerContracts#placeholderSubRules}), or a disclosed no-op placeholder.
   */
  public enum Status {
    IMPLEMENTED,
    PARTIAL,
    PLACEHOLDER
  }

  /**
   * One step: {@code rule}, whether it is a native pass rather than a Ladybug4j step, its status,
   * and for a configured rule its origin.
   */
  public record Step(
      OptimizerRule rule,
      boolean nativePass,
      Status status,
      Optional<OptimizerTrace.RuleOrigin> origin) {

    public Step {
      Objects.requireNonNull(rule, "rule");
      Objects.requireNonNull(status, "status");
      Objects.requireNonNull(origin, "origin");
    }

    /** An implemented native pass. */
    static Step nativePass(OptimizerRule rule) {
      return new Step(rule, true, Status.IMPLEMENTED, Optional.empty());
    }

    /** A native pass with disclosed placeholder sub-rules. */
    static Step partial(OptimizerRule rule) {
      return new Step(rule, true, Status.PARTIAL, Optional.empty());
    }

    /** A native pass this stage does not implement. */
    static Step placeholder(String nativeName) {
      return new Step(PlaceholderPass.of(nativeName), true, Status.PLACEHOLDER, Optional.empty());
    }

    /** A Ladybug4j step of the sequence itself. */
    public static Step ladybug4j(OptimizerRule rule) {
      return new Step(rule, false, Status.IMPLEMENTED, Optional.empty());
    }

    /** A configured rule of {@code origin}. */
    static Step configured(OptimizerRule rule, OptimizerTrace.RuleOrigin origin) {
      return new Step(rule, false, Status.IMPLEMENTED, Optional.of(origin));
    }

    /** The rule's name. */
    public String name() {
      return rule.name();
    }
  }

  private static final PassSequence NATIVE_ORDER = nativeSequence();

  private final List<Step> steps;

  /** The checkpoint validated right after the step at the same index, or {@code null}. */
  private final List<PlanValidator.Checkpoint> checkpointsAfter;

  private PassSequence(List<Step> steps, List<PlanValidator.Checkpoint> checkpointsAfter) {
    this.steps = List.copyOf(steps);
    this.checkpointsAfter = Collections.unmodifiableList(new ArrayList<>(checkpointsAfter));
  }

  private static PassSequence nativeSequence() {
    List<Step> steps =
        List.of(
            Step.ladybug4j(new JoinOrderStep()),
            Step.ladybug4j(new PlannerSipProhibitions()),
            Step.nativePass(new RemoveFactorizationRewriter()),
            Step.nativePass(new CorrelatedSubqueryUnnestSolver()),
            Step.nativePass(new RemoveUnnecessaryJoinOptimizer()),
            Step.placeholder("UnwindDedupOptimizer"),
            Step.partial(new CountRelTableOptimizer()),
            Step.placeholder("ForeignJoinPushDownOptimizer"),
            Step.nativePass(new BoolFoldingOptimizer()),
            Step.ladybug4j(new EmptyLimitFolding()),
            Step.nativePass(new GroupKeyPredicatePushDownOptimizer()),
            Step.partial(new FilterPushDownOptimizer()),
            Step.partial(new ProjectionPushDownOptimizer()),
            Step.placeholder("OrderByPushDownOptimizer"),
            Step.nativePass(new LimitPushDownOptimizer()),
            Step.partial(new HashJoinSipOptimizer()),
            Step.nativePass(new TopKOptimizer()),
            Step.ladybug4j(new ExistenceRewriter()),
            Step.placeholder("CountRelTableOptimizer"),
            Step.nativePass(new AggKeyDependencyOptimizer()),
            Step.nativePass(new RemoveUnnecessaryDistinctOptimizer()),
            Step.ladybug4j(new UniqueKeysByMultiplicity()),
            Step.nativePass(new FactorizationRewriter()),
            Step.nativePass(new RemoveUnnecessaryOrderByOptimizer()),
            Step.ladybug4j(new TimeRespectingResultForm()),
            Step.nativePass(new EstimateAttach()));
    List<PlanValidator.Checkpoint> checkpoints = new ArrayList<>();
    for (int i = 0; i < steps.size(); i++) {
      checkpoints.add(null);
    }
    for (int i = 0; i < steps.size(); i++) {
      if (steps.get(i).rule() instanceof FactorizationRewriter) {
        checkpoints.set(i - 1, PlanValidator.Checkpoint.FLATTEN_FREE);
        checkpoints.set(i, PlanValidator.Checkpoint.FACTORIZED);
      }
    }
    return new PassSequence(steps, checkpoints);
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
            : new JoinOrderStep(
                true,
                false,
                false,
                false,
                false,
                false,
                false,
                false,
                false,
                JoinOrderStep.CorrelatedDomains.CAPPED,
                false,
                false,
                false,
                false,
                false));
  }

  /**
   * A custom pipeline of Ladybug4j steps without intermediate checkpoints; only the
   * before-physical-mapping checkpoint at the end runs. Prefer {@link #replace}, {@link
   * #insertBefore}, and {@link #insertAfter}, which keep the checkpoints at their positions.
   */
  public static PassSequence of(List<OptimizerRule> rules) {
    List<Step> steps = new ArrayList<>();
    List<PlanValidator.Checkpoint> none = new ArrayList<>();
    for (OptimizerRule rule : rules) {
      steps.add(Step.ladybug4j(rule));
      none.add(null);
    }
    return new PassSequence(steps, none);
  }

  /**
   * This pipeline with the rule of the first step named {@code name} replaced by {@code rule}; the
   * step keeps its kind and status, and a checkpoint after it stays there.
   *
   * @throws IllegalArgumentException when no step has that name
   */
  public PassSequence replace(String name, OptimizerRule rule) {
    return replace(name, 0, rule);
  }

  /**
   * This pipeline with the rule of the step named {@code name} at zero-based {@code occurrence}
   * replaced by {@code rule}, for a native pass that runs more than once.
   *
   * @throws IllegalArgumentException when fewer steps have that name
   */
  public PassSequence replace(String name, int occurrence, OptimizerRule rule) {
    List<Step> replaced = new ArrayList<>(steps);
    int index = indexOf(name, occurrence);
    Step old = replaced.get(index);
    replaced.set(index, new Step(rule, old.nativePass(), old.status(), old.origin()));
    return new PassSequence(replaced, checkpointsAfter);
  }

  /**
   * This pipeline with {@code rule} inserted as a Ladybug4j step right before the first step named
   * {@code name}. The inserted position has no checkpoint of its own; the next checkpoint validates
   * its output.
   *
   * @throws IllegalArgumentException when no step has that name
   */
  public PassSequence insertBefore(String name, OptimizerRule rule) {
    return insertBefore(name, Step.ladybug4j(rule));
  }

  private PassSequence insertBefore(String name, Step step) {
    int index = indexOf(name, 0);
    List<Step> inserted = new ArrayList<>(steps);
    inserted.add(index, step);
    List<PlanValidator.Checkpoint> checkpoints = new ArrayList<>(checkpointsAfter);
    checkpoints.add(index, null);
    return new PassSequence(inserted, checkpoints);
  }

  /**
   * This pipeline with {@code rule} inserted as a Ladybug4j step right after the first step named
   * {@code name}. A checkpoint after the named step moves behind the inserted one, so it still
   * closes its phase.
   *
   * @throws IllegalArgumentException when no step has that name
   */
  public PassSequence insertAfter(String name, OptimizerRule rule) {
    return insertAt(indexOf(name, 0) + 1, Step.ladybug4j(rule));
  }

  private PassSequence insertAt(int index, Step step) {
    List<Step> inserted = new ArrayList<>(steps);
    inserted.add(index, step);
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
   * @throws IllegalArgumentException when the rule has no placement or no step has the anchor's
   *     name
   */
  PassSequence withRule(OptimizerRule rule, OptimizerTrace.RuleOrigin origin) {
    OptimizerRule.Placement placement =
        rule.placement()
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "optimizer rule '" + rule.name() + "' has no placement"));
    Step step = Step.configured(rule, origin);
    if (placement.side() == OptimizerRule.Placement.Side.BEFORE) {
      return insertBefore(placement.anchor(), step);
    }
    int index = indexOf(placement.anchor(), 0) + 1;
    while (index < steps.size()
        && steps.get(index).origin().isPresent()
        && steps.get(index).rule().placement().equals(Optional.of(placement))) {
      index++;
    }
    return insertAt(index, step);
  }

  /** The rule of the first step named {@code name}. */
  OptimizerRule named(String name) {
    return steps.get(indexOf(name, 0)).rule();
  }

  private int indexOf(String name, int occurrence) {
    int seen = 0;
    for (int i = 0; i < steps.size(); i++) {
      if (steps.get(i).name().equals(name) && seen++ == occurrence) {
        return i;
      }
    }
    throw new IllegalArgumentException("no pass named " + name + " at occurrence " + occurrence);
  }

  public List<Step> steps() {
    return steps;
  }

  /**
   * The checkpoint validated right after the step at {@code index}, if any. In the native order the
   * flatten-free checkpoint follows the step right before {@code FactorizationRewriter}, and the
   * after-factorization checkpoint follows {@code FactorizationRewriter}.
   */
  public Optional<PlanValidator.Checkpoint> checkpointAfter(int index) {
    return Optional.ofNullable(checkpointsAfter.get(index));
  }

  /** The native passes in order, as native {@code Optimizer::optimize} runs them. */
  public List<String> nativePassNames() {
    List<String> names = new ArrayList<>();
    for (Step step : steps) {
      if (step.nativePass()) {
        names.add(step.name());
      }
    }
    return names;
  }
}
