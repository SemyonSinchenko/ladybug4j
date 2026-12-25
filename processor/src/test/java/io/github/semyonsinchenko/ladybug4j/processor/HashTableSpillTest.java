package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.ExecutionRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.spill.MemoryPlanner;
import io.github.semyonsinchenko.ladybug4j.common.spill.QueryMemoryPlan;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillException;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillManager;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillOptions;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableRun;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTableRun;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Hash-table "Worker partitions seal, spill and restore": a worker's sealed runs are written from
 * their own buffers, return their bytes when written, and restore to equal hashes, keys, payloads
 * and states; a corrupted run file fails its read-back with a spill error and leaves nothing
 * leased.
 */
class HashTableSpillTest {

  private static final int ROWS = 20_000;

  @TempDir Path temp;

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
  private SpillManager spill;
  private QueryMemoryPlan plan;
  private HashTableFixture fixture;
  private final MemoryScope readScope = MemoryScope.create("read", ScopeRole.QUERY);

  @BeforeEach
  void open() {
    spill = SpillManager.open(new SpillOptions(temp, 0));
    MemoryManager manager = new MemoryManager(1L << 32, 1L << 32, Duration.ofSeconds(5));
    plan =
        new MemoryPlanner(manager, spill, MemoryPlanner.Settings.defaults()).openQuery(governor, 7);
    fixture =
        HashTableFixture.aggregate(
            governor,
            HashTableTest.options(2, 10, false),
            List.of(PhysicalTypeId.INT64, PhysicalTypeId.STRING, PhysicalTypeId.INTERNAL_ID),
            16);
    fixture.table.enableSpill(new int[] {8, 8});
  }

  @AfterEach
  void close() {
    fixture.close();
    readScope.close();
    plan.close();
    spill.close();
    assertEquals(0, spill.usedBytes());
  }

  private static Object[][] rows() {
    Object[][] rows = new Object[ROWS][];
    for (int i = 0; i < ROWS; i++) {
      rows[i] =
          new Object[] {
            i % 97 == 0 ? null : (long) i,
            i % 89 == 0 ? null : "value-" + i + "-" + "z".repeat(i % 31),
            i % 83 == 0 ? null : new long[] {i % 3, i}
          };
    }
    return rows;
  }

  /** Every stored value of {@code chunk}: hash, both state columns, keys and payload. */
  private static List<String> render(HashTable.Chunk chunk) {
    List<String> out = new ArrayList<>();
    for (int r = 0; r < chunk.rows; r++) {
      StringBuilder row = new StringBuilder();
      row.append(chunk.hashes.getAtIndex(java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, r));
      row.append('|')
          .append(
              chunk.region.get(
                  java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, chunk.stateBase + 8L * r));
      row.append('|')
          .append(
              chunk.region.get(
                  java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED,
                  chunk.stateBase + 8L * chunk.capacity + 8L * r));
      RowBuffer keys = chunk.keys;
      row.append('|').append(keys.isNull(r, 0) ? "null" : keys.getFixed(r, 0));
      row.append('|').append(keys.isNull(r, 1) ? "null" : new String(keys.bytesAt(r, 1)));
      row.append('|')
          .append(keys.isNull(r, 2) ? "null" : keys.tableIdAt(r, 2) + ":" + keys.offsetAt(r, 2));
      row.append('|').append(chunk.payloads.isNull(r, 0) ? "null" : chunk.payloads.getFixed(r, 0));
      out.add(row.toString());
    }
    return out;
  }

  /** Sealed runs of one worker's partitions, their state columns written with known values. */
  private List<HashTableRun> sealedRuns(HashTable.WorkerPartitions partitions) {
    HashTableRun.Home home =
        new HashTableRun.Home(new OperatorSpill(plan, 1, "t", governor.metrics()), "t1");
    List<HashTableRun> runs = partitions.seal(home, 0);
    for (HashTableRun run : runs) {
      for (HashTable.Chunk chunk : run.chunks()) {
        for (int r = 0; r < chunk.rows; r++) {
          chunk.region.set(
              java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, chunk.stateBase + 8L * r, 3L * r);
          chunk.region.set(
              java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED,
              chunk.stateBase + 8L * chunk.capacity + 8L * r,
              -r);
        }
      }
    }
    return runs;
  }

