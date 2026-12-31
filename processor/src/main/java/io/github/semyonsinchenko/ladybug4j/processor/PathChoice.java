package io.github.semyonsinchenko.ladybug4j.processor;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

/**
 * The measured choice between the interpreted and the generated path of one adaptive region or
 * operator stage, shared by every worker of its prepared statement: a decaying average time per
 * unit (input row or batch) of each path, the preferred path, and the exploration schedule.
 *
 * <p>The preferred path changes only when a flush leaves the other path's average lower than the
 * preferred one's by more than {@link #SWITCH_MARGIN}. Every {@link #EXPLORE_EVERY}th morsel,
 * counted over every worker and execution, runs the other path so both averages stay current; an
 * exploring morsel never changes the preferred path, so within the margin a worker returns to the
 * preferred path at its next morsel. A path without any sample is tried first. The generated path
 * starts preferred unless the caller names another start (a prior from earlier processes): a caller
 * asks only once its stage is published and warm. With a listener, each morsel end while both paths
 * have samples reports the preferred path to it.
 *
 * <p>Every morsel end, on any path and whether or not its last flush carried samples, decays both
 * paths' sums. A path's history therefore fades per morsel of the statement, not per morsel of its
 * own: the other path, sampled only on exploring morsels, is judged by its latest explores rather
 * than by the cold samples it took before the stage existed.
 *
 * <p>Reads of the averages and the preferred path take no lock; a racy read costs at most one
 * morsel on the other path.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: one region or operator of one prepared statement; thread-safe.
 */
public final class PathChoice {

  /** The interpreted path. */
  public static final int INTERPRETED = 0;

  /** The generated path. */
  public static final int GENERATED = 1;

  /** Every this-many morsels run on the path that is not preferred. */
  public static final int EXPLORE_EVERY = 32;

  /** The relative gain the other path needs over the preferred one before it becomes preferred. */
  public static final double SWITCH_MARGIN = 0.03;

  // Every morsel end multiplies both paths' sums by DECAY, so an average follows a changed
  // selectivity or a deoptimized stage. Decaying once per morsel rather than once per
  // flush keeps several morsels in each average: with one-row batches a morsel is a hundred
  // flushes, and an average of its latest morsel alone compares the two paths over different data.
  static final double DECAY = 0.9;

  private final double[] pathNanos = new double[2];
  private final double[] pathUnits = new double[2];
  private final AtomicLong morsels = new AtomicLong();
  private volatile double interpretedAverage = Double.NaN;
  private volatile double generatedAverage = Double.NaN;
  private volatile int preferred;
  private final IntConsumer settled;

  /** A choice that starts with the generated path preferred and reports to no listener. */
  public PathChoice() {
    this(GENERATED, null);
  }

  /**
   * A choice that starts with {@code preferred} preferred and reports the preferred path to {@code
   * settled} ({@code null} for none) at each flush that ends a morsel with both paths measured.
   */
  public PathChoice(int preferred, IntConsumer settled) {
    if (preferred != INTERPRETED && preferred != GENERATED) {
      throw new IllegalArgumentException("no such path: " + preferred);
    }
    this.preferred = preferred;
    this.settled = settled;
  }

  /**
   * Counts one morsel and returns the path it runs: the preferred path, the other one on an
   * exploring morsel or while the other has no sample (the preferred one without a sample first).
   */
  public int next() {
    long count = morsels.incrementAndGet();
    int best = preferred;
    if (Double.isNaN(average(best))) {
      return best;
    }
    if (Double.isNaN(average(1 - best)) || count % EXPLORE_EVERY == 0) {
      return 1 - best;
    }
    return best;
  }

  /** Whether {@code path} is the path {@link #next} prefers. */
  public boolean preferred(int path) {
    return preferred == path;
  }

  /**
   * Adds one worker's measured time and units on {@code path} since its last flush; returns {@code
   * true} when this flush changed the preferred path.
   */
  public synchronized boolean add(int path, long nanos, long units) {
    if (units <= 0) {
      return false;
    }
    pathNanos[path] += nanos;
    pathUnits[path] += units;
    double average = pathNanos[path] / pathUnits[path];
    if (path == INTERPRETED) {
      interpretedAverage = average;
    } else {
      generatedAverage = average;
    }
    int best = preferred;
    double incumbent = average(best);
    double other = average(1 - best);
    boolean moved = false;
    if (!Double.isNaN(incumbent)
        && !Double.isNaN(other)
        && other < incumbent * (1 - SWITCH_MARGIN)) {
      best = 1 - best;
      preferred = best;
      moved = true;
    }
    return moved;
  }

  /**
   * Ends one worker's morsel, after its last flush: decays both paths' sums by {@link #DECAY},
   * which leaves both averages unchanged and weighs later samples more, and reports the preferred
   * path to the listener once both paths have samples.
   */
  public synchronized void endMorsel() {
    for (int path = 0; path < 2; path++) {
      pathNanos[path] *= DECAY;
      pathUnits[path] *= DECAY;
    }
    if (settled != null && !Double.isNaN(interpretedAverage) && !Double.isNaN(generatedAverage)) {
      settled.accept(preferred);
    }
  }

  /** The decaying average time per unit of {@code path}, or NaN before any sample. */
  public double average(int path) {
    return path == INTERPRETED ? interpretedAverage : generatedAverage;
  }
}
