package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The warm statistics of a result document over the pooled measured times of every fork. */
final class Statistics {

  private Statistics() {}

  /**
   * Run count, median (the mean of the two middle values for an even count), nearest-rank p95,
   * mean, and minimum of {@code times}, in nanoseconds.
   */
  static Map<String, Object> summarize(List<Long> times) {
    long[] sorted = new long[times.size()];
    for (int i = 0; i < sorted.length; i++) {
      sorted[i] = times.get(i);
    }
    Arrays.sort(sorted);
    int n = sorted.length;
    Map<String, Object> summary = new LinkedHashMap<>();
    summary.put("runs", n);
    if (n == 0) {
      summary.put("medianNanos", null);
      summary.put("p95Nanos", null);
      summary.put("meanNanos", null);
      summary.put("minNanos", null);
      return summary;
    }
    double median = (n & 1) == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] / 2.0 + sorted[n / 2] / 2.0);
    // Nearest rank: the smallest value with at least 95% of the values at or below it.
    int rank = (int) Math.ceil(0.95 * n);
    double sum = 0;
    for (long time : sorted) {
      sum += time;
    }
    summary.put("medianNanos", median);
    summary.put("p95Nanos", sorted[rank - 1]);
    summary.put("meanNanos", sum / n);
    summary.put("minNanos", sorted[0]);
    return summary;
  }
}
