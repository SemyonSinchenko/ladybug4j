package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * One worker's view of a {@link MeasuredStageBinding}: at the first batch of each morsel it
 * re-reads the binding and chooses the path of the morsel, so every batch of one morsel runs on one
 * path. When the binding has a {@linkplain MeasuredStageBinding#choice() path choice} (adaptive
 * mode) the worker runs the path it names, measured in time per unit; otherwise a worker adopts a
 * published stage once and keeps it.
 *
 * <p>A batch is one call of the operator's own work on one path, never its input pull; its units
 * are what the caller counts (one per batch for operator stages, input rows for scan predicate
 * stages, whose calls vary in size). One batch in {@link #TIME_EVERY} per path is timed with one
 * clock pair, and so is each path's second batch; untimed batches read no clock. The worker reports
 * the timed batches' time and units per path, and as the compile trigger's demand the interpreted
 * time with every untimed batch priced at the worker's average time per unit, at each morsel
 * boundary or every {@link #FLUSH_BATCHES} batches. Both paths process the same kind of batches, so
 * time per unit compares them.
 *
 * <p>The first timed batch of each path in a tap is a warm-in: it is the first call on the worker's
 * new stage or evaluators (first touch of their scratch, cold caches), so it counts for the demand
 * and the profile but not for the path choice. Taps live for one execution, so without this every
 * execution would hand the choice one first call per path and worker.
 *
 * <p>Profile counters go to the operator ID the tap was created for; several taps of one operator
 * (the predicate stages of one scan) add up.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); closes its stage exactly once.
 *
 * @param <S> the worker-local stage
 */
public class MeasuredStageTap<S extends AutoCloseable> implements AutoCloseable {

  /** The most batches a worker holds back before it reports them. */
  public static final int FLUSH_BATCHES = 1_024;

  /** One batch of this many per path is timed (the first two always are: warm-in and sample). */
  static final int TIME_EVERY = 16;

  private static final int INTERPRETED = PathChoice.INTERPRETED;
  private static final int GENERATED = PathChoice.GENERATED;

  private final WorkerContext worker;
  private final int operatorId;
  private final MeasuredStageBinding<S> binding;
  private final PathChoice choice;
  private long morsel = Long.MIN_VALUE;
  private S stage;
  private int path = INTERPRETED;
  // Whether the current morsel warms a cold stage under this worker's claim.
  private boolean cold;
  private long windowCalls;
  private long windowRows;
  private boolean sampled;
  // Per path: every batch so far (the sampling schedule), and since the last flush all batches,
  // all units, timed batches, timed units and their time.
  private final long[] pathBatches = new long[2];
  private final long[] windowBatches = new long[2];
  private final long[] windowUnits = new long[2];
  private final long[] windowTimed = new long[2];
  private final long[] windowTimedUnits = new long[2];
  private final long[] windowNanos = new long[2];
  // Per path, the timed batches the path choice sees since the last flush: every timed batch but
  // the path's first in this tap (its warm-in) and cold ones.
  private final boolean[] warmedIn = new boolean[2];
  private final long[] choiceUnits = new long[2];
  private final long[] choiceNanos = new long[2];
  // Per path, every timed unit so far and its time: the average that prices untimed batches.
  private final long[] totalTimedUnits = new long[2];
  private final long[] totalNanos = new long[2];
  private long sinceFlush;
  private long interpretedBatches;
  private long generatedBatches;
  private long generatedRows;

  /** A tap over {@code binding} that reports under {@code operatorId}; inert without a binding. */
  public MeasuredStageTap(WorkerContext worker, int operatorId, MeasuredStageBinding<S> binding) {
    this.worker = worker;
    this.operatorId = operatorId;
    this.binding = binding;
    this.choice = binding == null ? null : binding.choice();
  }

  /**
   * The worker's stage for the coming batch, or {@code null} to run it interpreted. Call once per
   * batch, before the batch's work.
   */
  public S stage() {
    if (binding == null) {
      return null;
    }
    long current = worker.morselCount();
    if (current != morsel) {
      morsel = current;
      flush(true);
      choose();
    }
    if (path == GENERATED) {
      generatedBatches++;
    } else {
      interpretedBatches++;
    }
    windowBatches[path]++;
    long batch = pathBatches[path]++;
    // Every batch of a cold morsel is timed: its times decide when the stage is warm.
    sampled =
        cold
            || (choice != null || (path == INTERPRETED && binding.timed()))
                && (batch == 1 || (batch & (TIME_EVERY - 1)) == 0);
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
    MeasuredStageBinding.Factory<? extends S> factory = binding.current();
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

  /** Charges the batch begun at {@code start}, one unit, to its path's measured time. */
  public void end(long start) {
    end(start, 1);
  }

  /** Charges the batch begun at {@code start}, of {@code units} units, to its path. */
  public void end(long start, long units) {
    if (binding == null) {
      return;
    }
    windowUnits[path] += units;
    if (sampled) {
      long nanos = binding.nanoTime() - start;
      windowNanos[path] += nanos;
      windowTimed[path]++;
      windowTimedUnits[path] += units;
      // Cold times stay out of the totals that price the untimed batches of warm morsels.
      if (!cold) {
        totalNanos[path] += nanos;
        totalTimedUnits[path] += units;
        if (warmedIn[path]) {
          choiceNanos[path] += nanos;
          choiceUnits[path] += units;
        } else {
          warmedIn[path] = true;
        }
      }
    }
    if (++sinceFlush >= FLUSH_BATCHES) {
      flush(false);
    }
  }

  /** Counts {@code rows} selected input rows a generated batch evaluated. */
  public void generated(long rows) {
    generatedRows += rows;
    windowCalls++;
    windowRows += rows;
  }

  /** Reports the batches since the last flush; {@code endsMorsel} when a morsel ends with it. */
  private void flush(boolean endsMorsel) {
    sinceFlush = 0;
    if (cold && windowBatches[GENERATED] > 0) {
      reportCold(windowNanos[GENERATED]);
    }
    for (int p = 0; p < 2; p++) {
      if (windowBatches[p] > 0 && totalTimedUnits[p] > 0) {
        long untimedUnits = windowUnits[p] - windowTimedUnits[p];
        long scaled = windowNanos[p] + untimedUnits * totalNanos[p] / totalTimedUnits[p];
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
            && choiceUnits[p] > 0
            && choice.add(p, choiceNanos[p], choiceUnits[p])
            && choice.preferred(INTERPRETED)) {
          worker.profile().add(QueryProfile.Metric.SWITCHED_BACK, operatorId, 1);
        }
      }
      clearWindow(p);
    }
    windowCalls = 0;
    windowRows = 0;
    // Also when the periodic flush already emptied the window at the morsel's last batch.
    if (endsMorsel && choice != null) {
      choice.endMorsel();
    }
  }

  private void clearWindow(int p) {
    choiceUnits[p] = 0;
    choiceNanos[p] = 0;
    windowBatches[p] = 0;
    windowUnits[p] = 0;
    windowTimed[p] = 0;
    windowTimedUnits[p] = 0;
    windowNanos[p] = 0;
  }

  /**
   * Reports a cold morsel's generated work to the binding's warm-up, never to the path choice: its
   * extra time over the interpreted average bounds the warm-up's share.
   */
  private void reportCold(long scaled) {
    long batches = windowBatches[GENERATED];
    double interpreted = choice.average(INTERPRETED);
    long extra =
        Double.isNaN(interpreted)
            ? scaled
            : Math.max(0, scaled - (long) (windowUnits[GENERATED] * interpreted));
    binding.addCold(scaled, extra, windowCalls, windowRows);
    worker.profile().add(QueryProfile.Metric.GENERATED_REGION_NANOS, operatorId, scaled);
    worker.profile().add(QueryProfile.Metric.COLD_BATCHES, operatorId, batches);
    worker.profile().add(QueryProfile.Metric.COLD_EXTRA_NANOS, operatorId, extra);
    clearWindow(GENERATED);
    windowCalls = 0;
    windowRows = 0;
  }

  @Override
  public void close() {
    if (binding == null) {
      return;
    }
    flush(true);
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
    S open = stage;
    stage = null;
    if (open != null) {
      closeStage(open);
    }
  }

  /** Closes a worker stage; the stages of this engine declare no checked exception on close. */
  private static void closeStage(AutoCloseable stage) {
    try {
      stage.close();
    } catch (RuntimeException | Error failure) {
      throw failure;
    } catch (Exception checked) {
      throw new IllegalStateException("a worker stage failed to close", checked);
    }
  }
}
