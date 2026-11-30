package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;

/**
 * The tap between an adaptive region's input and its scalar operators (design D2). It forwards a
 * batch, and once per morsel it lets the region flush its batch count, request compilation, and
 * look at the published stage. When a stage is published and the worker is still interpreted, the
 * batch is stashed, the scalar chain is unwound with {@code false}, and the region replays the
 * batch into the adopt-mode generated state, so every batch of a morsel runs on one path.
 *
 * <p>In verification mode the scalar chain keeps driving: the tap evaluates the dry generated state
 * on every batch after the switch and the region compares the outcomes.
 *
 * <p>Lifetime: one worker of one task ({@code WORKER_LOCAL}); closes nothing.
 */
final class HandOffTap implements OperatorLocalState {

  private final WorkerContext worker;
  private final OperatorLocalState input;
  private AdaptiveRegionState state;
  private long lastMorsel;
  private boolean stashed;
  private boolean handOff;
  private boolean switched;
  private boolean disabled;
  private GeneratedRegionState dry;
  private boolean pending;
  private boolean passed;
  private ExpressionEvaluationException error;
  private java.util.function.LongSupplier clock;
  private long inputNanos;

  HandOffTap(WorkerContext worker, OperatorLocalState input) {
    this.worker = worker;
    this.input = input;
  }

  void attach(AdaptiveRegionState state) {
    this.state = state;
    this.clock = state.clock();
  }

  /** The time spent pulling the input since the last call, which the region does not own. */
  long takeInputNanos() {
    long taken = inputNanos;
    inputNanos = 0;
    return taken;
  }

  /** Whether the scalar chain was unwound to hand the stashed batch to the generated state. */
  boolean handOff() {
    return handOff;
  }

  void clearHandOff() {
    handOff = false;
  }

  /** The worker starts generated from its first batch; the tap forwards without checking. */
  void startedGenerated() {
    switched = true;
  }

  /** Starts verification from the next batch on, over {@code dry}. */
  void verifying(GeneratedRegionState dry) {
    this.dry = dry;
  }

  /** Stops further switch attempts after an adopt mismatch; the worker stays interpreted. */
  void disable() {
    disabled = true;
  }

  @Override
  public boolean getNextTuple() {
    if (stashed) {
      stashed = false;
      return true;
    }
    if (switched) {
      return input.getNextTuple();
    }
    long start = clock.getAsLong();
    boolean pulled = input.getNextTuple();
    inputNanos += clock.getAsLong() - start;
    if (!pulled) {
      return false;
    }
    long morsel = worker.morselCount();
    if (morsel != lastMorsel) {
      lastMorsel = morsel;
      state.morselBoundary();
      if (!disabled) {
        if (state.published() != null) {
          if (state.verify()) {
            if (dry == null) {
              dry = state.startVerification();
            }
          } else {
            stashed = true;
            handOff = true;
            return false;
          }
        }
      }
    }
    if (dry != null) {
      return evaluateDry();
    }
    state.interpretedBatch();
    return true;
  }

  private boolean evaluateDry() {
    if (pending) {
      requireDropped();
    }
    error = null;
    try {
      passed = dry.evaluateBatch();
    } catch (ExpressionEvaluationException failure) {
      error = failure;
      passed = false;
    }
    pending = true;
    state.interpretedBatch();
    return true;
  }

  /** A scalar operator pulled again after a batch the generated dry state kept or failed. */
  void requireDropped() {
    pending = false;
    if (error != null) {
      throw state.verificationFailure(
          "the generated stage failed at row " + error.row() + ", scalar did not");
    }
    if (passed) {
      throw state.verificationFailure(
          "the generated stage kept a batch the scalar filters dropped");
    }
  }

  boolean pending() {
    return pending;
  }

  void clearPending() {
    pending = false;
  }

  ExpressionEvaluationException error() {
    return error;
  }

  boolean passed() {
    return passed;
  }

  GeneratedRegionState dry() {
    return dry;
  }

  @Override
  public void close() {}
}
