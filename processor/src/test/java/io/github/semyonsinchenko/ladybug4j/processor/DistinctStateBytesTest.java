package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import java.util.List;
import java.util.OptionalLong;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 124.7 "Distinct state bytes per entry": a distinct over an INT64, a TIMESTAMP, and an
 * INTERNAL_ID key, 32 bytes, keeps at most twice its key width plus 16 bytes per distinct entry
 * when its sink finalizes, duplicates from resets and workers included.
 */
@Timeout(300)
class DistinctStateBytesTest {

  private static final int SINK = 1;
  private static final int SCAN = 2;

  /** Twice the 32-byte key plus 16. */
  private static final double BOUND = 2 * 32 + 16;

  private static final int DISTINCT_PER_BATCH = 1000;
  private static final int BATCHES = 1000;
  private static final int COMBINATIONS = DISTINCT_PER_BATCH * BATCHES;

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  /**
   * 1 000 batches of 2 000 rows: 1 000 seeded (INT64, TIMESTAMP, INTERNAL_ID) combinations, each
   * twice within its batch. The INT64 key is the combination's number, unique across batches.
   */
  private static Source source() {
    SplittableRandom random = new SplittableRandom(1247);
    Object[][] rows = new Object[2 * DISTINCT_PER_BATCH][];
    for (int i = 0; i < DISTINCT_PER_BATCH; i++) {
      long timestamp = 1_700_000_000_000_000L + random.nextLong(1L << 40);
      long[] id = {random.nextInt(4), random.nextLong(1L << 32)};
      rows[i] = new Object[] {(long) i, timestamp, id};
      rows[i + DISTINCT_PER_BATCH] = new Object[] {(long) i, timestamp, id.clone()};
    }
    List<ChunkSpec> chunks =
        List.of(
            ChunkSpec.unflat(
                LogicalTypeId.INT64, LogicalTypeId.TIMESTAMP, LogicalTypeId.INTERNAL_ID));
    return new Source(0, chunks, List.of(Batch.of(rows)), BATCHES)
        .shiftingInt64(DISTINCT_PER_BATCH, BATCHES);
  }

  /**
   * Runs the distinct and returns its profile after checking that the result holds each combination
   * once, and that every native byte returned.
   */
  private QueryProfile run(ExecutionOptions options) {
    PhysicalPlan plan =
        AggregateTestPlans.distinct(
            source(),
            List.of(new DataPos(0, 0), new DataPos(0, 1), new DataPos(0, 2)),
            OptionalLong.empty());
    long baseline = governor.outstandingBytes();
    MemoryScope scope = MemoryScope.create("distinct-state-bytes", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(governor, scope, options);
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } finally {
        scope.close();
      }
      try (table) {
        assertEquals(COMBINATIONS, table.rowCount());
        boolean[] seen = new boolean[COMBINATIONS];
        for (long row = 0; row < table.rowCount(); row++) {
          int number = Math.toIntExact(table.getLong(row, 0));
          assertTrue(!seen[number], "combination " + number + " emitted twice");
          seen[number] = true;
        }
      }
    }
    assertEquals(baseline, governor.outstandingBytes());
    QueryProfile profile = context.profile();
    assertEquals(COMBINATIONS, profile.get(QueryProfile.Metric.AGGREGATE_GROUPS, SCAN));
    assertEquals(
        COMBINATIONS,
        profile.distinctState(SINK).entries()
            - profile.get(QueryProfile.Metric.AGGREGATE_DISTINCT_DUPLICATES, SINK));
    return profile;
  }

  @Test
  void aThirtyTwoByteKeyKeepsAtMostEightyBytesPerDistinctEntry() {
    QueryProfile profile = run(ExecutionOptions.withThreads(1));
    double perEntry = profile.distinctStateBytesPerEntry(SINK);
    assertTrue(perEntry > 32 && perEntry <= BOUND, "bytes per distinct entry: " + perEntry);
    // A table without chain links.
    assertEquals(0, profile.distinctState(SINK).linkBytes());
  }

  @Test
  void resetsAndWorkersKeepTheBoundWithTheirDuplicates() {
    QueryProfile profile =
        run(ExecutionOptions.withThreads(4).withAggregateDirectorySlots(1 << 14));
    long resets = profile.get(QueryProfile.Metric.AGGREGATE_RESETS, SINK);
    assertTrue(resets >= 10, "resets: " + resets);
    double perEntry = profile.distinctStateBytesPerEntry(SINK);
    assertTrue(perEntry <= BOUND, "bytes per distinct entry: " + perEntry);
  }
}
