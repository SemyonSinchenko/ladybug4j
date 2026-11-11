package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.VectorVersionMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.VersionInfoMetadata;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/** Every CSR operation outside the delivered one-hop read scope fails before side effects. */
class CsrPlaceholdersTest {

  private static final LogicalTypeFrame NESTED_TYPE =
      new LogicalTypeFrame(
          new SerializedLogicalType(
              LogicalTypeId.LIST.nativeCode(),
              PhysicalTypeId.LIST.nativeCode(),
              SerializedLogicalType.CATEGORY_INTERNAL),
          LogicalType.list(LogicalType.INT64));

  @Test
  void everyUnsupportedCsrOperationFailsWithTheStableDiagnostic(@TempDir Path tempDir) {
    assertPlaceholder("recursive/path", CsrPlaceholders::recursivePath);
    assertPlaceholder("relationship writes", CsrPlaceholders::writeRelationship);
    assertPlaceholder("checkpoint merging", CsrPlaceholders::mergeCheckpoint);
    assertPlaceholder("index-backed", CsrPlaceholders::indexBackedScan);
    assertPlaceholder("multi-inner", CsrPlaceholders::multiInnerScan);
    assertPlaceholder("relationship-property predicate", CsrPlaceholders::predicateScan);
    assertPlaceholder("predicate-filtered", CsrPlaceholders::predicateCount);
    assertPlaceholder("transaction-local", CsrPlaceholders::localRows);
    assertPlaceholder("update overlays", CsrPlaceholders::transactionOverlay);
    assertTrue(listIsEmpty(tempDir));
  }

  private static void assertPlaceholder(String operation, Executable executable) {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, executable);
    assertEquals("LBJ-storage-csr-placeholders", failure.diagnosticId());
    assertTrue(
        failure.getMessage().contains(operation), "unexpected diagnostic: " + failure.getMessage());
  }

  @Test
  void partitionedNodeEndpointIsRejectedBeforePages(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("partitioned", 400, 2, 2)
            .rows(1, 2)
            .direction(RelDirection.FWD, fwd)
            .partitionedEndpoint()
            .build(tempDir)) {
      UnsupportedFeatureException failure =
          assertThrows(UnsupportedFeatureException.class, built::open);
      assertEquals("LBJ-storage-table", failure.diagnosticId());
      assertTrue(failure.getMessage().contains("partitioned node endpoint"));
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void partitionChildNodeEndpointIsRejectedBeforePages(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("partition-child", 402, 2, 2)
            .rows(1, 2)
            .direction(RelDirection.FWD, fwd)
            .partitionChildEndpoint()
            .build(tempDir)) {
      UnsupportedFeatureException failure =
          assertThrows(UnsupportedFeatureException.class, built::open);
      assertEquals("LBJ-storage-table", failure.diagnosticId());
      assertTrue(failure.getMessage().contains("partitioned node endpoint"));
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void unknownNodeEndpointIsRejectedBeforePages(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("unknown-endpoint", 403, 2, 3)
            .rows(1, 2)
            .direction(RelDirection.FWD, fwd)
            .unknownEndpoint()
            .build(tempDir)) {
      RuntimeException failure = assertThrows(RuntimeException.class, built::open);
      assertTrue(failure.getMessage().contains("node table"));
      assertTrue(
          failure.getMessage().contains("outside the metadata node section")
              || failure.getMessage().contains("absent"));
      assertTrue(
          failure.getMessage().contains("page ")
              || failure.getMessage().contains("synthetic inner relationship table"));
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void foreignAndNonNativeStorageAreRejectedBeforePages(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    for (SyntheticCsrTable.Builder builder :
        List.of(
            SyntheticCsrTable.relationship("foreign", 404, 2, 2)
                .rows(1, 2)
                .direction(RelDirection.FWD, fwd)
                .scanFunction(),
            SyntheticCsrTable.relationship("non-native", 405, 2, 2)
                .rows(1, 2)
                .direction(RelDirection.FWD, fwd)
                .storageFormat(1))) {
      try (SyntheticCsrTable.Built built = builder.build(tempDir)) {
        UnsupportedFeatureException failure =
            assertThrows(UnsupportedFeatureException.class, built::open);
        assertEquals("LBJ-storage-table", failure.diagnosticId());
        assertTrue(failure.getMessage().contains("foreign/scan-function"));
        assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
      }
    }
  }

  @Test
  void timestampPropertyIsRejectedBeforePages(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("timestamp", 401, 2, 2)
            .rows(1, 2)
            .direction(RelDirection.FWD, fwd)
            .property("ts", SyntheticCsrTable.TIMESTAMP_TYPE)
            .nextRelOffset(1)
            .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () ->
                  table.scan(
                      TestReads.snapshot(table),
                      RelDirection.FWD,
                      List.of(0, 1, 2),
                      governor,
                      null));
      assertEquals("LBJ-storage-rel-table", failure.diagnosticId());
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void nestedRelationshipPropertyIsRejectedBeforePages(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("nested-property", 407, 2, 2)
            .rows(1, 2)
            .direction(RelDirection.FWD, fwd)
            .emptyGroups()
            .property("nested", NESTED_TYPE)
            .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () ->
                  table.scan(
                      TestReads.snapshot(table),
                      RelDirection.FWD,
                      List.of(0, 1, 2),
                      governor,
                      null));
      assertEquals("LBJ-storage-rel-table", failure.diagnosticId());
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void emptyTableStillRejectsUnsupportedTimestampProjection(@TempDir Path tempDir) {
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("empty-timestamp", 406, 2, 2)
            .rows(1, 2)
            .direction(RelDirection.FWD, new long[1][])
            .emptyGroups()
            .property("ts", SyntheticCsrTable.TIMESTAMP_TYPE)
            .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () ->
                  table.scan(
                      TestReads.snapshot(table),
                      RelDirection.FWD,
                      List.of(0, 1, 2),
                      governor,
                      null));
      assertEquals("LBJ-storage-rel-table", failure.diagnosticId());
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void checkVersionInsertionIsAPlaceholderBeforePages() {
    VersionInfoMetadata metadata =
        new VersionInfoMetadata(
            List.of(new VectorVersionMetadata(1, 0, null, null, "synthetic check-version")),
            "synthetic insertion status");
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> CommittedVisibility.from(metadata));
    assertEquals("LBJ-storage-committed-visibility", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("CHECK_VERSION"));
  }

  private static boolean listIsEmpty(Path dir) {
    try (var files = Files.list(dir)) {
      return files.toList().isEmpty();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
