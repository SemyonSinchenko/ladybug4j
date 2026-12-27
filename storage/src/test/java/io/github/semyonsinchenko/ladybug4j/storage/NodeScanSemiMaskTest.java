package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.VersionInfoMetadata;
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

/** Semi-mask intersection tests: the cheap range pre-check and the post-intersection. */
class NodeScanSemiMaskTest {

  @TempDir Path tempDir;

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("semimask-test", ScopeRole.QUERY);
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
  void onlyMaskedRowsAreEmitted() {
    int rows = 5000;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("masked")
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
      SemiMask mask = TestSemiMasks.create(table.cardinality() - 1);
      mask.mask(0);
      mask.mask(17);
      mask.mask(2048);
      mask.mask(4999);
      mask.enable();
      try (NodeTableScanState scan =
          TestReads.scan(
              table, List.of(0, NodeTable.INTERNAL_ID_COLUMN_ID), new HashMap<>(), mask)) {
        DataChunk chunk = chunkFor(scan);
        long seen = 0;
        try {
          long[] expectedOffsets = {0, 17, 2048, 4999};
          int emitted = 0;
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              assertEquals(expectedOffsets[emitted++], chunk.vector(1).getId(i).offset());
              assertEquals(expectedOffsets[emitted - 1], chunk.vector(0).getLong(i));
              seen++;
            }
          }
          assertEquals(expectedOffsets.length, emitted);
        } finally {
          chunk.close();
        }
        assertEquals(4, seen);
        assertEquals(4, mask.getNumMaskedNodes());
      }
    }
  }

  /**
   * A sparse mask's empty windows are jumped over to the next masked offset: every masked row is
   * still emitted exactly once, in order, for masks of a few offsets anywhere in the table, at
   * window edges, and at the table's last row.
   */
  @Test
  void sparseMasksEmitEveryMaskedRowOnceInOrder() {
    int rows = 9000;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("sparse")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .build(tempDir);
    java.util.Random random = new java.util.Random(20_261_218L);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      for (int round = 0; round < 12; round++) {
        SemiMask mask = TestSemiMasks.create(table.cardinality() - 1);
        java.util.TreeSet<Long> expected = new java.util.TreeSet<>();
        long[] edges = {0, 2047, 2048, 4095, 4096, 8191, 8192, rows - 1};
        expected.add(edges[round % edges.length]);
        for (int i = 0; i < round % 4; i++) {
          expected.add((long) random.nextInt(rows));
        }
        for (long offset : expected) {
          mask.mask(offset);
        }
        mask.enable();
        try (NodeTableScanState scan =
            TestReads.scan(
                table, List.of(0, NodeTable.INTERNAL_ID_COLUMN_ID), new HashMap<>(), mask)) {
          DataChunk chunk = chunkFor(scan);
          try {
            List<Long> emitted = new java.util.ArrayList<>();
            while (scan.next(chunk)) {
              for (int i = 0; i < chunk.rowCount(); i++) {
                emitted.add(chunk.vector(1).getId(i).offset());
                assertEquals(chunk.vector(1).getId(i).offset(), chunk.vector(0).getLong(i));
              }
            }
            assertEquals(List.copyOf(expected), emitted, "round " + round);
          } finally {
            chunk.close();
          }
        }
      }
    }
  }

  @Test
  void emptyMaskRangeSkipsPagesWithCountedSkips() {
    int rows = 5000;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("emptymask")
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
      SemiMask mask = TestSemiMasks.create(table.cardinality() - 1);
      // No offset masked: every morsel range is empty and every page must be skipped.
      mask.enable();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0), new HashMap<>(), mask)) {
        DataChunk chunk = chunkFor(scan);
        try {
          assertFalse(scan.next(chunk));
          assertEquals(0, scan.metrics().pagesRead());
          assertTrue(scan.metrics().pagesSkipped(ScanMetrics.SkipReason.SEMI_MASK_EMPTY) >= 1);
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  void disabledMaskChangesNothing() {
    int rows = 10;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("nomask")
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
      SemiMask mask = TestSemiMasks.create(table.cardinality() - 1);
      mask.mask(3);
      // Not enabled: the scan must ignore it.
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0), new HashMap<>(), mask)) {
        DataChunk chunk = chunkFor(scan);
        try {
          assertTrue(scan.next(chunk));
          assertEquals(rows, chunk.rowCount());
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  void visibilityPredicateAndMaskCompose() {
    // Rows 0..99; rows 5, 25, 55 deleted; predicate v > 10; mask {12, 25, 90}.
    int rows = 100;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    long[] deletedVersions = new long[2048];
    java.util.Arrays.fill(deletedVersions, NativeFormat.INVALID_ID);
    deletedVersions[5] = 2L;
    deletedVersions[25] = 2L;
    deletedVersions[55] = 2L;
    VersionInfoMetadata versions =
        new VersionInfoMetadata(
            List.of(
                new StorageMetadata.VectorVersionMetadata(
                    2, 1, NativeFormat.INVALID_ID, deletedVersions, "s")),
            "synthetic");
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("compose")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.BITPACKED)
            .versionInfo(versions)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      SemiMask mask = TestSemiMasks.create(table.cardinality() - 1);
      mask.mask(12);
      mask.mask(25); // deleted: must not surface despite the mask
      mask.mask(90);
      mask.enable();
      Map<Integer, ColumnPredicateSet> predicates = new HashMap<>();
      predicates.put(
          0,
          ColumnPredicateSet.of(
              List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN, 10))));
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0), predicates, mask)) {
        DataChunk chunk = chunkFor(scan);
        try {
          assertTrue(scan.next(chunk));
          assertEquals(2, chunk.rowCount());
          assertEquals(12, chunk.vector(0).getLong(0));
          assertEquals(90, chunk.vector(0).getLong(1));
          assertFalse(scan.next(chunk));
        } finally {
          chunk.close();
        }
      }
    }
  }
}