  private static void assertTermsEqualTheWalk(HashTable.WorkerPartitions partitions, int batch) {
    assertEquals(partitions.openBytesByWalk(), partitions.openBytes(), "open bytes");
    assertEquals(
        partitions.growthBytesByWalk(batch), partitions.growthBytes(batch), "growth bytes");
  }

  /**
   * Spill "Grant checks read maintained byte sums" for hash tables: the cached open and growth
   * terms equal a walk over every partition after appends, inserts, reads between two boundaries,
   * boundary checks and partial seals.
   */
  @Test
  void cachedGrantTermsEqualAWalkThroughAppendsReadsAndSeals() {
    int batch = TestPlans.capacity();
    HashTable.WorkerPartitions partitions =
        fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
    HashTableRun.Home home =
        new HashTableRun.Home(new OperatorSpill(plan, 1, "t", governor.metrics()), "t1");
    List<HashTableRun> runs = new ArrayList<>();
    try {
      partitions.openDirectory(1 << 14);
      Object[][] rows = rows();
      for (int start = 0; start < rows.length; start += 1_500) {
        Object[][] slice =
            java.util.Arrays.copyOfRange(rows, start, Math.min(rows.length, start + 1_500));
        partitions.settleTerms(batch);
        assertTermsEqualTheWalk(partitions, batch);
        if ((start / 1_500) % 3 == 1) {
          fixture.findOrAppend(partitions, slice, start);
        } else {
          fixture.appendTo(partitions, slice, start);
        }
        // A read between two boundaries measures the touched partitions and keeps their marks.
        assertTermsEqualTheWalk(partitions, batch);
        if ((start / 1_500) % 4 == 3) {
          runs.addAll(partitions.seal(home, partitions.openBytes() / 2));
          assertTermsEqualTheWalk(partitions, batch);
        }
      }
      partitions.settleTerms(batch);
      assertTermsEqualTheWalk(partitions, batch);
      assertTermsEqualTheWalk(partitions, 1);
      assertFalse(runs.isEmpty(), "the partial seals made runs");
    } finally {
      for (HashTableRun run : runs) {
        run.drop();
      }
      partitions.close();
    }
  }

  /**
   * Pipeline-runtime "Steady-state batches with a consumer" for hash tables: a boundary check that
   * measures one touched partition and the reads after it allocate nothing.
   */
  @Test
  @org.junit.jupiter.api.Tag(
      io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget.TAG)
  void aBoundaryCheckOfTouchedPartitionsAllocatesNothing() {
    int batch = TestPlans.capacity();
    HashTable.WorkerPartitions partitions = fixture.append(0, rows(), 0);
    try {
      int[] next = {0};
      long bytes =
          io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget.bytesPerIteration(
              20_000,
              2_000,
              () -> {
                partitions.markStale(next[0]++ & 3);
                partitions.settleTerms(batch);
                partitions.openBytes();
                partitions.growthBytes(batch);
              });
      assertEquals(0, bytes, "heap bytes per boundary check");
    } finally {
      partitions.close();
    }
  }

  @Test
  void sealedRunsSpillReturnTheirBytesAndRestoreEqual() {
    HashTable.WorkerPartitions partitions = fixture.append(0, rows(), 0);
    try {
      List<HashTableRun> runs = sealedRuns(partitions);
      assertTrue(runs.size() > 1, "one run per non-empty partition");
      List<List<String>> before = new ArrayList<>();
      for (HashTableRun run : runs) {
        List<String> rendered = new ArrayList<>();
        for (HashTable.Chunk chunk : run.chunks()) {
          rendered.addAll(render(chunk));
        }
        before.add(rendered);
      }
      long resident = governor.outstandingBytes();
      long runBytes = 0;
      for (HashTableRun run : runs) {
        runBytes += run.bytes();
        assertEquals(run.bytes(), run.trySpill());
      }
      assertEquals(resident - runBytes, governor.outstandingBytes(), "spilling returned the bytes");
      for (int i = 0; i < runs.size(); i++) {
        HashTableRun run = runs.get(i);
        assertEquals(SpillableRun.Pin.SPILLED, run.pin());
        run.restore(governor, readScope);
        List<String> rendered = new ArrayList<>();
        for (HashTable.Chunk chunk : run.chunks()) {
          rendered.addAll(render(chunk));
        }
        assertEquals(before.get(i), rendered, "run " + i + " restored");
        run.releaseRestored();
        run.drop();
      }
      assertEquals(resident - runBytes, governor.outstandingBytes(), "restores released");
    } finally {
      partitions.close();
    }
  }

