package io.github.semyonsinchenko.ladybug4j.codegen;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The compile demand of every stage key one database has seen: the interpreted batches and time its
 * regions spent, summed over every prepared statement whose region has the key. Plans are cached by
 * exact query text, so texts that differ only in a literal share one key and one demand: each adds
 * to the same record, and the key compiles once their sum reaches the budget.
 *
 * <p>A record outlives the eviction of its class from the {@link StageCache}: the demand belongs to
 * the key, not to a compiled class. The map is bounded with least-recently-used eviction, and it is
 * read only when a statement is prepared, never per batch.
 *
 * <p>Lifetime: one database ({@code EXECUTION_GLOBAL}); thread-safe.
 */
final class StageDemand {

  /** The accumulated interpreted demand of one stage key; shared by its regions. */
  static final class Record {
    private final StageDemand owner;

    Record() {
      this(null);
    }

    Record(StageDemand owner) {
      this.owner = owner;
      this.warm = owner != null && owner.forceGenerated;
    }

    private final AtomicLong batches = new AtomicLong();
    private final AtomicLong nanos = new AtomicLong();
    // Morsel boundaries of warm regions of this key, over every worker and execution: the
    // exploration schedule, so short executions explore too.
    private final AtomicLong morsels = new AtomicLong();

    long batches() {
      return batches.get();
    }

    long addBatches(long delta) {
      return batches.addAndGet(delta);
    }

    long nanos() {
      return nanos.get();
    }

    long addNanos(long delta) {
      return nanos.addAndGet(delta);
    }

    /** Counts one morsel boundary of a warm region of this key and returns the count. */
    long nextMorsel() {
      return morsels.incrementAndGet();
    }

    void reset() {
      batches.set(0);
      nanos.set(0);
    }

    // Warm-up of the key's current class. A newly defined class runs in the bytecode interpreter
    // and C1 until C2 compiles it: about 600 invocations with long loops, then 50-140 ms of compile
    // time on a JIT thread. Its time per row before that says nothing about the class, so the
    // class is warm only when enough evaluations ran, enough wall time passed after the C2
    // threshold for the compile to finish, and the time per row stopped falling.
    private volatile boolean warm;
    private long warmRuns;
    private long warmNanos;
    private long thresholdReachedAt = -1;
    private double bestNanosPerRow = Double.MAX_VALUE;
    private double lastNanosPerRow = Double.NaN;

    /** Whether the key's current class is warm. */
    boolean warm() {
      return warm;
    }

    /** Whether workers always choose the generated path of this key (a test seam). */
    boolean forced() {
      return owner != null && owner.forceGenerated;
    }

    /** The foreground time spent warming the key's current class. */
    synchronized long warmNanos() {
      return warmNanos;
    }

    /**
     * Records one warm-up quantum of {@code runs} evaluations over {@code rows} input rows each,
     * which took {@code nanos} in total, at clock time {@code now}; returns whether the class is
     * warm.
     */
    synchronized boolean recordWarmUp(int runs, long rows, long nanos, long now) {
      if (warm) {
        return true;
      }
      warmRuns += runs;
      warmNanos += nanos;
      if (warmRuns >= WARM_THRESHOLD_RUNS && thresholdReachedAt < 0) {
        thresholdReachedAt = now;
      }
      if (rows > 0 && runs > 0) {
        double perRow = (double) nanos / ((double) rows * runs);
        lastNanosPerRow = perRow;
        bestNanosPerRow = Math.min(bestNanosPerRow, perRow);
      }
      if (thresholdReachedAt >= 0
          && warmRuns >= WARM_RUNS
          && now - thresholdReachedAt >= WARM_COMPILE_NANOS
          && lastNanosPerRow <= WARM_SETTLED * bestNanosPerRow) {
        warm = true;
      }
      return warm;
    }

    /** The settled time per row of the last warm-up quantum, or NaN before any. */
    synchronized double warmNanosPerRow() {
      return lastNanosPerRow;
    }

    /** A new class of the key was defined: it starts cold. */
    synchronized void newClass() {
      warm = owner != null && owner.forceGenerated;
      warmRuns = 0;
      warmNanos = 0;
      thresholdReachedAt = -1;
      bestNanosPerRow = Double.MAX_VALUE;
      lastNanosPerRow = Double.NaN;
    }

    /** Marks the class warm without a warm-up; for tests and for forced generated paths. */
    synchronized void markWarm() {
      warm = true;
    }
  }

  /** Evaluations after which C2's tiered policy has queued a stage method with long loops. */
  static final long WARM_THRESHOLD_RUNS = 600;

  /** Evaluations a class runs before it can be warm. */
  static final long WARM_RUNS = 1_500;

  /** Wall time after the C2 threshold that the compile is given before the class can be warm. */
  static final long WARM_COMPILE_NANOS = 150_000_000L;

  /** A quantum's time per row within this factor of the best one counts as settled. */
  static final double WARM_SETTLED = 1.15;

  private final Map<StageCacheKey, Record> records;

  StageDemand(int capacity) {
    if (capacity < 1) {
      throw new IllegalArgumentException("the demand capacity must be positive: " + capacity);
    }
    this.records =
        new LinkedHashMap<>(16, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<StageCacheKey, Record> eldest) {
            return size() > capacity;
          }
        };
  }

  /** The record of {@code key}, created empty on first use. */
  synchronized Record of(StageCacheKey key) {
    return records.computeIfAbsent(key, ignored -> new Record(this));
  }

  private volatile boolean forceGenerated;

  /**
   * Test seam: classes published from now on count as warm at once, and workers always choose the
   * generated path where one is published.
   */
  void forceGenerated(boolean force) {
    this.forceGenerated = force;
  }

  /** Whether workers always choose a published generated path. */
  boolean forcesGenerated() {
    return forceGenerated;
  }

  /** The number of keys with a record. */
  synchronized int size() {
    return records.size();
  }
}
