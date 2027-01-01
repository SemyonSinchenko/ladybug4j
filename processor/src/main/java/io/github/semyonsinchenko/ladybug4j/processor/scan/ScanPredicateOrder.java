package io.github.semyonsinchenko.ladybug4j.processor.scan;

import java.util.Arrays;

/**
 * The measured order of one scan's predicate stages, shared by every worker and execution of a
 * prepared statement. Stages start in the planned order ({@link ScanPredicates}: estimated pass
 * fraction). Workers add, per stage, the rows it was given, the rows it kept and the time of its
 * timed evaluations, and per slot the time of its timed decodes; each worker adds, per flush, only
 * its fastest timed call per stage and per slot, so a single call that a pause, a page miss or a
 * cold code path slowed many times over does not move the order. A slot is decoded by the first
 * stage in the order that reads it, so its decode time belongs to the slot, not to the stage that
 * happened to run first; a stage's cost at a position is its evaluation time plus the decode time
 * of the slots no earlier stage read. Once every stage has enough rows, the order becomes the one
 * that places, position by position, the stage with the least such cost per input row over the
 * share of rows it drops. For independent predicates over distinct slots that order is optimal and
 * needs no exploration: every stage keeps seeing rows unless an earlier one drops all of them,
 * which no order would improve. A pass rate measured behind other stages is conditional on them, so
 * correlated predicates are judged by their joint effect in the current order. The order changes
 * only when its expected time per row, computed from the same measurements, is lower than the
 * current order's by more than {@link #SWITCH_MARGIN}.
 *
 * <p>A stage that may raise stays behind every stage that precedes it in application order, as in
 * the planned order, so every order keeps the rows and errors of the filters alone.
 *
 * <p>Lifetime: one scan of one prepared statement; thread-safe. Workers add under the monitor at
 * most once per {@link ScanPredicateFilter#FLUSH_BATCHES} batches and at close, and read the
 * published order, an immutable array, once per batch.
 */
public final class ScanPredicateOrder {

  /** The least relative gain in expected time per row that changes the order. */
  static final double SWITCH_MARGIN = 0.05;

  /** Rows a stage must have been given, in total and on timed calls, before the order changes. */
  static final long MIN_ROWS = 4096;

  /**
   * Above this many rows given to the first stage, every sum halves, so older batches weigh less. A
   * flush adds at most one timed call per stage, so this leaves several flushes of timed rows above
   * {@link #MIN_ROWS} after halving.
   */
  static final double DECAY_ROWS = 1 << 20;

  private final int[] application;
  private final boolean[] mayRaise;
  private final boolean[][] stageSlots;
  private final double[] rowsIn;
  private final double[] rowsKept;
  private final double[] evaluationNanos;
  private final double[] evaluationRows;
  private final double[] decodeNanos;
  private final double[] decodeRows;
  // Scratch of the order computation; used only under the monitor.
  private final boolean[] placed;
  private final boolean[] decoded;
  private final int[] candidate;
  private volatile int[] order;
  private long switches;

  /**
   * The order of stages in planned order whose application ranks are {@code application} (0 is the
   * conjunct the plan applied first), of which {@code mayRaise} may raise, and which read the slots
   * {@code stageSlots} marks.
   */
  ScanPredicateOrder(int[] application, boolean[] mayRaise, boolean[][] stageSlots) {
    int stages = application.length;
    int slots = stageSlots.length == 0 ? 0 : stageSlots[0].length;
    this.application = application.clone();
    this.mayRaise = mayRaise.clone();
    this.stageSlots = new boolean[stages][];
    for (int stage = 0; stage < stages; stage++) {
      this.stageSlots[stage] = stageSlots[stage].clone();
    }
    this.rowsIn = new double[stages];
    this.rowsKept = new double[stages];
    this.evaluationNanos = new double[stages];
    this.evaluationRows = new double[stages];
    this.decodeNanos = new double[slots];
    this.decodeRows = new double[slots];
    this.placed = new boolean[stages];
    this.decoded = new boolean[slots];
    this.candidate = new int[stages];
    int[] planned = new int[stages];
    for (int stage = 0; stage < stages; stage++) {
      planned[stage] = stage;
    }
    this.order = planned;
  }

  /**
   * The current order: the stage at each position. Never modified; a change publishes a new one.
   */
  int[] order() {
    return order;
  }

  /** The number of slots the stages may read. */
  int slots() {
    return decodeNanos.length;
  }

