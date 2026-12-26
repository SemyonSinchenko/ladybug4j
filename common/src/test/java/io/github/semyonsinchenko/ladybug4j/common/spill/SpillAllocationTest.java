package io.github.semyonsinchenko.ladybug4j.common.spill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Writing and reading a spill batch allocates a plan-sized number of heap objects that does not
 * grow with its rows, and writing allocates no native memory at all.
 */
@Timeout(600)
@Tag(AllocationBudget.TAG)
class SpillAllocationTest {

  private static final int SMALL = 1_000;
  private static final int LARGE = 20_000;

  @TempDir Path temp;

  private static SpillColumns columns(MemoryGovernor governor, MemoryScope scope, int rows) {
    SpillColumns columns = new SpillColumns(governor, scope, 0);
    long[] values = new long[rows];
    boolean[] nulls = new boolean[rows];
    String[] strings = new String[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
      nulls[i] = i % 9 == 0;
      strings[i] = "s" + i;
    }
    columns.fixed(SpillColumns.field("v", new IpcType.Int(64, true), "INT64"), 8, values, nulls);
    columns.largeUtf8("s", strings);
    return columns;
  }

  @Test
  void writeAndReadHeapBytesDoNotGrowWithRows() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(1L << 32, metrics);
    MemoryScope scope = MemoryScope.create("spill allocation", ScopeRole.QUERY);
    try (SpillManager manager = SpillManager.open(new SpillOptions(temp, 0))) {
      SpillDirectory directory = manager.openExecution(1);
      long[] write = new long[2];
      long[] read = new long[2];
      int[] rows = {SMALL, LARGE};
      for (int r = 0; r < 2; r++) {
        int count = rows[r];
        SpillColumns columns = columns(governor, scope, count);
        SpillBatch batch = columns.batch(rows[r]);
        SpillFile file;
        try (SpillWriter writer = directory.newArrowFile("w" + r, columns.schema(), metrics)) {
          long ownersBefore = metrics.snapshot().ownersAllocated();
          write[r] = AllocationBudget.bytesPerIteration(100, 50, () -> writer.write(batch));
          assertEquals(
              ownersBefore, metrics.snapshot().ownersAllocated(), "writing allocates no owner");
          file = writer.finish();
        }
        try (SpillReader reader = SpillReader.open(file)) {
          // Reads allocate an owner per batch; a one-time growth inside the first rounds after a
          // short warm-up measured as zero, so the reads warm up longer than the writes.
          read[r] =
              AllocationBudget.bytesPerIteration(
                  1000,
                  50,
                  () -> {
                    try (SpillReader.Batch back = reader.read(0, governor, scope)) {
                      assertEquals(count, back.rows());
                    }
                  });
        }
        file.delete();
        columns.close();
      }
      assertTrue(
          write[1] <= write[0] + AllocationBudget.OBJECT_BYTES,
          "write heap bytes per batch grow with rows: " + write[0] + " -> " + write[1]);
      assertTrue(
          read[1] <= read[0] + AllocationBudget.OBJECT_BYTES,
          "read heap bytes per batch grow with rows: " + read[0] + " -> " + read[1]);
      directory.close();
    }
    scope.close();
    governor.close();
  }

  /**
   * Pipeline-runtime "Spill checks stay off the per-batch path": a consumer within its grant checks
   * it without allocating and without asking the planner.
   */
  @Test
  void aGrantCheckWithinTheGrantAllocatesNothing() {
    io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager manager =
        new io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager(
            1L << 30, 1L << 30, java.time.Duration.ofSeconds(5));
    MemoryGovernor governor =
        MemoryGovernor.child(
            manager,
            io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool.EXECUTION,
            "query 1",
            1L << 30,
            0,
            new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("grant check", ScopeRole.QUERY);
    try (SpillManager spill = SpillManager.open(new SpillOptions(temp, 0))) {
      MemoryPlanner planner = new MemoryPlanner(manager, spill, MemoryPlanner.Settings.defaults());
      QueryMemoryPlan plan = planner.openQuery(governor, 1);
      TestConsumer consumer = new TestConsumer("c", plan, scope, 1 << 16);
      plan.register(consumer);
      consumer.append(1 << 16);
      long recomputations = planner.recomputations();
      long bytes = AllocationBudget.bytesPerIteration(20_000, 2_000, consumer::checkGrant);
      assertEquals(0, bytes, "heap bytes per grant check");
      assertEquals(recomputations, planner.recomputations());
      consumer.dropAll();
      plan.close();
    }
    scope.close();
    governor.close();
  }
}
