package io.github.semyonsinchenko.ladybug4j.optimizer;

import java.util.ArrayList;
import java.util.List;

/**
 * The fixed ordered pipeline of {@link Optimizer} (design D3, D5): the native {@code v0.21.1}
 * {@code Optimizer::optimize} passes in native order, with the Ladybug4j steps at their documented
 * positions. Join order and the planner SIP prohibitions run first, because native takes them
 * inside its statistics-aware planner; the existence rewrite runs after top-k and before the second
 * relationship-count run; native {@code CardinalityUpdater} becomes estimate attach and always
 * runs. Native passes not implemented in this stage are placeholders.
 *
 * <p>Lifetime: immutable configuration ({@code IMMUTABLE_PLAN}).
 */
public final class PassSequence {

  private static final PassSequence NATIVE_ORDER =
      new PassSequence(
          List.of(
              new JoinOrderStep(),
              new PlannerSipProhibitions(),
              new RemoveFactorizationRewriter(),
              PlaceholderPass.of("CorrelatedSubqueryUnnestSolver"),
              new RemoveUnnecessaryJoinOptimizer(),
              PlaceholderPass.of("UnwindDedupOptimizer"),
              new CountRelTableOptimizer(),
              PlaceholderPass.of("ForeignJoinPushDownOptimizer"),
              new BoolFoldingOptimizer(),
              PlaceholderPass.of("GroupKeyPredicatePushDownOptimizer"),
              new FilterPushDownOptimizer(),
              new ProjectionPushDownOptimizer(),
              PlaceholderPass.of("OrderByPushDownOptimizer"),
              new LimitPushDownOptimizer(),
              new HashJoinSipOptimizer(),
              new TopKOptimizer(),
              new ExistenceRewriter(),
              PlaceholderPass.of("CountRelTableOptimizer"),
              new FactorizationRewriter(),
              PlaceholderPass.of("AggKeyDependencyOptimizer"),
              new RemoveUnnecessaryDistinctOptimizer(),
              new RemoveUnnecessaryOrderByOptimizer(),
              new EstimateAttach()));

  private final List<OptimizerPass> passes;

  private PassSequence(List<OptimizerPass> passes) {
    this.passes = List.copyOf(passes);
  }

  /** The optimizer's pipeline. */
  public static PassSequence nativeOrder() {
    return NATIVE_ORDER;
  }

  /** A custom pipeline, for tests that inject or replace a pass. */
  public static PassSequence of(List<OptimizerPass> passes) {
    return new PassSequence(passes);
  }

  public List<OptimizerPass> passes() {
    return passes;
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
