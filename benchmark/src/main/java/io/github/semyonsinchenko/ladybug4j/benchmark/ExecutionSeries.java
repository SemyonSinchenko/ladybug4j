package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * The wall time of every warm-up and measured execution of one fork, in execution order (change
 * 124.10, design D4). Up to {@link #LIMIT} executions are kept whole; beyond that the first {@link
 * #COMPLETE} stay and the rest is a uniform reservoir sample of {@link #COMPLETE} entries, with a
 * fixed seed so a rerun samples the same positions.
 *
 * <p>Allocates its arrays once; {@link #add} allocates nothing. Not thread-safe.
 */
final class ExecutionSeries {

  /** The leading executions that are always kept; from the harness configuration. */
  static final int COMPLETE = HarnessConfig.smallInteger("runner.series.completeExecutions");

  /** The most entries a series keeps. */
  static final int LIMIT = 2 * COMPLETE;

  private final long[] nanos = new long[LIMIT];
  private final SplittableRandom random;
  // The execution index of each reservoir entry; null until the first execution past LIMIT.
  private long[] reservoirIndex;
  private long executions;
  private long warmupExecutions = -1;

  ExecutionSeries(long seed) {
    random = new SplittableRandom(seed);
  }

  /** Adds the next execution's wall time. */
  void add(long time) {
    long execution = executions++;
    if (execution < LIMIT) {
      nanos[(int) execution] = time;
      return;
    }
    if (reservoirIndex == null) {
      reservoirIndex = new long[COMPLETE];
      for (int slot = 0; slot < COMPLETE; slot++) {
        reservoirIndex[slot] = COMPLETE + slot;
      }
    }
    // Algorithm R over the executions from COMPLETE on: this one is number execution - COMPLETE.
    long slot = random.nextLong(execution - COMPLETE + 1);
    if (slot < COMPLETE) {
      nanos[COMPLETE + (int) slot] = time;
      reservoirIndex[(int) slot] = execution;
    }
  }

  /** Marks the executions added so far as warm-up and the following ones as measured. */
  void endWarmup() {
    warmupExecutions = executions;
  }

  /**
   * The series as the result document lists it: {@code executions}, {@code warmupExecutions} (the
   * executions before it are warm-up), {@code sampled}, {@code index} (each kept entry's execution
   * number when sampled, else null), and {@code nanos}, in execution order.
   */
  Map<String, Object> toJson() {
    int kept = (int) Math.min(executions, LIMIT);
    long[] index = null;
    long[] times = Arrays.copyOf(nanos, kept);
    if (reservoirIndex != null) {
      // Restore execution order in the reservoir half; sort (index, time) pairs by index.
      long[][] pairs = new long[COMPLETE][];
      for (int slot = 0; slot < COMPLETE; slot++) {
        pairs[slot] = new long[] {reservoirIndex[slot], nanos[COMPLETE + slot]};
      }
      Arrays.sort(pairs, (left, right) -> Long.compare(left[0], right[0]));
      index = new long[LIMIT];
      for (int i = 0; i < COMPLETE; i++) {
        index[i] = i;
      }
      for (int slot = 0; slot < COMPLETE; slot++) {
        index[COMPLETE + slot] = pairs[slot][0];
        times[COMPLETE + slot] = pairs[slot][1];
      }
    }
    Map<String, Object> json = new LinkedHashMap<>();
    json.put("executions", executions);
    json.put("warmupExecutions", warmupExecutions < 0 ? executions : warmupExecutions);
    json.put("sampled", index != null);
    json.put("index", index == null ? null : list(index));
    json.put("nanos", list(times));
    return json;
  }

  private static List<Object> list(long[] values) {
    List<Object> list = new ArrayList<>(values.length);
    for (long value : values) {
      list.add(value);
    }
    return list;
  }
}
