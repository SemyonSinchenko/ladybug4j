package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReadSnapshotTest {

  private static final List<String> SUFFIXES = List.of(".wal", ".wal.checkpoint", ".shadow");

  @Test
  void pageFileOpenRefusesEveryArtifactClassWithTheGuardDiagnostic(@TempDir Path tempDir)
      throws Exception {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    String before = CsrFixtures.sha256(db);
    for (String suffix : SUFFIXES) {
      Path artifact = Path.of(db + suffix);
      Files.writeString(artifact, "pending");
      try {
        PendingWalArtifacts.PendingArtifactException expected =
            assertThrows(
                PendingWalArtifacts.PendingArtifactException.class,
                () -> PendingWalArtifacts.requireClean(LocalFiles.INSTANCE, db.toString()));
        PendingWalArtifacts.PendingArtifactException refused =
            assertThrows(
                PendingWalArtifacts.PendingArtifactException.class, () -> PageFile.open(db));
        assertEquals(expected.getMessage(), refused.getMessage(), suffix);
        assertTrue(refused.getMessage().contains("(" + artifact + ")"), suffix);
        assertTrue(refused.getMessage().contains("CHECKPOINT"), suffix);
        assertEquals("pending", Files.readString(artifact), suffix);
      } finally {
        Files.delete(artifact);
      }
      assertEquals(before, CsrFixtures.sha256(db), suffix);
    }
  }

  @Test
  void artifactCreatedAfterOpenBlocksTheNextSnapshotOnly(@TempDir Path tempDir) throws Exception {
    Path db = Fixtures.copy("databases/fixture-db", tempDir);
    String before = CsrFixtures.sha256(db);
    try (PageFile file = PageFile.open(db)) {
      ReadSnapshot first = file.acquireReadSnapshot();
      assertEquals(1, first.sequence());
      for (String suffix : SUFFIXES) {
        Path artifact = Path.of(db + suffix);
        Files.writeString(artifact, "pending");
        try {
          PendingWalArtifacts.PendingArtifactException refused =
              assertThrows(
                  PendingWalArtifacts.PendingArtifactException.class, file::acquireReadSnapshot);
          PendingWalArtifacts.PendingArtifactException atOpen =
              assertThrows(
                  PendingWalArtifacts.PendingArtifactException.class, () -> PageFile.open(db));
          assertEquals(atOpen.getMessage(), refused.getMessage(), suffix);
          assertEquals("pending", Files.readString(artifact), suffix);
        } finally {
          Files.delete(artifact);
        }
      }
      assertEquals(2, file.acquireReadSnapshot().sequence());
      assertEquals(2, file.snapshotChecks());
      assertEquals(0, file.outstandingLeases());
    }
    assertEquals(before, CsrFixtures.sha256(db));
  }

  @Test
  void relationshipReadsInOneSnapshotCheckOnce() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows");
        MemoryScope scope = MemoryScope.create("snapshot-checks", ScopeRole.QUERY)) {
      RelTable table = opened.table();
      MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
      long checksBefore = opened.file().snapshotChecks();
      ReadSnapshot snapshot = opened.file().acquireReadSnapshot();
      long degree = table.degree(snapshot, TestReads.GOVERNOR, RelDirection.FWD, 0);
      long count = table.count(snapshot, TestReads.GOVERNOR, RelDirection.FWD, 0, 1);
      assertEquals(degree, count);
      try (RelTableScanState scan =
          table.scan(snapshot, RelDirection.FWD, List.of(0), governor, scope)) {
        assertEquals("knows", scan.tableName());
      }
      assertEquals(checksBefore + 1, opened.file().snapshotChecks());
    }
  }

  @Test
  void nodeScanInOneSnapshotChecksOnce() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person");
        MemoryScope scope = MemoryScope.create("snapshot-node-checks", ScopeRole.QUERY)) {
      NodeTable table = opened.table();
      MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
      long checksBefore = opened.file().snapshotChecks();
      ReadSnapshot snapshot = opened.file().acquireReadSnapshot();
      try (NodeTableScanState scan =
              table.scan(snapshot, List.of(NodeTable.INTERNAL_ID_COLUMN_ID, 0), governor, scope);
          DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
          chunk.setVector(
              slot,
              ValueVector.allocate(
                  scan.vectorLayouts().get(slot),
                  chunk.capacity(),
                  chunk.state(),
                  governor,
                  scope));
        }
        long rows = 0;
        while (scan.next(chunk)) {
          rows += chunk.rowCount();
        }
        assertEquals(table.cardinality(), rows);
      }
      assertEquals(checksBefore + 1, opened.file().snapshotChecks());
    }
  }

  @Test
  void snapshotOfAnotherFileIsRejected() {
    try (NodeScanFixtures.Opened nodes = NodeScanFixtures.open("scan-db", "person");
        CsrFixtures.Opened rels = CsrFixtures.open("csr-scan-db", "knows")) {
      ReadSnapshot foreign = rels.file().acquireReadSnapshot();
      FormatException nodeFailure =
          assertThrows(
              FormatException.class,
              () -> nodes.table().scan(foreign, List.of(0), TestReads.GOVERNOR, TestReads.SCOPE));
      assertTrue(nodeFailure.getMessage().contains("read snapshot belongs to"));
      ReadSnapshot nodeSnapshot = nodes.file().acquireReadSnapshot();
      assertThrows(
          FormatException.class,
          () -> rels.table().degree(nodeSnapshot, TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertThrows(
          FormatException.class,
          () -> rels.table().count(nodeSnapshot, TestReads.GOVERNOR, RelDirection.FWD, 0, 1));
    }
  }

  /**
   * A pending artifact created after acquisition must not interrupt reads of that snapshot: no
   * table open, scan batch, expansion, degree, or count re-checks the file system. The next
   * acquisition then refuses. A per-call check anywhere on these paths fails this test.
   */
  @Test
  void artifactAppearingInsideASnapshotIsSeenOnlyByTheNextAcquisition(@TempDir Path tempDir)
      throws Exception {
    Path nodeDb =
        Fixtures.copy("node-scan/scan-db/scan-db", Files.createDirectory(tempDir.resolve("n")));
    Path relDb =
        Fixtures.copy(
            "csr-scan/csr-scan-db/csr-scan-db", Files.createDirectory(tempDir.resolve("r")));
    MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("snapshot-artifact", ScopeRole.QUERY);
        NodeScanFixtures.Opened nodes = NodeScanFixtures.openPath(nodeDb, "person");
        CsrFixtures.Opened rels = CsrFixtures.openPath(relDb, "knows", "csr-scan-db/csr-scan-db")) {
      ReadSnapshot nodeSnapshot = nodes.file().acquireReadSnapshot();
      ReadSnapshot relSnapshot = rels.file().acquireReadSnapshot();
      Path nodeWal = Path.of(nodeDb + ".wal");
      Path relWal = Path.of(relDb + ".wal");
      Files.writeString(nodeWal, "pending");
      Files.writeString(relWal, "pending");

      assertEquals(nodes.table().cardinality(), scanAllRows(nodes.table(), nodeSnapshot, scope));

      RelTable knows = rels.table();
      long children = 0;
      try (RelTableScanState scan =
              knows.scan(relSnapshot, RelDirection.FWD, List.of(0, 1), governor, scope);
          DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        bound.reset(1);
        ids.setId(0, new InternalId(knows.srcTableId(), 11));
        for (int slot = 0; slot < 2; slot++) {
          out.setVector(
              slot,
              ValueVector.allocate(
                  VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        }
        scan.init(ids);
        for (int produced = scan.next(out); produced >= 0; produced = scan.next(out)) {
          children += produced;
        }
        assertEquals(scan.degree(11), children);
        assertEquals(scan.count(11, 12), children);
      }
      assertEquals(knows.degree(relSnapshot, TestReads.GOVERNOR, RelDirection.FWD, 11), children);
      // Node 11 holds 2,049 children, so the expansion spans two batches.
      assertEquals(2049, children);

      assertThrows(
          PendingWalArtifacts.PendingArtifactException.class, nodes.file()::acquireReadSnapshot);
      assertThrows(
          PendingWalArtifacts.PendingArtifactException.class, rels.file()::acquireReadSnapshot);
      assertEquals("pending", Files.readString(nodeWal));
      assertEquals("pending", Files.readString(relWal));
      Files.delete(nodeWal);
      Files.delete(relWal);
    }
  }

  private static long scanAllRows(NodeTable table, ReadSnapshot snapshot, MemoryScope scope) {
    MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
    try (NodeTableScanState scan =
            table.scan(snapshot, List.of(NodeTable.INTERNAL_ID_COLUMN_ID, 0), governor, scope);
        DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
        chunk.setVector(
            slot,
            ValueVector.allocate(
                scan.vectorLayouts().get(slot), chunk.capacity(), chunk.state(), governor, scope));
      }
      long rows = 0;
      while (scan.next(chunk)) {
        rows += chunk.rowCount();
      }
      return rows;
    }
  }
}
