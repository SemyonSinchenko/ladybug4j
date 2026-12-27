package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Zone-map skipping tests: chunk-level and segment-level skips with counted, readable pages. */
class NodeScanZoneMapTest {

  @TempDir Path tempDir;

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("zonemap-test", ScopeRole.QUERY);
    governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    scope.close();
  }

  private DataChunk chunkFor(NodeTableScanState scan) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              scan.vectorLayouts().get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  @Test
  void zoneMapProvenFalseSkipsEveryPageOfTheGroup() {
    // Values 0..99 in one chunked group; a predicate on a value outside [0, 99] proves the morsel
    // irrelevant before any page read.
    int rows = 100;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("zonemap")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      Map<Integer, ColumnPredicateSet> predicates = new HashMap<>();
      predicates.put(
          0,
          ColumnPredicateSet.of(
              List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN, 500))));
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0), predicates, null)) {
        DataChunk chunk = chunkFor(scan);
        try {
          assertFalse(scan.next(chunk));
          assertEquals(0, scan.metrics().pagesRead());
          assertEquals(1, scan.metrics().pagesSkipped(ScanMetrics.SkipReason.ZONE_MAP));
          assertEquals(1, scan.metrics().chunkedGroupsSkipped());
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  void matchingPredicateScansAndReturnsCorrectRows() {
    int rows = 100;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("match")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      Map<Integer, ColumnPredicateSet> predicates = new HashMap<>();
      predicates.put(
          0,
          ColumnPredicateSet.of(
              List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN, 90))));
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0), predicates, null)) {
        DataChunk chunk = chunkFor(scan);
        try {
          // The zone map cannot prove the morsel irrelevant, so the scan emits all visible rows;
          // row-level filtering belongs to later-stage filter operators.
          assertTrue(scan.next(chunk));
          assertEquals(rows, chunk.rowCount());
          assertFalse(scan.next(chunk));
          assertEquals(0, scan.metrics().chunkedGroupsSkipped());
          assertEquals(0, scan.metrics().rowsDroppedByPredicates());
        } finally {
          chunk.close();
        }
      }
    }
  }

  /**
   * A semi mask is intersected before the segment statistics: the statistics checks walk only
   * masked rows, so the mask's drop counter takes the rows it rejects first and the predicate
   * counter only masked rows of irrelevant segments.
   */
  @Test
  void theSemiMaskRunsBeforeSegmentStatistics() {
    int rows = 6000;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("masked-segments")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .segmentsPerChunk(3)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      Map<Integer, ColumnPredicateSet> predicates = new HashMap<>();
      predicates.put(
          0,
          ColumnPredicateSet.of(
              List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN, 4500))));
      SemiMask mask = TestSemiMasks.create(table.cardinality() - 1);
      mask.mask(10);
      mask.mask(2050);
      mask.mask(4100);
      mask.mask(5999);
      mask.enable();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0), predicates, mask)) {
        DataChunk chunk = chunkFor(scan);
        try {
          // Window [0, 2048) keeps offset 10 and [2048, 4096) offset 2050, both in segments the
          // statistics prove irrelevant; window [4096, 6000) keeps 4100 and 5999 in segment 3.
          assertTrue(scan.next(chunk));
          assertEquals(2, chunk.rowCount());
          assertEquals(4100, chunk.vector(0).getLong(0));
          assertEquals(5999, chunk.vector(0).getLong(1));
          assertFalse(scan.next(chunk));
          assertEquals(2047 + 2047 + 1902, scan.metrics().rowsDroppedBySemiMask());
          assertEquals(2, scan.metrics().rowsDroppedByPredicates());
        } finally {
          chunk.close();
        }
      }
      mask.close();
    }
  }

  @Test
  void segmentLevelZoneMapDropsOnlyIrrelevantSegments() {
    // 6000 values in three 2000-value segments; values 4000..5999 live in segment 3 only.
    int rows = 6000;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("segments")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .segmentsPerChunk(3)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      Map<Integer, ColumnPredicateSet> predicates = new HashMap<>();
      predicates.put(
          0,
          ColumnPredicateSet.of(
              List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN, 4500))));
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0), predicates, null)) {
        DataChunk chunk = chunkFor(scan);
        try {
          // Windows [0,2048) and [2048,4096) lie entirely inside the two skipped segments; the
          // first emitted morsel is the kept tail of window 2, then window 3 scans segment 3.
          assertTrue(scan.next(chunk));
          assertEquals(96, chunk.rowCount());
          assertEquals(4000, chunk.vector(0).getLong(0));
          assertTrue(scan.next(chunk));
          assertEquals(1904, chunk.rowCount());
          assertEquals(4096, chunk.vector(0).getLong(0));
          assertFalse(scan.next(chunk));
          // Segments 1 and 2 were proven irrelevant; a window checks only the segments it covers:
          // window 1 both, window 2 segment 2, window 3 neither.
          assertEquals(3, scan.metrics().segmentsSkipped());
          assertTrue(scan.metrics().pagesRead() > 0);
          assertTrue(scan.metrics().pagesRead() <= 3);
          assertEquals(4000, scan.metrics().rowsDroppedByPredicates());
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  void boundsOnCleanFilesNeverDropVisibleRows() {
    // Equality on the exact min and max, plus NOT_EQUALS on a single-value group.
    int rows = 10;
    long[] values = {5, 5, 5, 5, 5, 5, 5, 5, 5, 5};
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("bounds")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.CONSTANT)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      Map<Integer, ColumnPredicateSet> predicates = new HashMap<>();
      predicates.put(
          0, ColumnPredicateSet.of(List.of(ColumnPredicate.compare(ColumnPredicate.EQUALS, 5))));
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0), predicates, null)) {
        DataChunk chunk = chunkFor(scan);
        try {
          assertTrue(scan.next(chunk));
          assertEquals(rows, chunk.rowCount());
          assertFalse(scan.next(chunk));
        } finally {
          chunk.close();
        }
        // The same group under a contradicting equality skips.
        Map<Integer, ColumnPredicateSet> contradicting = new HashMap<>();
        contradicting.put(
            0, ColumnPredicateSet.of(List.of(ColumnPredicate.compare(ColumnPredicate.EQUALS, 6))));
        try (NodeTableScanState skipped = TestReads.scan(table, List.of(0), contradicting, null)) {
          DataChunk skippedChunk = chunkFor(skipped);
          try {
            assertFalse(skipped.next(skippedChunk));
            assertEquals(0, skipped.metrics().pagesRead());
          } finally {
            skippedChunk.close();
          }
        }
      }
    }
  }

  @Test
  void nullPredicatesSkipAndMatch() {
    int rows = 40;
    long[] values = new long[rows];
    boolean[] nulls = new boolean[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
      nulls[i] = i % 4 == 0;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("nullpred")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                nulls,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      // IS NOT NULL keeps the non-null rows; the packed null chunk must be read for the mask.
      Map<Integer, ColumnPredicateSet> keep = new HashMap<>();
      keep.put(0, ColumnPredicateSet.of(List.of(ColumnPredicate.isNotNull())));
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0), keep, null)) {
        DataChunk chunk = chunkFor(scan);
        try {
          // The null zone map cannot skip (the column has nulls), so all rows scan; row-level
          // filtering belongs to later stages.
          assertTrue(scan.next(chunk));
          assertEquals(rows, chunk.rowCount());
          assertFalse(scan.next(chunk));
        } finally {
          chunk.close();
        }
        // IS NULL on a column without a null chunk skips the group entirely.
        SyntheticScanTable.Opened noNulls =
            SyntheticScanTable.named("nonnulls")
                .column(
                    "v",
                    SyntheticScanTable.INT64_TYPE,
                    values,
                    null,
                    SyntheticScanTable.SegmentCodec.BITPACKED)
                .build(tempDir);
        try (PageFile file2 = noNulls.file()) {
          NodeTable table2 = noNulls.table();
          Map<Integer, ColumnPredicateSet> isNull = new HashMap<>();
          isNull.put(0, ColumnPredicateSet.of(List.of(ColumnPredicate.isNull())));
          try (NodeTableScanState scan2 = TestReads.scan(table2, List.of(0), isNull, null)) {
            DataChunk chunk2 = chunkFor(scan2);
            try {
              assertFalse(scan2.next(chunk2));
              assertEquals(0, scan2.metrics().pagesRead());
            } finally {
              chunk2.close();
            }
          }
        }
      }
    }
  }
}
