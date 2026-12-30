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

  /**
   * The measured path choice workers follow per morsel, in both directions, shared by every worker
   * and execution of the statement; {@code null} when a worker adopts a published stage once and
   * keeps it.
   */
  default PathChoice choice() {
    return null;
  }

  /**
   * Whether the published stage's classes are warm (C2-compiled and settled), so measured time on
   * it may decide the path. A cold stage runs only on morsels {@link #claimCold claimed} for its
   * warm-up.
   */
  default boolean warm() {
    return true;
  }

  /**
   * Claims the next morsel of a cold stage for its warm-up: succeeds for at most one worker at a
   * time and only while the warm-up's extra time is within its share of the binding's interpreted
   * time. A successful claim is released with {@link #releaseCold}.
   */
  default boolean claimCold() {
    return false;
  }

  /** Releases a claim of {@link #claimCold}. */
  default void releaseCold() {}

  /**
   * Reports a cold stage's work since the last flush: {@code calls} calls into the stage over
   * {@code rows} rows, which took {@code nanos} (untimed batches priced at the timed average), and
   * cost {@code extraNanos} more than the interpreted path's average would have.
   */
  default void addCold(long nanos, long extraNanos, long calls, long rows) {}
}
