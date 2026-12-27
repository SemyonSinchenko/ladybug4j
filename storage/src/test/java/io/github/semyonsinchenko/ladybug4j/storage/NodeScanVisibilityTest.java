package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.VectorVersionMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.VersionInfoMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Committed-visibility tests: every serialized status branch with synthesized in-memory version
 * frames, plus end-to-end deleted-row exclusion through a synthetic table.
 */
class NodeScanVisibilityTest {

  @TempDir Path tempDir;

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("visibility-test", ScopeRole.QUERY);
    governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    scope.close();
  }

  private static VectorVersionMetadata vector(
      int insertion, int deletion, Long sameDeletion, long[] deletedVersions) {
    return new VectorVersionMetadata(
        insertion, deletion, sameDeletion, deletedVersions, "synthetic version");
  }

  @Test
  void untrackedVectorsAreFullyVisible() {
    assertEquals(10, CommittedVisibility.from(null).visiblePositions(0, 10, new int[10]));
    VersionInfoMetadata empty = new VersionInfoMetadata(List.of(), "synthetic");
    CommittedVisibility visibility = CommittedVisibility.from(empty);
    int[] out = new int[10];
    assertEquals(10, visibility.visiblePositions(2048, 10, out));
    for (int i = 0; i < 10; i++) {
      assertEquals(2048 + i, out[i]);
    }
  }

  @Test
  void alwaysInsertedNoDeletedIsVisible() {
    CommittedVisibility visibility =
        CommittedVisibility.from(new VersionInfoMetadata(List.of(vector(2, 0, null, null)), "s"));
    assertEquals(5, visibility.visiblePositions(0, 5, new int[5]));
  }

  @Test
  void noInsertedRowsNeverSurface() {
    CommittedVisibility visibility =
        CommittedVisibility.from(new VersionInfoMetadata(List.of(vector(0, 0, null, null)), "s"));
    assertEquals(0, visibility.visiblePositions(0, 5, new int[5]));
  }

  @Test
  void checkpointedCheckVersionInsertionFailsDeterministically() {
    assertThrows(
        UnsupportedFeatureException.class,
        () ->
            CommittedVisibility.from(
                new VersionInfoMetadata(List.of(vector(1, 0, null, null)), "s")));
  }

  @Test
  void unknownStatusCodesFail() {
    assertThrows(
        FormatException.class,
        () ->
            CommittedVisibility.from(
                new VersionInfoMetadata(List.of(vector(3, 0, null, null)), "s")));
    assertThrows(
        FormatException.class,
        () ->
            CommittedVisibility.from(
                new VersionInfoMetadata(List.of(vector(2, 2, null, null)), "s")));
    assertThrows(
        FormatException.class,
        () ->
            CommittedVisibility.from(
                new VersionInfoMetadata(List.of(vector(2, 1, null, null)), "s")));
  }

  @Test
  void sharedDeletionVersionDeletesEveryRow() {
    CommittedVisibility visibility =
        CommittedVisibility.from(new VersionInfoMetadata(List.of(vector(2, 1, 99L, null)), "s"));
    assertEquals(0, visibility.visiblePositions(0, 10, new int[10]));
  }

  @Test
  void perSlotDeletionArrayDeletesExactlyTheCommittedRows() {
    long[] deletedVersions = new long[VectorVersionMetadata.DELETED_VERSIONS_SLOTS];
    java.util.Arrays.fill(deletedVersions, NativeFormat.INVALID_ID);
    deletedVersions[0] = 5L;
    deletedVersions[2047] = 6L;
    CommittedVisibility visibility =
        CommittedVisibility.from(
            new VersionInfoMetadata(
                List.of(vector(2, 1, NativeFormat.INVALID_ID, deletedVersions)), "s"));
    int[] out = new int[2048];
    assertEquals(2046, visibility.visiblePositions(0, 2048, out));
    assertEquals(1, out[0]);
    assertEquals(2, out[1]);
    assertEquals(2046, out[2045]);
  }

  @Test
  void deletedRowsNeverSurfaceEndToEnd() {
    int rows = 100;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    // Delete rows 3, 10..11, and the tail 98..99: interiors and the tail of the chunked group.
    long[] deletedVersions = new long[2048];
    java.util.Arrays.fill(deletedVersions, NativeFormat.INVALID_ID);
    deletedVersions[3] = 2L;
    deletedVersions[10] = 2L;
    deletedVersions[11] = 2L;
    deletedVersions[98] = 2L;
    deletedVersions[99] = 2L;
    VersionInfoMetadata versions =
        new VersionInfoMetadata(
            List.of(vector(2, 1, NativeFormat.INVALID_ID, deletedVersions)), "synthetic");
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("deleted")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .versionInfo(versions)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0))) {
        DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        chunk.setVector(
            0,
            ValueVector.allocate(
                scan.vectorLayouts().get(0), chunk.capacity(), chunk.state(), governor, scope));
        try {
          assertTrue(scan.next(chunk));
          assertEquals(rows - 5, chunk.rowCount());
          ValueVector vector = chunk.vector(0);
          long expectedValue = 0;
          for (int i = 0; i < chunk.rowCount(); i++) {
            while (expectedValue == 3
                || expectedValue == 10
                || expectedValue == 11
                || expectedValue == 98
                || expectedValue == 99) {
              expectedValue++;
            }
            assertEquals(expectedValue, vector.getLong(i));
            expectedValue++;
          }
          assertFalse(scan.next(chunk));
          assertEquals(5, scan.metrics().rowsDroppedByVisibility());
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  void fullyInvisibleMorselSkipsColumnPages() {
    int rows = 2048;
    long[] values = new long[rows];
    for (int i = 0; i < rows; i++) {
      values[i] = i;
    }
    long[] deletedVersions = new long[2048];
    java.util.Arrays.fill(deletedVersions, 9L); // every row deleted
    VersionInfoMetadata versions =
        new VersionInfoMetadata(
            List.of(vector(2, 1, NativeFormat.INVALID_ID, deletedVersions)), "synthetic");
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("gone")
            .column(
                "v",
                SyntheticScanTable.INT64_TYPE,
                values,
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .versionInfo(versions)
            .build(tempDir);
    try (PageFile file = opened.file();
        opened) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0))) {
        DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        chunk.setVector(
            0,
            ValueVector.allocate(
                scan.vectorLayouts().get(0), chunk.capacity(), chunk.state(), governor, scope));
        try {
          assertFalse(scan.next(chunk));
          assertEquals(0, scan.metrics().pagesRead());
          // The projected column's one segment spans 4 uncompressed pages.
          assertEquals(4, scan.metrics().pagesSkipped(ScanMetrics.SkipReason.VISIBILITY_EMPTY));
          assertEquals(rows, scan.metrics().rowsDroppedByVisibility());
        } finally {
          chunk.close();
        }
      }
    }
  }
}
