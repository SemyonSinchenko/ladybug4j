package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.List;
import java.util.concurrent.CancellationException;

/**
 * Native {@code PlannerRelDirectionStats} of one stored direction of one relationship table: the
 * visible relationship rows, the bound nodes with at least one visible row, and the maximum degree.
 * Native computes them by scanning CSR degrees and caches them by table change epoch; they are not
 * persisted. On a clean checkpointed file the row count equals native {@code getNumTotalRows}.
 *
 * <p>Lifetime: immutable values ({@code IMMUTABLE_PLAN}); computing them holds no lease, pin, or
 * buffer after return.
 */
public record RelDirectionStatistics(long numRows, long numActiveBoundNodes, long maxDegree) {

  public RelDirectionStatistics {
    if (numRows < 0 || numActiveBoundNodes < 0 || maxDegree < 0) {
      throw new IllegalArgumentException("negative relationship direction statistics");
    }
  }

  /** Native {@code boundKeysUnique}: every bound node has at most one relationship. */
  public boolean boundKeysUnique() {
    return maxDegree <= 1;
  }

  /** The statistics of one direction, without decode accounting. */
  public static RelDirectionStatistics compute(
      RelTable table,
      RelDirection direction,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope) {
    return compute(table, direction, snapshot, governor, scope, new ScanMetrics());
  }

  /**
   * Walks every node group of {@code direction} in header batches. Frames and scratch are reserved
   * from {@code governor} under {@code scope} and released before return, on failure too.
   *
   * @throws CancellationException when {@code scope} is closed or the thread is interrupted;
   *     checked before the scan state opens and once per node group, and nothing is returned
   * @throws io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException for a corrupt CSR
   *     header
   */
  public static RelDirectionStatistics compute(
      RelTable table,
      RelDirection direction,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope,
      ScanMetrics metrics) {
    if (scope.isClosed()) {
      throw new CancellationException(
          table.tableName() + " " + direction.lowerName() + ": statistics scope closed");
    }
    long[] totals = new long[3];
    try (RelTableScanState state = table.scan(snapshot, direction, List.of(0), governor, scope)) {
      state.accumulateDegreeStatistics(
          totals,
          () -> {
            if (scope.isClosed()) {
              throw new CancellationException(
                  table.tableName() + " " + direction.lowerName() + ": statistics scope closed");
            }
            if (Thread.currentThread().isInterrupted()) {
              throw new CancellationException(
                  table.tableName() + " " + direction.lowerName() + ": statistics interrupted");
            }
          });
      metrics.accumulate(state.metrics());
    }
    return new RelDirectionStatistics(totals[0], totals[1], totals[2]);
  }
}
