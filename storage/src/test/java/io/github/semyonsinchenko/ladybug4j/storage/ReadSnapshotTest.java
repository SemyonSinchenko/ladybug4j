package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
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
                () -> PendingWalArtifacts.requireClean(db));
        PendingWalArtifacts.PendingArtifactException refused =
            assertThrows(
                PendingWalArtifacts.PendingArtifactException.class, () -> PageFile.open(db));
        assertEquals(expected.getMessage(), refused.getMessage(), suffix);
        assertTrue(refused.getMessage().contains("does not replay or recover"), suffix);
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
          assertThrows(
              PendingWalArtifacts.PendingArtifactException.class, file::acquireReadSnapshot);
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
      long degree = table.degree(snapshot, RelDirection.FWD, 0);
      long count = table.count(snapshot, RelDirection.FWD, 0, 1);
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
          DataChunk chunk =
              DataChunk.create(SystemConfig.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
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
          FormatException.class, () -> rels.table().degree(nodeSnapshot, RelDirection.FWD, 0));
      assertThrows(
          FormatException.class, () -> rels.table().count(nodeSnapshot, RelDirection.FWD, 0, 1));
    }
  }
}
