package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.spill.MemoryPlanner;
import io.github.semyonsinchenko.ladybug4j.common.spill.QueryMemoryPlan;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillManager;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillOptions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTableRun;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A weighted join table ({@link HashTable#enableWeights}) stores a tuple appended at multiplicity
 * {@code m} as one entry of weight {@code m}; the weight is the table's one state column, so it
 * survives a sealed run's spill and restore, and a sub-partition pass table copies it with the
 * entry. A table without weights stores {@code m} equal entries of weight one.
 */
class WeightedHashTableTest {

  private static final int ROWS = 5_000;

  @TempDir Path temp;

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  private HashTableFixture fixture(boolean weighted) {
    HashTableFixture fixture =
        new HashTableFixture(
            governor,
            HashTableTest.options(2, 10, false),
            List.of(PhysicalTypeId.INT64),
            KeyEquality.JOIN,
            weighted ? 8 : 0,
            HashTable.NO_ROW_LIMIT,
            false);
    if (weighted) {
      fixture.table.enableWeights();
    }
    return fixture;
  }

  private static Object[][] rows() {
    Object[][] rows = new Object[ROWS][];
    for (int i = 0; i < ROWS; i++) {
      rows[i] = new Object[] {(long) i};
    }
    return rows;
  }

  /** Each key's entries as weights, in chain order. */
  private static List<Long> weights(HashTableFixture fixture, long key) {
    return fixture.entries(key).stream().map(fixture.table::weight).toList();
  }

  @Test
  void aWeightedTableStoresEachTupleOnceWithItsMultiplicity() {
    for (boolean weighted : new boolean[] {true, false}) {
      try (HashTableFixture fixture = fixture(weighted)) {
        HashTable.WorkerPartitions partitions =
            fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
        fixture.appendTo(partitions, rows(), 0, 3);
        fixture.table.publish(0, partitions);
        fixture.table.finalizeState();
        for (long key : new long[] {0, 17, ROWS - 1}) {
          assertEquals(weighted ? List.of(3L) : List.of(1L, 1L, 1L), weights(fixture, key));
        }
      }
    }
  }

  @Test
  void onlyAOneColumnStateTableTakesWeights() {
    try (HashTableFixture fixture = fixture(false)) {
      assertThrows(IllegalStateException.class, fixture.table::enableWeights);
    }
  }

  @Test
  void weightsSurviveASpilledRunAndASubPartitionPass() {
    SpillManager spill = SpillManager.open(new SpillOptions(temp, 0));
    MemoryManager manager = new MemoryManager(1L << 32, 1L << 32, Duration.ofSeconds(5));
    QueryMemoryPlan plan =
        new MemoryPlanner(manager, spill, MemoryPlanner.Settings.defaults()).openQuery(governor, 7);
    MemoryScope readScope = MemoryScope.create("read", ScopeRole.QUERY);
    try (HashTableFixture fixture = fixture(true)) {
      fixture.table.enableSpill(new int[] {Long.BYTES});
      HashTable.WorkerPartitions partitions =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      HashTable pass = fixture.table.joinPassTable();
      HashTable.WorkerPartitions copies = null;
      try {
        fixture.appendTo(partitions, rows(), 0, 5);
        HashTableRun.Home home =
            new HashTableRun.Home(new OperatorSpill(plan, 1, "t", governor.metrics()), "t1");
        List<HashTableRun> runs = partitions.seal(home, 0);
        assertTrue(pass.weighted(), "a pass table of a weighted table is weighted");
        copies = pass.openPartitions(governor, 0, 0, 1);
        long copied = 0;
        for (HashTableRun run : runs) {
          assertEquals(run.bytes(), run.trySpill());
          run.restore(governor, readScope);
          for (HashTable.Chunk chunk : run.chunks()) {
            long[] rows = new long[chunk.rows];
            for (int r = 0; r < chunk.rows; r++) {
              rows[r] = r;
              assertEquals(
                  5L,
                  chunk.region.get(
                      java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, chunk.stateBase + 8L * r),
                  "restored weight");
            }
            copies.appendFromChunk(chunk, rows, chunk.rows);
            copied += chunk.rows;
          }
          run.releaseRestored();
          run.drop();
        }
        assertEquals(ROWS, copied, "each tuple stored once");
        pass.publish(0, copies);
        copies = null;
        pass.finalizeState();
        long checked = 0;
        for (long key = 0; key < ROWS; key++) {
          long hash = fixture.hashOf(key);
          int found = 0;
          for (long entry = pass.first(hash);
              entry != HashTable.NO_ENTRY;
              entry = pass.next(entry)) {
            if (pass.hash(entry) == hash) {
              assertEquals(5L, pass.weight(entry), "copied weight of key " + key);
              found++;
            }
          }
          assertEquals(1, found, "entries of key " + key);
          checked++;
        }
        assertEquals(ROWS, checked);
      } finally {
        RuntimeException failure = Cleanup.close(copies, null);
        failure = Cleanup.close(pass, failure);
        failure = Cleanup.close(partitions, failure);
        if (failure != null) {
          throw failure;
        }
      }
    } finally {
      readScope.close();
      plan.close();
      spill.close();
    }
    assertEquals(0, spill.usedBytes());
  }
}
