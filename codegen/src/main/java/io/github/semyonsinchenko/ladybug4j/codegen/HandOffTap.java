package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;

/**
 * The tap between an adaptive region's input and its current path (the scalar operators or the
 * adopt-mode generated state). It forwards a batch, and once per morsel it lets the region flush
 * its measurements, request compilation, warm a cold stage, and choose the path of the morsel. On
 * the interpreted path it also lets the region warm a cold stage once per {@link
 * #WARM_POINT_BATCHES} batches inside a morsel, so a class published while a long morsel runs is
 * warm for the next one. When the chosen path is not the running one, the batch is stashed, the
 * running path is unwound with {@code false}, and the region replays the batch into the other path,
 * so every batch of a morsel runs on one path. The replay restores the batch's multiplicity: an
 * operator of the other path resets the multiplicity to its own last input's before it pulls.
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
  private long stashedMultiplicity = 1;
  private boolean handOff;
  private int path = AdaptiveRegion.INTERPRETED;
  private int wanted = AdaptiveRegion.INTERPRETED;
  private boolean disabled;
  private GeneratedRegionState dry;
  private boolean pending;
  private boolean passed;
  private ExpressionEvaluationException error;
  private java.util.function.LongSupplier clock;
  private long inputNanos;
  private boolean timed = true;
  private int sinceWarmPoint;

  /** Batches of one morsel between two warm-up points inside it. */
  static final int WARM_POINT_BATCHES = 1_024;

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

  /** Whether the running path was unwound to hand the stashed batch to the other path. */
  boolean handOff() {
    return handOff;
  }

  /** The path the stashed batch of a hand-off is for. */
  int wanted() {
    return wanted;
  }

  void clearHandOff() {
    handOff = false;
  }

  /** Whether the region times its current call: the tap reads the clock only then. */
  void timed(boolean timed) {
    this.timed = timed;
  }

  /** The worker runs {@code path} from the next batch on. */
  void path(int path) {
    this.path = path;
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
      // The path that now pulls set the multiplicity it saved at its own last pull before calling
      // the tap; the stashed batch keeps the multiplicity its source published with it.
      worker.resultSet().setMultiplicity(stashedMultiplicity);
      countBatch();
      return true;
    }
    boolean pulled;
    if (timed) {
      long start = clock.getAsLong();
      pulled = input.getNextTuple();
      inputNanos += clock.getAsLong() - start;
    } else {
      pulled = input.getNextTuple();
    }
    if (!pulled) {
      return false;
    }
    long morsel = worker.morselCount();
    if (morsel != lastMorsel) {
      lastMorsel = morsel;
      int next = state.morselBoundary();
      if (!disabled) {
        if (state.verify()) {
          if (dry == null && state.published() != null) {
            dry = state.startVerification();
          }
        } else if (next != path) {
          stashed = true;
          stashedMultiplicity = worker.resultSet().multiplicity();
          handOff = true;
          wanted = next;
          return false;
        } else if (path == AdaptiveRegion.INTERPRETED) {
          warmUp();
        }
      }
      sinceWarmPoint = 0;
    } else if (path == AdaptiveRegion.INTERPRETED
        && dry == null
        && !disabled
        && ++sinceWarmPoint >= WARM_POINT_BATCHES) {
      sinceWarmPoint = 0;
      warmUp();
    }
    if (dry != null) {
      return evaluateDry();
    }
    countBatch();
    return true;
  }

  private void warmUp() {
    if (timed) {
      long warmStart = clock.getAsLong();
      state.warmUp();
      // The warm-up is reported apart, so it is excluded from the region's time.
      inputNanos += clock.getAsLong() - warmStart;
    } else {
      state.warmUp();
    }
  }

  private void countBatch() {
    if (path == AdaptiveRegion.INTERPRETED) {
      state.interpretedBatch(timed);
    } else {
      state.generatedBatch(timed);
    }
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
    state.interpretedBatch(timed);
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
