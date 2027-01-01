package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.PathChoice;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.util.List;

/**
 * The worker-local state of one adaptive region: the region's scalar operator states over a {@link
 * HandOffTap}, the measurements that feed the adaptive trigger and the path choice, and the
 * switches between the scalar chain and an adopt-mode {@link GeneratedRegionState} at morsel
 * boundaries, in both directions.
 *
 * <p>One call in {@link #TIME_EVERY} per path is timed: a clock read pair around the current path,
 * minus the time the tap spent pulling the input, and the input rows of the batches it pulled. The
 * time per input row comes from the timed calls; in the path's total time every untimed call is
 * priced at the worker's average timed call. Untimed calls read no clock and count no rows. The
 * first timed call of each path is a warm-in (the first call over this worker state's buffers): its
 * time counts for the compile demand and the profile but not for the path choice, so the second
 * call of each path is timed as well. The worker adds its unreported deltas to the region's shared
 * totals at a morsel boundary or once per 1 024 batches, so no shared write happens per batch. The
 * interpreted time is the compile demand of the region's key; once it reaches the adaptive time
 * budget, compilation is requested once.
 *
 * <p>A published stage starts cold. While its key's class is not warm, the worker stays interpreted
 * and, at a morsel boundary, evaluates the boundary batch on a dry generated state a few times,
 * whose results are discarded; the time this costs is bounded by a share of the key's interpreted
 * time. Once the class is warm, the worker runs the path the region's {@link PathChoice} names
 * (measured in time per input row): the preferred path, or the other one on an exploring morsel.
 * Switches happen only at morsel boundaries, never inside a morsel. In verification mode the scalar
 * chain keeps driving and a dry generated state is compared on every later batch.
 *
 * <p>Lifetime: one worker of one task ({@code WORKER_LOCAL}); {@link #close()} closes the generated
 * states first, then the scalar states in reverse order, exactly once.
 */
final class AdaptiveRegionState implements OperatorLocalState {

  private static final int FLUSH_BATCHES = 1_024;

  /**
   * One call of this many per path is timed (the first two always are): batches of a few rows would
   * otherwise pay several clock reads each. Time per row comes from the timed calls; a path's total
   * time prices every untimed call at the worker's average timed call.
   */
  static final int TIME_EVERY = 16;

  /** Warm-up evaluations of one boundary batch, at most. */
  private static final int WARM_RUNS_PER_QUANTUM = 64;

  /** A warm-up quantum stops once it spent this long. */
  private static final long WARM_QUANTUM_NANOS = 2_000_000L;

  /**
   * The foreground warm-up time of a key is at most this share of the interpreted time its regions
   * spent, so a short query never pays for a warm-up it cannot use.
   */
  static final double WARM_SHARE = 0.25;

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
  private final DataChunk[] domainChunks;

  private GeneratedRegionState generated;
  private GeneratedRegionState dry;
  private GeneratedRegionState warmer;

  /** The fused update of the sink this region feeds, or {@code null}. */
  private FusedAggregateUpdate fusedUpdate;

