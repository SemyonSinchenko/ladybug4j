package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * How one operator's generated stage is bound for one execution: the stage a worker adopts and, in
 * adaptive mode, the measured-time trigger that requests its compilation. A code generation backend
 * implements it per operator and publishes it through {@link StageBindings#operatorStages()}; the
 * processor never depends on the backend.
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

  /** The interpreted path in {@link #addPath} and {@link #average}. */
  int INTERPRETED = 0;

  /** The generated path in {@link #addPath} and {@link #average}. */
  int GENERATED = 1;

  /**
   * Whether workers choose per morsel between a published stage and the interpreted path by
   * measured time, in both directions; otherwise a worker adopts a published stage once and keeps
   * it.
   */
  default boolean measured() {
    return false;
  }

  /**
   * Counts one morsel boundary at which a worker chooses a path, over every worker and execution,
   * and returns the count: the exploration schedule of {@link #measured()} bindings.
   */
  default long nextMorsel() {
    return 0;
  }

  /** Adds one worker's timed batches of {@code path} and their time, at a flush. */
  default void addPath(int path, long nanos, long batches) {}

  /** The decaying average time per batch of {@code path}, or NaN before any sample. */
  default double average(int path) {
    return Double.NaN;
  }
}
