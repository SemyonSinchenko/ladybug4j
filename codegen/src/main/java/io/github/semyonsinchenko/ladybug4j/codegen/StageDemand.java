package io.github.semyonsinchenko.ladybug4j.codegen;

import java.util.Arrays;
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

    void reset() {
      batches.set(0);
      nanos.set(0);
    }

    // Warm-up of the key's current class. A newly defined class runs in the bytecode interpreter
    // and C1 until C2 compiles it, then 50-140 ms of compile time pass on a JIT thread. Its time
    // per row before that says nothing about the class, so the class is warm only when C2's
    // thresholds were passed, enough wall time passed after them for the compile to finish, and
    // the time per row stopped falling for batches of the same size, or a bounded number of
    // quanta ran after the rest held. A failed evaluation is no sample.
    private volatile boolean warm;
    private long warmRuns;
    private long warmRows;
    private long warmNanos;
    private long thresholdReachedAt = -1;
    private int quantaSinceReady;
    // Per power-of-two class of a quantum's input rows: the best time per row and the samples.
    private final double[] bestNanosPerRow = new double[64];
    private final int[] samples = new int[64];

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
     * warm. A quantum that ended in an evaluation error ({@code failed}) counts only its time,
     * against the warm-up share.
     */
    synchronized boolean recordWarmUp(int runs, long rows, long nanos, boolean failed, long now) {
      if (warm) {
        return true;
      }
      warmNanos += nanos;
      if (failed || runs <= 0 || rows <= 0) {
        return false;
      }
      warmRuns += runs;
      warmRows = saturatedAdd(warmRows, rows * runs);
      if (thresholdReachedAt < 0
          && (warmRuns > C2_INVOCATIONS
              || (warmRuns > WARM_THRESHOLD_RUNS && warmRuns + warmRows > C2_WORK))) {
        thresholdReachedAt = now;
      }
      int size = 63 - Long.numberOfLeadingZeros(rows);
      double perRow = (double) nanos / ((double) rows * runs);
      boolean settled = samples[size] > 0 && perRow <= WARM_SETTLED * bestNanosPerRow[size];
      bestNanosPerRow[size] = samples[size] == 0 ? perRow : Math.min(bestNanosPerRow[size], perRow);
      samples[size]++;
      if (thresholdReachedAt >= 0
          && warmRuns >= WARM_RUNS
          && now - thresholdReachedAt >= WARM_COMPILE_NANOS
          && (settled || ++quantaSinceReady >= WARM_SETTLE_QUANTA)) {
        warm = true;
      }
      return warm;
    }

    private static long saturatedAdd(long a, long b) {
      long sum = a + b;
      return sum < 0 ? Long.MAX_VALUE : sum;
    }

    /** A new class of the key was defined: it starts cold. */
    synchronized void newClass() {
      warm = owner != null && owner.forceGenerated;
      warmRuns = 0;
      warmRows = 0;
      warmNanos = 0;
      thresholdReachedAt = -1;
      quantaSinceReady = 0;
      Arrays.fill(samples, 0);
    }

    /** Marks the class warm without a warm-up; for tests and for forced generated paths. */
    synchronized void markWarm() {
      warm = true;
    }
  }

  /**
   * Evaluations after which C2's tiered policy queues a stage method once evaluations plus their
   * rows (loop iterations) pass {@link #C2_WORK}: HotSpot's {@code Tier4MinInvocationThreshold}.
   */
  static final long WARM_THRESHOLD_RUNS = 600;

  /** Evaluations plus rows after which C2 queues the method: {@code Tier4CompileThreshold}. */
  static final long C2_WORK = 15_000;

  /** Evaluations after which C2 queues the method in any case: {@code Tier4InvocationThreshold}. */
  static final long C2_INVOCATIONS = 5_000;

  /** Quanta after the other conditions hold after which a class is warm, settled or not. */
  static final int WARM_SETTLE_QUANTA = 16;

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