  /**
   * In the execution-region mode each partition's state since the last seal is one spill unit: a
   * spilled run returns at least its bytes, the string buffers its store replaced included, before
   * the execution ends, with one arena close per run instead of one per buffer.
   */
  @Test
  void spilledRunsReturnTheirSpillUnitsBeforeTheExecutionEnds() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor regionGovernor =
        new MemoryGovernor(1L << 32, metrics, ExecutionRegion.Settings.defaults(1L << 32));
    MemoryManager manager = new MemoryManager(1L << 32, 1L << 32, Duration.ofSeconds(5));
    QueryMemoryPlan regionPlan =
        new MemoryPlanner(manager, spill, MemoryPlanner.Settings.defaults())
            .openQuery(regionGovernor, 8);
    HashTableFixture regionFixture =
        HashTableFixture.aggregate(
            regionGovernor,
            HashTableTest.options(2, 10, false),
            List.of(PhysicalTypeId.INT64, PhysicalTypeId.STRING, PhysicalTypeId.INTERNAL_ID),
            16);
    try {
      regionFixture.table.enableSpill(new int[] {8, 8});
      HashTable.WorkerPartitions partitions = regionFixture.append(0, rows(), 0);
      try {
        HashTableRun.Home home =
            new HashTableRun.Home(new OperatorSpill(regionPlan, 1, "t", metrics), "t1");
        List<HashTableRun> runs = partitions.seal(home, 0);
        assertTrue(runs.size() > 1, "one run per non-empty partition");
        long arenasBefore = metrics.snapshot().arenasClosed();
        long resident = regionGovernor.outstandingBytes();
        long runBytes = 0;
        for (HashTableRun run : runs) {
          runBytes += run.bytes();
          assertEquals(run.bytes(), run.trySpill());
        }
        assertTrue(
            regionGovernor.outstandingBytes() <= resident - runBytes,
            "spilling returned at least the runs' bytes before the execution ended");
        assertEquals(
            runs.size(),
            metrics.snapshot().arenasClosed() - arenasBefore,
            "one arena close per spilled run");
        for (HashTableRun run : runs) {
          run.drop();
        }
      } finally {
        partitions.close();
      }
    } finally {
      regionFixture.close();
      regionPlan.close();
    }
  }

  @Test
  void aCorruptedRunFileFailsItsReadBackAndLeasesNothing() throws IOException {
    HashTable.WorkerPartitions partitions = fixture.append(0, rows(), 0);
    try {
      HashTableRun run = sealedRuns(partitions).getFirst();
      run.trySpill();
      long spilled = governor.outstandingBytes();
      try (RandomAccessFile file = new RandomAccessFile(run.file().path().toFile(), "rw")) {
        long at = file.length() - 64;
        file.seek(at);
        int value = file.read();
        file.seek(at);
        file.write(value ^ 0x5a);
      }
      assertEquals(SpillableRun.Pin.SPILLED, run.pin());
      SpillException failure =
          assertThrows(SpillException.class, () -> run.restore(governor, readScope));
      assertTrue(failure.getMessage().contains(run.file().path().toString()), failure.toString());
      assertEquals(spilled, governor.outstandingBytes(), "a failed restore leases nothing");
      for (HashTable.Chunk chunk : run.chunks()) {
        assertFalse(chunk.resident);
      }
      run.drop();
      assertTrue(run.file().isDeleted());
    } finally {
      partitions.close();
    }
  }

  @Test
  void aStateColumnLayoutMustCoverTheStateBytes() {
    HashTableFixture other =
        HashTableFixture.aggregate(
            governor, HashTableTest.options(0, 10, false), List.of(PhysicalTypeId.INT64), 16);
    try (other) {
      assertThrows(IllegalArgumentException.class, () -> other.table.enableSpill(new int[] {8}));
    }
  }
}