  /** Whether {@code stage} reads {@code slot}. */
  boolean reads(int stage, int slot) {
    return stageSlots[stage][slot];
  }

  /** How many times the order changed. */
  public synchronized long switches() {
    return switches;
  }

  /**
   * Adds one worker's counts since its last flush: per stage the rows given and kept and the
   * nanoseconds and rows of its fastest timed evaluation, per slot those of its fastest timed
   * decode; then reorders when they show a better order. The arrays are the worker's; the caller
   * clears them afterwards.
   */
  synchronized void add(
      long[] in,
      long[] kept,
      long[] stageNanos,
      long[] stageTimedRows,
      long[] slotNanos,
      long[] slotTimedRows) {
    for (int stage = 0; stage < application.length; stage++) {
      rowsIn[stage] += in[stage];
      rowsKept[stage] += kept[stage];
    }
    for (int stage = 0; stage < application.length; stage++) {
      evaluationNanos[stage] += stageNanos[stage];
      evaluationRows[stage] += stageTimedRows[stage];
    }
    for (int slot = 0; slot < decodeNanos.length; slot++) {
      decodeNanos[slot] += slotNanos[slot];
      decodeRows[slot] += slotTimedRows[slot];
    }
    if (rowsIn[order[0]] > DECAY_ROWS) {
      halve(rowsIn);
      halve(rowsKept);
      halve(evaluationNanos);
      halve(evaluationRows);
      halve(decodeNanos);
      halve(decodeRows);
    }
    reorder();
  }

  private static void halve(double[] sums) {
    for (int i = 0; i < sums.length; i++) {
      sums[i] *= 0.5;
    }
  }

  private void reorder() {
    for (int stage = 0; stage < application.length; stage++) {
      if (rowsIn[stage] < MIN_ROWS || evaluationRows[stage] < MIN_ROWS) {
        return;
      }
    }
    int[] current = order;
    Arrays.fill(placed, false);
    Arrays.fill(decoded, false);
    for (int position = 0; position < candidate.length; position++) {
      int best = -1;
      double bestRank = 0;
      for (int stage = 0; stage < application.length; stage++) {
        if (placed[stage] || !mayRunNext(stage)) {
          continue;
        }
        double rank = rank(stage);
        if (best < 0 || rank < bestRank) {
          best = stage;
          bestRank = rank;
        }
      }
      placed[best] = true;
      markDecoded(best);
      candidate[position] = best;
    }
    if (expectedNanosPerRow(candidate) < (1 - SWITCH_MARGIN) * expectedNanosPerRow(current)) {
      order = candidate.clone();
      switches++;
    }
  }

  /** Whether {@code stage} may run before the stages not yet placed. */
  private boolean mayRunNext(int stage) {
    if (!mayRaise[stage]) {
      return true;
    }
    for (int other = 0; other < application.length; other++) {
      if (!placed[other] && application[other] < application[stage]) {
        return false;
      }
    }
    return true;
  }

  /**
   * Cost per input row after the stages placed so far over the share of rows dropped; a stage that
   * drops nothing ranks last.
   */
  private double rank(int stage) {
    double dropped = 1 - rowsKept[stage] / rowsIn[stage];
    return dropped <= 0 ? Double.MAX_VALUE : nanosPerRow(stage) / dropped;
  }

  /** Evaluation time per row of {@code stage} plus the decode time of its slots not yet decoded. */
  private double nanosPerRow(int stage) {
    double nanos = evaluationNanos[stage] / evaluationRows[stage];
    boolean[] reads = stageSlots[stage];
    for (int slot = 0; slot < reads.length; slot++) {
      if (reads[slot] && !decoded[slot] && decodeRows[slot] > 0) {
        nanos += decodeNanos[slot] / decodeRows[slot];
      }
    }
    return nanos;
  }

  private void markDecoded(int stage) {
    boolean[] reads = stageSlots[stage];
    for (int slot = 0; slot < reads.length; slot++) {
      decoded[slot] |= reads[slot];
    }
  }

  /** The expected time per input row of {@code stages} in that order, from the measured rates. */
  private double expectedNanosPerRow(int[] stages) {
    Arrays.fill(decoded, false);
    double reaching = 1;
    double nanos = 0;
    for (int stage : stages) {
      nanos += reaching * nanosPerRow(stage);
      markDecoded(stage);
      reaching *= rowsKept[stage] / rowsIn[stage];
    }
    return nanos;
  }
}
