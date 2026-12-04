package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.util.List;

/**
 * The worker-local state of one adaptive region (design D2): the region's scalar operator states
 * over a {@link HandOffTap}, the batch counting that feeds the adaptive trigger, and the switch to
 * an adopt-mode {@link GeneratedRegionState} at a morsel boundary.
 *
 * <p>The interpreted path counts each batch it evaluates and measures the time the region's own
 * operators spend on it: one clock read pair per batch around the scalar chain, minus the time the
 * tap spent pulling the input (change 151.2). It adds the unreported deltas to the region's shared
 * totals once per morsel or per 1 024 batches, so no shared write happens per batch, and requests
 * compilation once the time reaches the adaptive time budget. The switch happens at most once per
 * worker and region, never inside a morsel. In verification mode the scalar chain keeps driving and
 * a dry generated state is compared on every later batch.
 *
 * <p>Lifetime: one worker of one task ({@code WORKER_LOCAL}); {@link #close()} closes the generated
 * states first, then the scalar states in reverse order, exactly once.
 */
final class AdaptiveRegionState implements OperatorLocalState {

  private static final int FLUSH_BATCHES = 1_024;

  private final AdaptiveRegionStage stage;
  private final AdaptiveRegion region;
  private final HandOffTap tap;
  private final List<OperatorLocalState> scalar;
  private final OperatorLocalState scalarLast;
  private final WorkerContext worker;
  private final OperatorProfile profile;
  private final CodegenOptions options;
  private final CompileService service;
  private final int firstOperator;
  private final int pipeline;

  private GeneratedRegionState generated;
  private GeneratedRegionState dry;

  /** The fused update of the sink this region feeds (change 136), or {@code null}. */
  private FusedAggregateUpdate fusedUpdate;

  private OperatorLocalState current;
  private final java.util.function.LongSupplier clock;
  private final long budgetNanos;
  private long localBatches;
  private long reportedBatches;
  private long localNanos;
  private long reportedNanos;
  private boolean closed;

  AdaptiveRegionState(
      AdaptiveRegionStage stage,
      HandOffTap tap,
      List<OperatorLocalState> scalar,
      WorkerContext worker,
      CodegenOptions options,
      CompileService service) {
    this.stage = stage;
    this.region = stage.region;
    this.tap = tap;
    this.scalar = scalar;
    this.scalarLast = scalar.getLast();
    this.current = scalarLast;
    this.worker = worker;
    this.profile = worker.profile();
    this.options = options;
    this.service = service;
    this.firstOperator = region.compilation.region.operatorIds().getFirst();
    this.pipeline = worker.pipeline().id();
    // A harness without a compile service measures with the system clock.
    this.clock = service == null ? System::nanoTime : service.clock();
    this.budgetNanos = options.adaptiveTimeBudget().toNanos();
  }

  /** Sets the fused update the adopted generated state attaches to; before {@link #start()}. */
  void fusedUpdate(FusedAggregateUpdate update) {
    this.fusedUpdate = update;
  }

  /** The clock the tap measures its input pulls with. */
  java.util.function.LongSupplier clock() {
    return clock;
  }

  /** Starts the worker on the published path, or on the scalar chain when nothing is published. */
  void start() {
    GeneratedRegionStage published = region.published();
    if (published == null) {
      return;
    }
    if (verify()) {
      tap.verifying(startVerification());
    } else {
      adopt(published);
    }
  }

  @Override
  public boolean getNextTuple() {
    while (true) {
      boolean produced;
      try {
        if (current == scalarLast) {
          long start = clock.getAsLong();
          produced = current.getNextTuple();
          long own = clock.getAsLong() - start - tap.takeInputNanos();
          if (own > 0) {
            localNanos += own;
          }
        } else {
          produced = current.getNextTuple();
        }
      } catch (QueryExecutionException failure) {
        if (dry != null && failure.getCause() instanceof ExpressionEvaluationException expected) {
          requireSameError(expected);
        }
        throw failure;
      }
      if (produced) {
        if (dry != null && current == scalarLast) {
          compare();
        }
        return true;
      }
      if (tap.handOff()) {
        tap.clearHandOff();
        if (switchToGenerated()) {
          continue;
        }
        // The adopt mode rejected the installed layout: the stashed batch runs interpreted.
        interpretedBatch();
        continue;
      }
      // The last morsel's delta has no following boundary: add it once as the region ends.
      flush();
      return false;
    }
  }

