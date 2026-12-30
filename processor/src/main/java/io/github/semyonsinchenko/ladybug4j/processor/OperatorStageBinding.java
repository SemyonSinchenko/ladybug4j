package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * How one operator's generated stage (key hashing, aggregate updates, top-k key encoding) is bound
 * for one execution; see {@link MeasuredStageBinding}. Published through {@link
 * StageBindings#operatorStages()}.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: one operator of one prepared statement ({@code IMMUTABLE_PLAN} for the plan data);
 * thread-safe.
 */
public interface OperatorStageBinding extends MeasuredStageBinding<OperatorStage> {

  @Override
  OperatorStage.Factory current();
}
