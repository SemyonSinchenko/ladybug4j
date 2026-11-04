package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * The worker-local profile counters of one task: one primitive slot per (metric, operator ID), plus
 * the index access mode an operator used. Operators add to it a few times per batch; nothing is
 * shared or synchronized. The coordinator merges it into the {@link QueryProfile} once, after the
 * worker was joined.
 *
 * <p>Native counterpart: the per-copy {@code OperatorMetrics} registered with the {@code Profiler}
 * ({@code src/include/common/profiler.h}), which native sums by key. Unlike native, collection is
 * always on: the counters are primitive adds, with no mutex-registered metric objects.
 *
 * <p>Lifetime: one worker of one task ({@code WORKER_LOCAL}).
 */
public final class OperatorProfile {

  private static final int METRICS = QueryProfile.Metric.values().length;

  private final int operatorCount;
  private final long[] counters;
  private final String[] indexModes;
  private final String[] switchFailures;

  OperatorProfile(int operatorCount) {
    this.operatorCount = operatorCount;
    this.counters = new long[METRICS * operatorCount];
    this.indexModes = new String[operatorCount];
    this.switchFailures = new String[operatorCount];
  }

  /** Adds {@code value} to {@code metric} of operator {@code operatorId}. */
  public void add(QueryProfile.Metric metric, int operatorId, long value) {
    counters[metric.ordinal() * operatorCount + operatorId] += value;
  }

  /** The counter value of {@code metric} for operator {@code operatorId}. */
  public long get(QueryProfile.Metric metric, int operatorId) {
    return counters[metric.ordinal() * operatorCount + operatorId];
  }

  /**
   * Records why this worker could not adopt an adaptive region's published stage and stayed on the
   * build-time kernels; only the first reason of a region is kept.
   */
  public void recordSwitchFailure(int operatorId, String reason) {
    if (switchFailures[operatorId] == null) {
      switchFailures[operatorId] = reason;
    }
  }

  /** The reason this worker did not adopt a region's stage, or {@code null}. */
  String switchFailure(int operatorId) {
    return switchFailures[operatorId];
  }

  /** Records the index access mode operator {@code operatorId} used. */
  public void recordIndexMode(int operatorId, String mode) {
    indexModes[operatorId] = mode;
  }

  int operatorCount() {
    return operatorCount;
  }

  long[] counters() {
    return counters;
  }

  String indexMode(int operatorId) {
    return indexModes[operatorId];
  }
}
