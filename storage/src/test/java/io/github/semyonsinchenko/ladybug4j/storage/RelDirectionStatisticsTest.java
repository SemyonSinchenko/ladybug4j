package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Relationship direction statistics of the optimizer fixture: row counts, active bound nodes, and
 * maximum degrees equal the native oracle's and a full expansion's, a clean direction reads header
 * pages only, the pass allocates nothing per node, and cancellation leaves no resource behind.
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
          long degree = table.degree(snapshot, direction, node);
          rows += degree;
          active += degree > 0 ? 1 : 0;
          max = Math.max(max, degree);
        }
        assertEquals(
            new RelDirectionStatistics(rows, active, max), stats, where + " full expansion");
      }
    }
    assertEquals(0, governor.outstandingBytes());
    assertEquals(0, opened.file().outstandingLeases());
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
      RelDirectionStatistics.compute(
          knows, direction, opened.file().acquireReadSnapshot(), governor, scope, metrics);
      assertEquals(headerPages.size(), metrics.pagesRead(), direction.lowerName());
    }
  }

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
    assertThrows(
        IllegalStateException.class,
        () ->
            RelDirectionStatistics.compute(knows, RelDirection.FWD, snapshot, governor, cancelled),
        "a closed scope refuses the scan state");
    Thread.currentThread().interrupt();
    try {
      CancellationException interrupted =
          assertThrows(
              CancellationException.class,
              () ->
                  RelDirectionStatistics.compute(
                      knows, RelDirection.FWD, snapshot, governor, scope));
      assertTrue(interrupted.getMessage().contains("knows"), interrupted.getMessage());
    } finally {
      Thread.interrupted();
    }
    assertEquals(baselineBytes, governor.outstandingBytes());
    assertEquals(0, opened.file().outstandingLeases());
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
        long perPage = codec.numValuesPerPage(SystemConfig.PAGE_SIZE);
        return segment.metadata().pageRange().startPageIdx() + (int) ((position - start) / perPage);
      }
      start += segment.numValues();
    }
    throw new AssertionError("position " + position + " outside the chunk");
  }
}