  private OperatorLocalState current;
  private int path = AdaptiveRegion.INTERPRETED;
  private final java.util.function.LongSupplier clock;
  private final long budgetNanos;
  private long localBatches;
  private long reportedBatches;
  private long localNanos;
  private long reportedNanos;
  // Per path, since the last flush: time of the timed calls; time and input rows of the timed calls
  // the path choice sees (all but the path's warm-in); all calls, timed calls.
  private final long[] pathNanos = new long[2];
  private final long[] choiceNanos = new long[2];
  private final long[] pathRows = new long[2];
  // Whether the running call is timed for the path choice, which then counts its input rows.
  private boolean choiceCall;
  // Whether the sink's update of the batch the last call produced is timed for the path choice,
  // and that batch's path: with fused aggregate arguments the two paths split the work between
  // the region and the sink differently.
  private boolean sinkTimed;
  private int sinkPath;
  private final long[] windowCalls = new long[2];
  private final long[] windowTimed = new long[2];
  // Per path, every call so far: the sampling schedule; every timed call and its time, the average
  // that prices untimed calls.
  private final long[] pathCalls = new long[2];
  private final long[] totalTimed = new long[2];
  private final long[] totalNanos = new long[2];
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
    List<Integer> domains = region.compilation.ir.domains();
    this.domainChunks = new DataChunk[domains.size()];
    for (int d = 0; d < domains.size(); d++) {
      domainChunks[d] = worker.chunk(domains.get(d));
    }
  }

  /** Sets the fused update the adopted generated state attaches to; before {@link #start()}. */
  void fusedUpdate(FusedAggregateUpdate update) {
    this.fusedUpdate = update;
    update.owner(this);
  }

  /**
   * A clock reading before the sink updates the batch the region just produced, when that batch was
   * timed for the path choice; else {@code -1}.
   */
  long sinkStart() {
    return sinkTimed ? clock.getAsLong() : -1;
  }

  /** Adds the sink's update time since {@code start} to the path choice of the batch's path. */
  void sinkEnd(long start) {
    long nanos = clock.getAsLong() - start;
    if (nanos > 0) {
      choiceNanos[sinkPath] += nanos;
    }
  }

  /** The clock the tap measures its input pulls with. */
  java.util.function.LongSupplier clock() {
    return clock;
  }

  /** The path the worker currently runs. */
  int path() {
    return path;
  }

  /**
   * Starts the worker on the path the region's measurements choose, or on the scalar chain when
   * nothing is published or the published class is not warm yet.
   */
  void start() {
    GeneratedRegionStage published = region.published();
    if (published == null) {
      return;
    }
    if (verify()) {
      tap.verifying(startVerification());
    } else if (choose() == AdaptiveRegion.GENERATED) {
      adopt(published);
    }
  }

  @Override
  public boolean getNextTuple() {
    while (true) {
      boolean produced;
      int running = path;
      long call = pathCalls[running]++;
      boolean timed = call == 1 || (call & (TIME_EVERY - 1)) == 0;
      choiceCall = timed && call > 0;
      windowCalls[running]++;
      tap.timed(timed);
      try {
        if (timed) {
          long start = clock.getAsLong();
          produced = current.getNextTuple();
          long own = clock.getAsLong() - start - tap.takeInputNanos();
          windowTimed[running]++;
          totalTimed[running]++;
          if (own > 0) {
            pathNanos[running] += own;
            totalNanos[running] += own;
            if (choiceCall) {
              choiceNanos[running] += own;
            }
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
      sinkTimed = produced && choiceCall;
      sinkPath = running;
      if (produced) {
        if (dry != null && current == scalarLast) {
          compare();
        }
        return true;
      }
      if (tap.handOff()) {
        tap.clearHandOff();
        if (tap.wanted() == AdaptiveRegion.GENERATED) {
          // When the adopt mode rejects the installed layout, the stashed batch runs interpreted.
          switchToGenerated();
          continue;
        }
        switchToInterpreted();
        continue;
      }
      // The last morsel's delta has no following boundary: add it once as the region ends.
      flush(true);
      return false;
    }
  }

  /**
   * The region's flush point at a morsel boundary, called by the tap before it reads the stage;
   * returns the path the next morsel should run.
   */
  int morselBoundary() {
    flush(true);
    return choose();
  }

  /** The path the next morsel runs: interpreted until a warm stage measures faster. */
  private int choose() {
    GeneratedRegionStage published = region.published();
    if (published == null || verify()) {
      return AdaptiveRegion.INTERPRETED;
    }
    if (region.demand().forced()) {
      return AdaptiveRegion.GENERATED;
    }
    if (!region.demand().warm()) {
      return AdaptiveRegion.INTERPRETED;
    }
    PathChoice choice = region.choice();
    int next = choice.next();
    if (!choice.preferred(next)) {
      profile.add(QueryProfile.Metric.EXPLORED_MORSELS, firstOperator, 1);
    }
    return next;
  }

  /**
   * Warms a published, cold stage on the batch the tap just pulled: a few dry evaluations whose
   * results are discarded, while the foreground warm-up time of the key stays within its share of
   * the key's interpreted time. Called by the tap at a morsel boundary on the interpreted path.
   */
  void warmUp() {
    GeneratedRegionStage published = region.published();
    StageDemand.Record demand = region.demand();
    if (published == null || verify() || demand.warm()) {
      return;
    }
    if (demand.warmNanos() > WARM_SHARE * demand.nanos()
        || demand.waitsForCompile(clock.getAsLong())) {
      return;
    }
    long rows = inputRows();
    if (rows == 0) {
      return;
    }
    if (warmer == null) {
      warmer = new GeneratedRegionState(published, worker, null, false);
    }
    boolean more = warmUpQuantum(demand, rows);
    // Under the share rule the boundary keeps warming while the key's share allows: interpreted
    // time of earlier executions buys warm-up quanta now. Once C2 has queued the class, it only
    // waits for the compile: a later warm-up point checks whether its time per row settled.
    while (more
        && options.warmUp().spendsShare()
        && demand.warmNanos() <= WARM_SHARE * demand.nanos()
        && !demand.waitsForCompile(clock.getAsLong())) {
      more = warmUpQuantum(demand, rows);
    }
  }

  /**
   * One warm-up quantum on the pulled batch; returns whether another may follow (the class is not
   * warm and the batch did not fail).
   */
  private boolean warmUpQuantum(StageDemand.Record demand, long rows) {
    int runs = 0;
    long start = clock.getAsLong();
    long elapsed = 0;
    boolean failed = false;
    try {
      while (runs < WARM_RUNS_PER_QUANTUM && elapsed < WARM_QUANTUM_NANOS) {
        warmer.evaluateBatch();
        runs++;
        elapsed = clock.getAsLong() - start;
      }
    } catch (ExpressionEvaluationException ignored) {
      // The batch fails; the scalar chain raises the failure in its own order.
      runs++;
      elapsed = clock.getAsLong() - start;
      failed = true;
    }
    profile.add(QueryProfile.Metric.WARMUP_RUNS, firstOperator, runs);
    profile.add(QueryProfile.Metric.WARMUP_NANOS, firstOperator, elapsed);
    return !demand.recordWarmUp(runs, rows, elapsed, failed, clock.getAsLong()) && !failed;
  }

  /** The input rows of the batch the tap just pulled, over the region's row domains. */
  long inputRows() {
    if (domainChunks.length == 0) {
      // A region over flat values only evaluates one row per batch.
      return 1;
    }
    long rows = 0;
    for (DataChunk chunk : domainChunks) {
      rows += chunk.state().selection().selectedCount();
    }
    return rows;
  }

  /** One batch was evaluated by the scalar operator chain, in a timed call when {@code timed}. */
  void interpretedBatch(boolean timed) {
    localBatches++;
    if (timed && choiceCall) {
      pathRows[AdaptiveRegion.INTERPRETED] += inputRows();
    }
    profile.add(QueryProfile.Metric.INTERPRETED_BATCHES, firstOperator, 1);
    if (localBatches - reportedBatches >= FLUSH_BATCHES) {
      flush(false);
    }
  }

  /** One batch was evaluated by the generated stage, in a timed call when {@code timed}. */
  void generatedBatch(boolean timed) {
    if (timed && choiceCall) {
      pathRows[AdaptiveRegion.GENERATED] += inputRows();
    }
  }

  /** Reports the deltas since the last flush; {@code endsMorsel} when a morsel ends with it. */
  private void flush(boolean endsMorsel) {
    for (int p = 0; p < 2; p++) {
      if (windowCalls[p] == 0 || totalTimed[p] == 0) {
        continue;
      }
      long untimed = windowCalls[p] - windowTimed[p];
      long scaled = pathNanos[p] + untimed * totalNanos[p] / totalTimed[p];
      if (pathRows[p] > 0
          && region.choice().add(p, choiceNanos[p], pathRows[p])
          && region.choice().preferred(AdaptiveRegion.INTERPRETED)) {
        profile.add(QueryProfile.Metric.SWITCHED_BACK, firstOperator, 1);
      }
      if (p == AdaptiveRegion.GENERATED) {
        profile.add(QueryProfile.Metric.GENERATED_REGION_NANOS, firstOperator, scaled);
      } else {
        localNanos += scaled;
      }
      pathNanos[p] = 0;
      choiceNanos[p] = 0;
      pathRows[p] = 0;
      windowCalls[p] = 0;
      windowTimed[p] = 0;
    }
    // Also when the periodic flush already emptied the window at the morsel's last batch.
    if (endsMorsel) {
      region.choice().endMorsel();
    }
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

  /**
   * Switches this worker back to the scalar chain; the generated state stays for a later morsel.
   */
  private void switchToInterpreted() {
    current = scalarLast;
    path = AdaptiveRegion.INTERPRETED;
    if (fusedUpdate != null) {
      fusedUpdate.detach();
    }
    tap.path(AdaptiveRegion.INTERPRETED);
  }

  private boolean adopt(GeneratedRegionStage published) {
    try {
      if (generated == null || generated.plan() != published) {
        if (generated != null) {
          generated.close();
        }
        generated = new GeneratedRegionState(published, worker, tap, true, true);
      }
      current = generated;
      path = AdaptiveRegion.GENERATED;
      if (fusedUpdate != null) {
        fusedUpdate.attach(generated);
      }
      tap.path(AdaptiveRegion.GENERATED);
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
    flush(true);
    RuntimeException failure = null;
    failure = close(generated, failure);
    if (dry != generated) {
      failure = close(dry, failure);
    }
    failure = close(warmer, failure);
    for (int i = scalar.size() - 1; i >= 0; i--) {
      failure = close(scalar.get(i), failure);
    }
    if (failure != null) {
      throw failure;
    }
  }
}
