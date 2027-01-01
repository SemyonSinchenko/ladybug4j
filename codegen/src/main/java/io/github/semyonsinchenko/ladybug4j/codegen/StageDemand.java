package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.processor.PathChoice;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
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
 * <p>Earlier processes' measurements come from the database's {@link StageProfileStore}: a key's
 * record starts with the interpreted time its profile still carries, so a key that reached the
 * compile budget in an earlier process requests its compilation at its first flush, and with the
 * path its earlier morsels preferred more often. {@link #save} and {@link #saveIfDue} write the
 * records this process used back to the store.
 *
 * <p>Lifetime: one database ({@code EXECUTION_GLOBAL}); thread-safe.
 */
final class StageDemand {

  /** The accumulated interpreted demand of one stage key; shared by its regions. */
  static final class Record {
    private final StageDemand owner;
    private final String digest;
    private final int startPath;

    Record() {
      this(null, null, null, 0);
    }

    Record(StageDemand owner, String digest, StageProfile.Entry prior, long priorNanos) {
      this.owner = owner;
      this.digest = digest;
      this.warm = owner != null && owner.forceGenerated;
      this.nanos.set(priorNanos);
      this.startPath =
          prior != null && prior.interpretedWins() > prior.generatedWins()
              ? PathChoice.INTERPRETED
              : PathChoice.GENERATED;
    }

    private final AtomicLong batches = new AtomicLong();
    private final AtomicLong nanos = new AtomicLong();
    // Morsel ends that preferred each path since the last write of the profile.
    private final AtomicInteger generatedWins = new AtomicInteger();
    private final AtomicInteger interpretedWins = new AtomicInteger();

    /** The path a new choice over this key starts preferring: its profile's more frequent one. */
    int startPath() {
      return startPath;
    }

    /** Counts a morsel end that left {@code path} preferred; a {@link PathChoice} listener. */
    void settled(int path) {
      (path == PathChoice.GENERATED ? generatedWins : interpretedWins).incrementAndGet();
    }

    /** A new path choice over this key, starting at its prior and counting its morsel ends. */
    PathChoice newChoice() {
      return new PathChoice(startPath, this::settled);
    }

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

    /**
     * Whether the class passed C2's thresholds and its warm-up runs and only waits, at clock time
     * {@code now}, for the compile margin: C2 has queued the stage's methods, and evaluations
     * before the margin passes buy nothing but foreground time.
     */
    synchronized boolean waitsForCompile(long now) {
      return !warm
          && thresholdReachedAt >= 0
          && warmRuns >= WARM_RUNS
          && now - thresholdReachedAt < WARM_COMPILE_NANOS;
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

  private final StageProfileStore store;

  // The prior of a seeded key without a profile record (the compile budget), or -1.
  private final long seedNanos;

  StageDemand(int capacity) {
    this(capacity, StageProfileStore.IN_MEMORY);
  }

  StageDemand(int capacity, StageProfileStore store) {
    this(capacity, store, -1);
  }

  /**
   * A demand reading priors from {@code store}; {@code seedNanos} is the prior of a key the shipped
   * {@link StageSeed} holds and the profile does not, or -1 to ignore the seed.
   */
  StageDemand(int capacity, StageProfileStore store, long seedNanos) {
    this.store = store;
    this.seedNanos = seedNanos;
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

  /** The record of {@code key}, created on first use from its profile prior, if any. */
  synchronized Record of(StageCacheKey key) {
    Record record = records.get(key);
    if (record == null) {
      String digest = key.digest();
      StageProfile.Entry prior = store.prior(digest);
      long priorNanos =
          prior != null
              ? store.decayedNanos(prior)
              : seedNanos >= 0 && StageSeed.contains(digest) ? seedNanos : 0;
      record = new Record(this, digest, prior, priorNanos);
      records.put(key, record);
    }
    return record;
  }

  /**
   * Writes the records of this process's keys to the store when a write is due; called from the
   * compile thread after each compilation.
   */
  void saveIfDue() {
    if (store.due()) {
      save();
    }
  }

  /** Writes the records of this process's keys to the store; called once the database closes. */
  void save() {
    store.save(used());
  }

  /** The profile records of the keys this process holds, their wins since the last write taken. */
  private synchronized List<StageProfile.Entry> used() {
    List<StageProfile.Entry> used = new ArrayList<>(records.size());
    for (Record record : records.values()) {
      used.add(
          new StageProfile.Entry(
              record.digest,
              Math.max(0, record.nanos()),
              record.generatedWins.getAndSet(0),
              record.interpretedWins.getAndSet(0),
              0));
    }
    return used;
  }

  /** The digests of every key with a record, sorted; the stage seed generator reads them. */
  synchronized List<String> digests() {
    List<String> digests = new ArrayList<>(records.size());
    for (Record record : records.values()) {
      digests.add(record.digest);
    }
    digests.sort(null);
    return digests;
  }

  /** The store this demand reads its priors from and writes to. */
  StageProfileStore store() {
    return store;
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
