package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Relationship direction statistics of the optimizer fixture: row counts, active bound nodes, and
 * maximum degrees equal the native oracle's and a full expansion's, a clean direction reads header
 * pages only, the pass allocates nothing per node, multi-group directions with hidden rows agree
 * with their authored lists, and failure or cancellation leaves no resource, pin, or partial total
 * behind.
 */
class RelDirectionStatisticsTest {

  /** Iterator and lambda shells of one pass; one object per node would exceed it many times. */
  private static final long PASS_BUDGET_BYTES = 128;

  private MemoryScope scope;
  private MemoryGovernor governor;
  private OptimizerFixtures.Opened opened;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("rel-direction-statistics", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    opened = OptimizerFixtures.open(governor, scope, IndexCapabilities.defaults());
  }

  @AfterEach
  void close() {
    opened.close();
    scope.close();
  }

  @SuppressWarnings("unchecked")
  @Test
  void everyDirectionMatchesTheOracleAndAFullExpansion() {
    Map<String, Object> relationships =
        OptimizerFixtures.object(OptimizerFixtures.manifest(), "database", "relationships");
    assertEquals(relationships.keySet(), opened.relTables().keySet());
    ReadSnapshot snapshot = opened.file().acquireReadSnapshot();
    for (Map.Entry<String, RelTable> entry : opened.relTables().entrySet()) {
      RelTable table = entry.getValue();
      Map<String, Object> expected = (Map<String, Object>) relationships.get(entry.getKey());
      for (RelDirection direction : table.storedDirections()) {
        String where = entry.getKey() + " " + direction.lowerName();
        RelDirectionStatistics stats =
            RelDirectionStatistics.compute(table, direction, snapshot, governor, scope);
        Map<String, Object> facts =
            OptimizerFixtures.object(expected, "directions", direction.lowerName());
        assertEquals(OptimizerFixtures.longValue(expected, "edges"), stats.numRows(), where);
        assertEquals(OptimizerFixtures.longValue(facts, "numRows"), stats.numRows(), where);
        assertEquals(
            OptimizerFixtures.longValue(facts, "numActiveBoundNodes"),
            stats.numActiveBoundNodes(),
            where);
        assertEquals(OptimizerFixtures.longValue(facts, "maxDegree"), stats.maxDegree(), where);
        assertEquals(facts.get("boundKeysUnique"), stats.boundKeysUnique(), where);

        long bound =
            rowsOf(direction == RelDirection.FWD ? table.srcTableId() : table.dstTableId());
        long rows = 0;
        long active = 0;
        long max = 0;
        for (long node = 0; node < bound; node++) {
          long degree = table.degree(snapshot, TestReads.GOVERNOR, direction, node);
          rows += degree;
          active += degree > 0 ? 1 : 0;
          max = Math.max(max, degree);
        }
        assertEquals(
            new RelDirectionStatistics(rows, active, max), stats, where + " full expansion");
      }
    }
    assertBalanced(0, opened.file(), "every direction");
  }

  @Test
  void aCleanDirectionReadsHeaderPagesOnly() {
    RelTable knows = opened.relTables().get("knows");
    for (RelDirection direction : knows.storedDirections()) {
      Set<Integer> headerPages = new HashSet<>();
      for (CsrGroup group : knows.directionData(direction).groups()) {
        if (group.isEmpty()) {
          continue;
        }
        assertTrue(!group.visibility().tracksAnyRow());
        long nodes = group.offsetChunk().segments().stream().mapToLong(s -> s.numValues()).sum();
        for (long node = 0; node < nodes; node++) {
          headerPages.add(pageOf(group.offsetChunk(), node));
          headerPages.add(pageOf(group.lengthChunk(), node));
        }
      }
      ScanMetrics metrics = new ScanMetrics();
      TestPageCaches.coldStart(knows.cache());
      RelDirectionStatistics.compute(
          knows, direction, opened.file().acquireReadSnapshot(), governor, scope, metrics);
      assertEquals(headerPages.size(), metrics.pagesRead(), direction.lowerName());
    }
  }

