package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CSR failure discipline: corrupt identifiers and cursors fail before publication, a closed source
 * or scope terminates deterministically, no page lease survives, and the reusable scan state still
 * serves a later valid batch.
 */
class CsrFailureDisciplineTest {

  @Test
  void pendingArtifactsRefuseBeforeAnyRead(@TempDir Path tempDir) throws IOException {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("pending", 299, 2, 2)
            .rows(1, 2)
            .direction(RelDirection.FWD, fwd)
            .nextRelOffset(1)
            .build(tempDir)) {
      String before = CsrFixtures.sha256(built.path());
      for (String suffix : List.of(".wal", ".wal.checkpoint", ".shadow")) {
        Path artifact = Path.of(built.path().toString() + suffix);
        Files.writeString(artifact, "pending");
        try {
          assertThrows(
              PendingWalArtifacts.PendingArtifactException.class,
              () -> PageFile.open(built.path()));
          assertThrows(
              PendingWalArtifacts.PendingArtifactException.class,
              () -> built.file().acquireReadSnapshot());
        } finally {
          Files.deleteIfExists(artifact);
        }
        assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
        assertEquals(before, CsrFixtures.sha256(built.path()));
      }
    }
  }

  @Test
  void artifactAppearingAfterOpenRefusesEveryReadEntry(@TempDir Path tempDir) throws IOException {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("late-artifact", 298, 2, 2)
            .rows(1, 2)
            .direction(RelDirection.FWD, fwd)
            .nextRelOffset(1)
            .build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      Path artifact = Path.of(built.path().toString() + ".wal");
      Files.writeString(artifact, "pending");
      try {
        assertThrows(
            PendingWalArtifacts.PendingArtifactException.class,
            () ->
                table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), null, null));
        assertThrows(
            PendingWalArtifacts.PendingArtifactException.class,
            () -> table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
        assertThrows(
            PendingWalArtifacts.PendingArtifactException.class,
            () ->
                table.count(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0, 1));
      } finally {
        Files.deleteIfExists(artifact);
      }
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void outOfRangeNeighborIdentifierPublishesNoBatch(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {9};
    try (MemoryScope scope = MemoryScope.create("csr-bad-neighbor", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("bad-neighbor", 300, 2, 3)
                .rows(1, 2)
                .direction(RelDirection.FWD, fwd)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = output(governor, scope);
      try (DataChunk bound = bound(governor, scope, table.srcTableId(), 0)) {
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          scan.init(bound.vector(0));
          FormatException failure = assertThrows(FormatException.class, () -> scan.next(out));
          assertTrue(failure.getMessage().contains("neighbor offset 9"));
          assertEquals(0, out.rowCount());
          assertNull(out.state().packedSlices());
        }
      } finally {
        out.close();
      }
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void outOfRangeRelationshipIdentifierPublishesNoBatch(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (MemoryScope scope = MemoryScope.create("csr-bad-rel-id", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("bad-rel-id", 301, 2, 2)
                .rows(1, 2)
                .direction(RelDirection.FWD, fwd)
                .nextRelOffset(0)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = output(governor, scope);
      try (DataChunk bound = bound(governor, scope, table.srcTableId(), 0)) {
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          scan.init(bound.vector(0));
          FormatException failure = assertThrows(FormatException.class, () -> scan.next(out));
          assertTrue(failure.getMessage().contains("relationship ID offset 0"));
          assertEquals(0, out.rowCount());
        }
      } finally {
        out.close();
      }
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void closedSourceTerminatesWithoutAPartialBatch(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1, 2};
    try (MemoryScope scope = MemoryScope.create("csr-closed-source", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("closed-source", 302, 2, 2)
                .rows(1, 2)
                .direction(RelDirection.FWD, fwd)
                .nextRelOffset(2)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = output(governor, scope);
      try (DataChunk bound = bound(governor, scope, table.srcTableId(), 0)) {
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          scan.init(bound.vector(0));
          built.file().close();
          assertThrows(RuntimeException.class, () -> scan.next(out));
          assertEquals(0, out.rowCount());
          assertNull(out.state().packedSlices());
        }
      } finally {
        out.close();
      }
      built.close();
    }
  }

  @Test
  void closedScanScopeTerminatesWithoutAPartialBatch(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1, 2};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("closed-scope", 303, 2, 2)
            .rows(1, 2)
            .direction(RelDirection.FWD, fwd)
            .nextRelOffset(2)
            .build(tempDir)) {
      MemoryScope scanScope = MemoryScope.create("csr-closed-scope", ScopeRole.QUERY);
      MemoryScope outputScope = MemoryScope.create("csr-closed-scope-output", ScopeRole.QUERY);
      try {
        MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
        RelTable table = built.open().tables().get(0);
        DataChunk out = output(governor, outputScope);
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scanScope)) {
          DataChunk bound = bound(governor, scanScope, table.srcTableId(), 0);
          try {
            scan.init(bound.vector(0));
          } finally {
            bound.close();
          }
          // Page misses read straight into the shared cache's frames, so the open scan state holds
          // nothing in its scope that a close would report.
          scanScope.close();
          assertEquals(0, scanScope.registeredLeases());
          IllegalStateException failure =
              assertThrows(IllegalStateException.class, () -> scan.next(out));
          assertTrue(failure.getMessage().contains("scope is closed"));
          assertNull(out.state().packedSlices());
          out.close();
        }
      } finally {
        scanScope.close();
        outputScope.close();
      }
    }
  }

  @Test
  void emptyMaskDegreeAndCountReadNoPages(@TempDir Path tempDir) {
    long[][] fwd = new long[2][];
    fwd[0] = new long[] {1, 2};
    fwd[1] = new long[] {0};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("empty-mask-count", 305, 2, 2)
            .direction(RelDirection.FWD, fwd)
            .nextRelOffset(3)
            .build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      SemiMask mask = TestSemiMasks.create(4);
      mask.enable();
      ReadSnapshot snapshot = TestReads.snapshot(table);
      built.file().close();
      assertEquals(0, table.degree(snapshot, TestReads.GOVERNOR, RelDirection.FWD, 0, mask));
      assertEquals(0, table.count(snapshot, TestReads.GOVERNOR, RelDirection.FWD, 0, 2, mask));
    }
  }

  @Test
  void scanStateCanBeClosedIdempotentlyAndPublishesNothingAfterward(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (MemoryScope scope = MemoryScope.create("csr-close", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("close-state", 306, 2, 2)
                .rows(1, 2)
                .direction(RelDirection.FWD, fwd)
                .nextRelOffset(1)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = output(governor, scope);
      try {
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          scan.close();
          scan.close();
          IllegalStateException failure =
              assertThrows(IllegalStateException.class, () -> scan.next(out));
          assertTrue(failure.getMessage().contains("closed"));
        }
      } finally {
        out.close();
      }
    }
  }

  @Test
  void closedOutputChunkTerminatesWithoutAPartialBatch(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (MemoryScope scope = MemoryScope.create("csr-closed-output", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("closed-output", 307, 2, 2)
                .rows(1, 2)
                .direction(RelDirection.FWD, fwd)
                .nextRelOffset(1)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = output(governor, scope);
      try (DataChunk bound = bound(governor, scope, table.srcTableId(), 0)) {
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          scan.init(bound.vector(0));
          out.close();
          IllegalStateException failure =
              assertThrows(IllegalStateException.class, () -> scan.next(out));
          assertTrue(failure.getMessage().contains("output chunk is closed"));
        }
      } finally {
        out.close();
      }
    }
  }

  @Test
  void reusableScratchServesAValidBatchAfterAFailedHeaderWindow(@TempDir Path tempDir) {
    long[][] fwd = new long[3][];
    fwd[0] = new long[] {1};
    fwd[1] = new long[] {2};
    fwd[2] = new long[] {3};
    try (MemoryScope scope = MemoryScope.create("csr-scratch-reuse", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("scratch-reuse", 304, 2, 4)
                .rows(3, 4)
                .direction(RelDirection.FWD, fwd)
                .offset(RelDirection.FWD, 1, 0)
                .nextRelOffset(3)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = output(governor, scope);
      try (DataChunk bad = bound(governor, scope, table.srcTableId(), 1);
          DataChunk good = bound(governor, scope, table.srcTableId(), 0)) {
        try (RelTableScanState failed =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          failed.init(bad.vector(0));
          assertThrows(FormatException.class, () -> failed.next(out));
          assertEquals(0, out.rowCount());

          try (RelTableScanState reused =
              table.scan(
                  TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
            reused.init(good.vector(0));
            assertEquals(1, reused.next(out));
            assertEquals(1, out.vector(0).getId(0).offset());
            assertEquals(0, out.vector(1).getId(0).offset());
          }
        }
      } finally {
        out.close();
      }
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  private static DataChunk output(MemoryGovernor governor, MemoryScope scope) {
    DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    out.setVector(
        0,
        ValueVector.allocate(
            VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
    out.setVector(
        1,
        ValueVector.allocate(
            VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
    return out;
  }

  private static DataChunk bound(
      MemoryGovernor governor, MemoryScope scope, long tableId, long node) {
    DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    ValueVector ids =
        ValueVector.allocate(
            VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
    bound.setVector(0, ids);
    bound.reset(1);
    ids.setId(0, new InternalId(tableId, node));
    return bound;
  }
}
