package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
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
      assertEquals(0, built.file().outstandingLeases());
    }
  }

  @Test
  void timestampPropertyIsRejectedBeforePages(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (MemoryScope scope = MemoryScope.create("csr-timestamp", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("timestamp", 401, 2, 2)
                .rows(1, 2)
                .direction(RelDirection.FWD, fwd)
                .property("ts", SyntheticCsrTable.TIMESTAMP_TYPE)
                .nextRelOffset(1)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = DataChunk.create(SystemConfig.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunk bound = DataChunk.create(SystemConfig.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        bound.reset(1);
        ids.setId(0, new InternalId(table.srcTableId(), 0));
        for (int slot = 0; slot < 2; slot++) {
          out.setVector(
              slot,
              ValueVector.allocate(
                  VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        }
        out.setVector(
            2,
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, true), out.capacity(), out.state(), governor, scope));
        RelTableScanState scan = table.scan(RelDirection.FWD, List.of(0, 1, 2), governor, scope);
        scan.init(ids);
        UnsupportedFeatureException failure =
            assertThrows(UnsupportedFeatureException.class, () -> scan.next(out));
        assertEquals("LBJ-storage-node-table", failure.diagnosticId());
        assertEquals(0, out.rowCount());
        assertEquals(0, built.file().outstandingLeases());
      } finally {
        bound.close();
        out.close();
      }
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
