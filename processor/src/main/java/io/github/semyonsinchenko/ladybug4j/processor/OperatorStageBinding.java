package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * How one operator's generated stage is bound for one execution (change 136): the stage a worker
 * adopts and, in adaptive mode, the measured-time trigger that requests its compilation. A code
 * generation backend implements it per operator and publishes it through {@link
 * StageBindings#operatorStages()}; the processor never depends on the backend.
 *
 * <p>In interpreted, eager and tiered modes {@link #current} is fixed for the execution. In
 * adaptive mode it turns from {@code null} to a factory once the compile service publishes one, and
 * a worker reads it at the first batch of each morsel.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: one operator of one prepared statement ({@code IMMUTABLE_PLAN} for the plan data);
 * thread-safe.
 */
public interface OperatorStageBinding {

  /**
   * The stage factory a worker uses from its next morsel on, or {@code null} to run interpreted.
   */
  OperatorStage.Factory current();

  /** Whether workers time their interpreted batches for the adaptive trigger. */
  boolean timed();

  /** The clock of timed batches, in nanoseconds; a deterministic tick clock in tests. */
  long nanoTime();

  /**
   * Adds one worker's unreported interpreted time and batches, at most once per morsel or per
   * {@link OperatorStageTap#FLUSH_BATCHES} batches; requests a compilation once the operator's
   * total over every execution of its statement reaches the adaptive budget.
   */
  void addInterpreted(long nanos, long batches, ExecutionContext execution);
}
