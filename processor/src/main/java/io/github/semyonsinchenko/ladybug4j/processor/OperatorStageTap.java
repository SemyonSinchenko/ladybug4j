package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * One worker's view of an operator's {@link OperatorStageBinding}: at the first batch of each
 * morsel it re-reads the binding and adopts a published stage, at most once and only from
 * interpreted to generated, so every batch of one morsel runs on one path. It times the operator's
 * own interpreted work - the caller brackets only that work, never its input pull - with one clock
 * pair per batch, accumulates it in primitives and flushes it at each morsel boundary or every
 * {@link #FLUSH_BATCHES} batches.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); closes its stage exactly once.
 */
public final class OperatorStageTap implements AutoCloseable {

  /** The most interpreted batches a worker holds back before it reports them. */
  static final int FLUSH_BATCHES = 1_024;

  private final WorkerContext worker;
  private final int operatorId;
  private final OperatorStageBinding binding;
  private long morsel = Long.MIN_VALUE;
  private OperatorStage stage;
  private boolean timing;
  private long localNanos;
  private long localBatches;
  private long interpretedBatches;
  private long generatedBatches;
  private long generatedRows;

  /** A tap over {@code operatorId}'s binding in {@code worker}'s execution; inert without one. */
  public OperatorStageTap(WorkerContext worker, int operatorId) {
    this.worker = worker;
    this.operatorId = operatorId;
    this.binding = worker.execution().stageBindings().operatorStageAt(operatorId);
  }

  /**
   * The worker's stage for the coming batch, or {@code null} to run it interpreted. Call once per
   * batch, before the batch's work.
   */
  public OperatorStage stage() {
    if (binding == null) {
      return null;
    }
    long current = worker.morselCount();
    if (current != morsel) {
      morsel = current;
      flush();
      if (stage == null) {
        adopt();
      }
    }
    if (stage != null) {
      generatedBatches++;
    } else {
      interpretedBatches++;
    }
    return stage;
  }

  private void adopt() {
    OperatorStage.Factory factory = binding.current();
    if (factory != null) {
      stage = factory.create(worker);
      if (interpretedBatches > 0) {
        worker.profile().add(QueryProfile.Metric.SWITCHED_WORKERS, operatorId, 1);
      }
    }
    timing = stage == null && binding.timed();
  }

  /** The clock before an interpreted batch's own work; zero when the tap does not time. */
  public long start() {
    return timing ? binding.nanoTime() : 0;
  }

  /** Charges the interpreted batch begun at {@code start} to the operator's measured time. */
  public void end(long start) {
    if (!timing) {
      return;
    }
    localNanos += binding.nanoTime() - start;
    if (++localBatches >= FLUSH_BATCHES) {
      flush();
    }
  }

  /** Counts {@code rows} selected input rows a generated batch evaluated. */
  public void generated(long rows) {
    generatedRows += rows;
  }

  private void flush() {
    if (localBatches == 0) {
      return;
    }
    worker.profile().add(QueryProfile.Metric.INTERPRETED_REGION_NANOS, operatorId, localNanos);
    // A cancelled execution's flush still reports its time, but must not queue a request that no
    // cancellation event will ever drop.
    if (!worker.execution().isCancelled()) {
      binding.addInterpreted(localNanos, localBatches, worker.execution());
    }
    localNanos = 0;
    localBatches = 0;
  }

  @Override
  public void close() {
    if (binding == null) {
      return;
    }
    flush();
    OperatorProfile profile = worker.profile();
    profile.add(QueryProfile.Metric.GENERATED_BATCHES, operatorId, generatedBatches);
    profile.add(QueryProfile.Metric.GENERATED_ROWS, operatorId, generatedRows);
    if (binding.timed()) {
      profile.add(QueryProfile.Metric.INTERPRETED_BATCHES, operatorId, interpretedBatches);
    }
    generatedBatches = 0;
    generatedRows = 0;
    interpretedBatches = 0;
    OperatorStage open = stage;
    stage = null;
    if (open != null) {
      open.close();
    }
  }
}
