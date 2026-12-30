package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * One worker's view of an operator's {@link OperatorStageBinding}: at the first batch of each
 * morsel it re-reads the binding and chooses the path of the morsel, so every batch of one morsel
 * runs on one path. When the binding has a {@linkplain OperatorStageBinding#choice() path choice}
 * (adaptive mode) the worker runs the path it names, measured in time per batch; otherwise a worker
 * adopts a published stage once and keeps it.
 *
 * <p>The caller brackets only the operator's own work of a batch, never its input pull. One batch
 * in {@link #TIME_EVERY} per path is timed with one clock pair; untimed batches read no clock. The
 * worker reports the timed batches' time per path, and as the compile trigger's demand the
 * interpreted time with every untimed batch priced at the worker's average timed batch, at each
 * morsel boundary or every {@link #FLUSH_BATCHES} batches. Both paths process the same batches, so
 * time per batch compares them.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); closes its stage exactly once.
 */
public final class OperatorStageTap implements AutoCloseable {

  /** The most batches a worker holds back before it reports them. */
  static final int FLUSH_BATCHES = 1_024;

  /** One batch of this many per path is timed (the first always is). */
  static final int TIME_EVERY = 16;

  private static final int INTERPRETED = PathChoice.INTERPRETED;
  private static final int GENERATED = PathChoice.GENERATED;

  private final WorkerContext worker;
  private final int operatorId;
  private final OperatorStageBinding binding;
  private final PathChoice choice;
  private long morsel = Long.MIN_VALUE;
  private OperatorStage stage;
  private int path = INTERPRETED;
  // Whether the current morsel warms a cold stage under this worker's claim.
  private boolean cold;
  private long windowCalls;
  private long windowRows;
  private boolean sampled;
  // Per path: every batch so far (the sampling schedule), and since the last flush all batches,
  // timed batches and their time.
  private final long[] pathBatches = new long[2];
  private final long[] windowBatches = new long[2];
  private final long[] windowTimed = new long[2];
  private final long[] windowNanos = new long[2];
  // Per path, every timed batch so far and its time: the average that prices untimed batches.
  private final long[] totalTimed = new long[2];
  private final long[] totalNanos = new long[2];
  private long sinceFlush;
  private long interpretedBatches;
  private long generatedBatches;
  private long generatedRows;

  /** A tap over {@code operatorId}'s binding in {@code worker}'s execution; inert without one. */
  public OperatorStageTap(WorkerContext worker, int operatorId) {
    this.worker = worker;
    this.operatorId = operatorId;
    this.binding = worker.execution().stageBindings().operatorStageAt(operatorId);
    this.choice = binding == null ? null : binding.choice();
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
      choose();
    }
    if (path == GENERATED) {
      generatedBatches++;
    } else {
      interpretedBatches++;
    }
    windowBatches[path]++;
    // Every batch of a cold morsel is timed: its times decide when the stage is warm.
    sampled =
        cold
            || (choice != null || (path == INTERPRETED && binding.timed()))
                && (pathBatches[path]++ & (TIME_EVERY - 1)) == 0;
    return path == GENERATED ? stage : null;
  }

  private void choose() {
    if (cold) {
      cold = false;
      binding.releaseCold();
    }
    if (stage != null && choice == null) {
      return;
    }
    OperatorStage.Factory factory = binding.current();
    if (factory == null) {
      path = INTERPRETED;
      return;
    }
    int next = GENERATED;
    if (choice != null && !binding.warm()) {
      cold = binding.claimCold();
      next = cold ? GENERATED : INTERPRETED;
    } else if (choice != null) {
      next = choice.next();
      if (!choice.preferred(next)) {
        worker.profile().add(QueryProfile.Metric.EXPLORED_MORSELS, operatorId, 1);
      }
    }
    if (next == GENERATED && stage == null) {
      stage = factory.create(worker);
      if (interpretedBatches > 0) {
        worker.profile().add(QueryProfile.Metric.SWITCHED_WORKERS, operatorId, 1);
      }
    }
    path = next;
  }

  /** The clock before a batch's own work; zero when the batch is not timed. */
  public long start() {
    return sampled ? binding.nanoTime() : 0;
  }

  /** Charges the batch begun at {@code start} to its path's measured time. */
  public void end(long start) {
    if (binding == null) {
      return;
    }
    if (sampled) {
      long nanos = binding.nanoTime() - start;
      windowNanos[path] += nanos;
      windowTimed[path]++;
      // Cold times stay out of the totals that price the untimed batches of warm morsels.
      if (!cold) {
        totalNanos[path] += nanos;
        totalTimed[path]++;
      }
    }
    if (++sinceFlush >= FLUSH_BATCHES) {
      flush();
    }
  }

  /** Counts {@code rows} selected input rows a generated batch evaluated. */
  public void generated(long rows) {
    generatedRows += rows;
    windowCalls++;
    windowRows += rows;
  }

  private void flush() {
    sinceFlush = 0;
    if (cold && windowBatches[GENERATED] > 0) {
      reportCold(windowNanos[GENERATED]);
    }
    for (int p = 0; p < 2; p++) {
      if (windowBatches[p] > 0 && totalTimed[p] > 0) {
        long untimed = windowBatches[p] - windowTimed[p];
        long scaled = windowNanos[p] + untimed * totalNanos[p] / totalTimed[p];
        if (p == INTERPRETED) {
          worker.profile().add(QueryProfile.Metric.INTERPRETED_REGION_NANOS, operatorId, scaled);
          // A cancelled execution's flush still reports its time, but must not queue a request
          // that no cancellation event will ever drop. After publication the time still grows
          // the share a cold stage's warm-up may spend.
          if ((binding.timed() || choice != null) && !worker.execution().isCancelled()) {
            binding.addInterpreted(scaled, windowBatches[p], worker.execution());
          }
        } else {
          worker.profile().add(QueryProfile.Metric.GENERATED_REGION_NANOS, operatorId, scaled);
        }
        if (choice != null
            && windowTimed[p] > 0
            && choice.add(p, windowNanos[p], windowTimed[p])
            && choice.preferred(INTERPRETED)) {
          worker.profile().add(QueryProfile.Metric.SWITCHED_BACK, operatorId, 1);
        }
      }
      windowBatches[p] = 0;
      windowTimed[p] = 0;
      windowNanos[p] = 0;
    }
    windowCalls = 0;
    windowRows = 0;
  }

  /**
   * Reports a cold morsel's generated work to the binding's warm-up, never to the path choice: its
   * extra time over the interpreted average bounds the warm-up's share.
   */
  private void reportCold(long scaled) {
    long batches = windowBatches[GENERATED];
    double interpreted = choice.average(INTERPRETED);
    long extra =
        Double.isNaN(interpreted) ? scaled : Math.max(0, scaled - (long) (batches * interpreted));
    binding.addCold(scaled, extra, windowCalls, windowRows);
    worker.profile().add(QueryProfile.Metric.GENERATED_REGION_NANOS, operatorId, scaled);
    worker.profile().add(QueryProfile.Metric.COLD_BATCHES, operatorId, batches);
    worker.profile().add(QueryProfile.Metric.COLD_EXTRA_NANOS, operatorId, extra);
    windowBatches[GENERATED] = 0;
    windowTimed[GENERATED] = 0;
    windowNanos[GENERATED] = 0;
    windowCalls = 0;
    windowRows = 0;
  }

  @Override
  public void close() {
    if (binding == null) {
      return;
    }
    flush();
    if (cold) {
      cold = false;
      binding.releaseCold();
    }
    OperatorProfile profile = worker.profile();
    profile.add(QueryProfile.Metric.GENERATED_BATCHES, operatorId, generatedBatches);
    profile.add(QueryProfile.Metric.GENERATED_ROWS, operatorId, generatedRows);
    if (binding.timed() || choice != null) {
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