  /** The region's flush point at a morsel boundary; called by the tap before it reads the stage. */
  void morselBoundary() {
    flush();
  }

  /** One batch was evaluated by the scalar operator chain. */
  void interpretedBatch() {
    localBatches++;
    profile.add(QueryProfile.Metric.INTERPRETED_BATCHES, firstOperator, 1);
    if (localBatches - reportedBatches >= FLUSH_BATCHES) {
      flush();
    }
  }

  private void flush() {
    long delta = localBatches - reportedBatches;
    if (delta <= 0) {
      return;
    }
    reportedBatches = localBatches;
    region.addBatches(delta);
    long nanosDelta = localNanos - reportedNanos;
    reportedNanos = localNanos;
    profile.add(QueryProfile.Metric.INTERPRETED_REGION_NANOS, firstOperator, nanosDelta);
    maybeRequest(region.addNanos(nanosDelta));
  }

  private void maybeRequest(long totalNanos) {
    if (totalNanos < budgetNanos) {
      return;
    }
    if (worker.execution().isCancelled()) {
      // A cancelled execution's close-time flush may still add its count, but it must not queue a
      // request no cancellation event will ever drop.
      return;
    }
    region.request(service, worker.execution());
  }

  GeneratedRegionStage published() {
    return region.published();
  }

  boolean verify() {
    return options.verify();
  }

  GeneratedRegionState startVerification() {
    dry = new GeneratedRegionState(region.published(), worker, null, false);
    return dry;
  }

  /** Switches this worker to the published stage; false when the adopt mode rejected it. */
  private boolean switchToGenerated() {
    GeneratedRegionStage published = region.published();
    if (published == null || verify()) {
      return false;
    }
    if (adopt(published)) {
      profile.add(QueryProfile.Metric.SWITCHED_WORKERS, firstOperator, 1);
      return true;
    }
    return false;
  }

  private boolean adopt(GeneratedRegionStage published) {
    try {
      generated = new GeneratedRegionState(published, worker, tap, true, true);
      current = generated;
      if (fusedUpdate != null) {
        fusedUpdate.attach(generated);
      }
      tap.startedGenerated();
      return true;
    } catch (GeneratedRegionState.LayoutMismatch mismatch) {
      profile.recordSwitchFailure(firstOperator, mismatch.getMessage());
      tap.disable();
      return false;
    }
  }

  private void compare() {
    tap.clearPending();
    if (tap.error() != null) {
      throw verificationFailure(
          "the generated stage failed at row " + tap.error().row() + ", scalar did not");
    }
    if (!tap.passed()) {
      throw verificationFailure("the generated stage dropped a batch the scalar filters kept");
    }
    try {
      VerifyingRegionStage.compareSelections(dry, worker);
      VerifyingRegionStage.compareOutputs(dry, worker);
    } catch (CodegenVerificationException mismatch) {
      throw QueryExecutionException.failed(mismatch, firstOperator, pipeline);
    }
  }

  private void requireSameError(ExpressionEvaluationException expected) {
    ExpressionEvaluationException actual = tap.error();
    if (actual == null
        || actual.row() != expected.row()
        || !actual.getMessage().equals(expected.getMessage())
        || !actual.source().equals(expected.source())) {
      throw verificationFailure(
          "scalar failed at row "
              + expected.row()
              + " with \""
              + expected.getMessage()
              + "\", generated "
              + (actual == null
                  ? "did not fail"
                  : "failed at row " + actual.row() + " with \"" + actual.getMessage() + "\""));
    }
  }

  QueryExecutionException verificationFailure(String detail) {
    CodegenVerificationException mismatch =
        dry == null
            ? new CodegenVerificationException(
                "region " + region.compilation.region.operatorIds() + ": " + detail)
            : VerifyingRegionStage.mismatch(dry, detail);
    return QueryExecutionException.failed(mismatch, firstOperator, pipeline);
  }

  private static RuntimeException close(OperatorLocalState state, RuntimeException failure) {
    if (state == null) {
      return failure;
    }
    try {
      state.close();
    } catch (RuntimeException e) {
      return failure == null ? e : failure;
    }
    return failure;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    flush();
    RuntimeException failure = null;
    failure = close(generated, failure);
    if (dry != generated) {
      failure = close(dry, failure);
    }
    for (int i = scalar.size() - 1; i >= 0; i--) {
      failure = close(scalar.get(i), failure);
    }
    if (failure != null) {
      throw failure;
    }
  }
}
