package io.github.semyonsinchenko.ladybug4j.processor;

import java.util.concurrent.atomic.AtomicLong;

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
 * starts preferred: a caller asks only once its stage is published and warm.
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

  // Each flush multiplies its path's sums by DECAY first, so an average follows a changed
  // selectivity or a deoptimized stage.
  private static final double DECAY = 0.9;

  private final double[] pathNanos = new double[2];
  private final double[] pathUnits = new double[2];
  private final AtomicLong morsels = new AtomicLong();
  private volatile double interpretedAverage = Double.NaN;
  private volatile double generatedAverage = Double.NaN;
  private volatile int preferred = GENERATED;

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
    pathNanos[path] = pathNanos[path] * DECAY + nanos;
    pathUnits[path] = pathUnits[path] * DECAY + units;
    double average = pathNanos[path] / pathUnits[path];
    if (path == INTERPRETED) {
      interpretedAverage = average;
    } else {
      generatedAverage = average;
    }
    int best = preferred;
    double incumbent = average(best);
    double other = average(1 - best);
    if (!Double.isNaN(incumbent)
        && !Double.isNaN(other)
        && other < incumbent * (1 - SWITCH_MARGIN)) {
      preferred = 1 - best;
      return true;
    }
    return false;
  }

  /** The decaying average time per unit of {@code path}, or NaN before any sample. */
  public double average(int path) {
    return path == INTERPRETED ? interpretedAverage : generatedAverage;
  }
}