  @Test
  void boundKeysAreUniqueExactlyUpToDegreeOne() {
    assertTrue(new RelDirectionStatistics(0, 0, 0).boundKeysUnique(), "no relationships");
    assertTrue(new RelDirectionStatistics(5, 5, 1).boundKeysUnique(), "degree one");
    assertFalse(new RelDirectionStatistics(6, 5, 2).boundKeysUnique(), "degree two");
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void aPassAllocatesNothingPerNode() {
    RelTable small = opened.relTables().get("isSubclassOf");
    RelTable large = opened.relTables().get("knows");
    ReadSnapshot snapshot = opened.file().acquireReadSnapshot();
    try (RelTableScanState smallState =
            small.scan(snapshot, RelDirection.FWD, List.of(0), governor, scope);
        RelTableScanState largeState =
            large.scan(snapshot, RelDirection.BWD, List.of(0), governor, scope)) {
      long[] totals = new long[3];
      Runnable noCancellation = () -> {};
      long smallBytes =
          AllocationBudget.assertAtMost(
              "isSubclassOf degree pass",
              PASS_BUDGET_BYTES,
              () -> smallState.accumulateDegreeStatistics(totals, noCancellation));
      long largeBytes =
          AllocationBudget.assertAtMost(
              "knows degree pass",
              PASS_BUDGET_BYTES,
              () -> largeState.accumulateDegreeStatistics(totals, noCancellation));
      AllocationBudget.assertRowCountIndependent(
          "degree pass", smallBytes, largeBytes, PASS_BUDGET_BYTES);
    }
  }

  @Test
  void cancellationPublishesNothingAndReleasesEverything() {
    RelTable knows = opened.relTables().get("knows");
    ReadSnapshot snapshot = opened.file().acquireReadSnapshot();
    long baselineBytes = governor.outstandingBytes();
    MemoryScope cancelled = scope.createChild("cancelled", ScopeRole.WORKER);
    cancelled.close();
    CancellationException closed =
        assertThrows(
            CancellationException.class,
            () ->
                RelDirectionStatistics.compute(
                    knows, RelDirection.FWD, snapshot, governor, cancelled),
            "a closed scope cancels before the scan state opens");
    assertEquals("knows fwd: statistics scope closed", closed.getMessage());
    Thread.currentThread().interrupt();
    try {
      CancellationException interrupted =
          assertThrows(
              CancellationException.class,
              () ->
                  RelDirectionStatistics.compute(
                      knows, RelDirection.FWD, snapshot, governor, scope));
      assertEquals("knows fwd: statistics interrupted", interrupted.getMessage());
    } finally {
      Thread.interrupted();
    }
    assertBalanced(baselineBytes, opened.file(), "cancellation");
  }

  @Test
  void aFailedPassLeavesNoPinAndNoPartialTotals() {
    RelTable knows = opened.relTables().get("knows");
    long baselineBytes = governor.outstandingBytes();
    try (RelTableScanState state =
        knows.scan(
            opened.file().acquireReadSnapshot(), RelDirection.FWD, List.of(0), governor, scope)) {
      long[] totals = new long[3];
      assertThrows(
          IllegalStateException.class,
          () ->
              state.accumulateDegreeStatistics(
                  totals,
                  () -> {
                    throw new IllegalStateException("injected failure");
                  }));
      assertEquals(0, state.frames().outstandingPins(), "failure");
      assertEquals(0, knows.cache().status().outstandingPins(), "failure");
      assertArrayEquals(new long[3], totals);
      state.accumulateDegreeStatistics(totals, () -> {});
      assertEquals(0, state.frames().outstandingPins(), "success");
    }
    assertBalanced(baselineBytes, opened.file(), "failure");
  }

  /**
   * Two CSR node groups, the first spanning many header batches, with rows hidden by version
   * records in both groups: the visibility path and the batch windows after the first agree with
   * the visible degrees computed from the authored lists.
   */
  @Test
  @Timeout(120)
  void multiGroupDirectionsMatchTheAuthoredLists(@TempDir Path tempDir) {
    long[] hidden = {1, 2050, 4000};
    for (boolean hideRows : new boolean[] {false, true}) {
      long[][] lists = multiGroupLists();
      SyntheticCsrTable.Builder builder =
          SyntheticCsrTable.relationship("multiGroup", 21, 2, 3)
              .direction(RelDirection.FWD, lists)
              .rows(lists.length, MULTI_GROUP_DESTINATIONS);
      if (hideRows) {
        builder.hideRows(RelDirection.FWD, hidden);
      }
      Path directory = tempDir.resolve(hideRows ? "hidden" : "clean");
      try (SyntheticCsrTable.Built built = build(builder, directory)) {
        RelTable table = built.open().tables().get(0);
        assertEquals(2, table.directionData(RelDirection.FWD).groups().size());
        RelDirectionStatistics stats =
            RelDirectionStatistics.compute(
                table, RelDirection.FWD, built.file().acquireReadSnapshot(), governor, scope);
        assertEquals(
            visibleStatistics(lists, hideRows ? hidden : new long[0]),
            stats,
            hideRows ? "hidden rows" : "clean");
        assertBalanced(0, built.file(), hideRows ? "hidden rows" : "clean");
      }
    }
  }

  /**
   * The visibility path, taken when version records hide rows, allocates no more than the clean
   * path over the same two node groups: only the per-group header column shells, never per node.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void aPassOverHiddenRowsAllocatesNothingPerNode(@TempDir Path tempDir) {
    long clean = multiGroupPassBytes(tempDir.resolve("clean"), new long[0]);
    long hidden = multiGroupPassBytes(tempDir.resolve("hidden"), new long[] {1, 2050, 4000});
    AllocationBudget.assertRowCountIndependent(
        "hidden-row degree pass", clean, hidden, PASS_BUDGET_BYTES);
  }

  private long multiGroupPassBytes(Path directory, long[] hidden) {
    long[][] lists = multiGroupLists();
    SyntheticCsrTable.Builder builder =
        SyntheticCsrTable.relationship("multiGroup", 21, 2, 3)
            .direction(RelDirection.FWD, lists)
            .rows(lists.length, MULTI_GROUP_DESTINATIONS);
    if (hidden.length > 0) {
      builder.hideRows(RelDirection.FWD, hidden);
    }
    try (SyntheticCsrTable.Built built = build(builder, directory)) {
      RelTable table = built.open().tables().get(0);
      long bytes;
      try (RelTableScanState state =
          table.scan(
              built.file().acquireReadSnapshot(), RelDirection.FWD, List.of(0), governor, scope)) {
        long[] totals = new long[3];
        Runnable noCancellation = () -> {};
        bytes =
            AllocationBudget.bytesPerIteration(
                2_000, 200, () -> state.accumulateDegreeStatistics(totals, noCancellation));
        assertEquals(0, state.frames().outstandingPins());
      }
      assertBalanced(0, built.file(), "multi-group allocation");
      return bytes;
    }
  }

  @Test
  @Timeout(120)
  void cancellationIsCheckedPerNodeGroup(@TempDir Path tempDir) {
    long[][] lists = multiGroupLists();
    try (SyntheticCsrTable.Built built =
        build(
            SyntheticCsrTable.relationship("multiGroup", 21, 2, 3)
                .direction(RelDirection.FWD, lists)
                .rows(lists.length, MULTI_GROUP_DESTINATIONS),
            tempDir)) {
      RelTable table = built.open().tables().get(0);
      int[] checks = new int[1];
      try (RelTableScanState state =
          table.scan(
              built.file().acquireReadSnapshot(), RelDirection.FWD, List.of(0), governor, scope)) {
        long[] totals = new long[3];
        CancellationException cancelled =
            assertThrows(
                CancellationException.class,
                () ->
                    state.accumulateDegreeStatistics(
                        totals,
                        () -> {
                          if (++checks[0] == 2) {
                            throw new CancellationException("second group");
                          }
                        }));
        assertEquals("second group", cancelled.getMessage());
        assertEquals(2, checks[0], "one check per node group");
        assertArrayEquals(new long[3], totals, "nothing is published");
        assertEquals(0, state.frames().outstandingPins());
      }
      assertBalanced(0, built.file(), "per-group cancellation");
    }
  }

  private static final int MULTI_GROUP_DESTINATIONS = 1000;

  /**
   * Bound nodes spanning one full node group and part of a second: degree {@code node % 4}, with a
   * degree-40 hub in the second group's second header batch.
   */
  private static long[][] multiGroupLists() {
    long[][] lists = new long[NativeFormat.NODE_GROUP_SIZE + 3000][];
    for (int node = 0; node < lists.length; node++) {
      int degree = node == NativeFormat.NODE_GROUP_SIZE + 2100 ? 40 : node % 4;
      lists[node] = new long[degree];
      for (int k = 0; k < degree; k++) {
        lists[node][k] = (node + k) % MULTI_GROUP_DESTINATIONS;
      }
    }
    return lists;
  }

  /** The statistics of {@code lists} with group-relative data rows {@code hidden} invisible. */
  private static RelDirectionStatistics visibleStatistics(long[][] lists, long[] hidden) {
    long rows = 0;
    long active = 0;
    long max = 0;
    for (int groupBase = 0; groupBase < lists.length; groupBase += NativeFormat.NODE_GROUP_SIZE) {
      long cursor = 0;
      int groupEnd = Math.min(lists.length, groupBase + NativeFormat.NODE_GROUP_SIZE);
      for (int node = groupBase; node < groupEnd; node++) {
        long degree = 0;
        for (int k = 0; k < lists[node].length; k++) {
          boolean visible = true;
          for (long row : hidden) {
            visible &= row != cursor + k;
          }
          degree += visible ? 1 : 0;
        }
        cursor += lists[node].length;
        rows += degree;
        active += degree > 0 ? 1 : 0;
        max = Math.max(max, degree);
      }
    }
    return new RelDirectionStatistics(rows, active, max);
  }

  private static SyntheticCsrTable.Built build(SyntheticCsrTable.Builder builder, Path directory) {
    try {
      Files.createDirectories(directory);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return builder.build(directory);
  }

  /**
   * Governor bytes are back at their baseline, the file holds only its page cache's lease, and no
   * page pins were closed while outstanding: such pins report a leak to their file.
   */
  private void assertBalanced(long baselineBytes, PageFile file, String where) {
    assertEquals(baselineBytes, governor.outstandingBytes(), where);
    assertEquals(TestPageCaches.CACHE_LEASES, file.outstandingLeases(), where);
    assertEquals(List.of(), file.drainLeakReports(), where);
  }

  private long rowsOf(long tableId) {
    for (NodeTable table : opened.nodeTables().values()) {
      if (table.tableId() == tableId) {
        return table.cardinality();
      }
    }
    throw new AssertionError("no node table " + tableId);
  }

  /** The file page holding header value {@code position} of a single-codec segment chain. */
  private static int pageOf(StorageMetadata.ColumnChunk chunk, long position) {
    long start = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      if (position < start + segment.numValues()) {
        Codec codec =
            Codec.open(
                segment.metadata().compression().compressionCode(),
                8,
                false,
                segment.metadata(),
                "test");
        long perPage = codec.numValuesPerPage(NativeFormat.PAGE_SIZE);
        return segment.metadata().pageRange().startPageIdx() + (int) ((position - start) / perPage);
      }
      start += segment.numValues();
    }
    throw new AssertionError("position " + position + " outside the chunk");
  }
}
