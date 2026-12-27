package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Structural contracts of the storage read paths: the pending-artifact check lives only at the open
 * and snapshot boundary, the per-value decode classes take no lock and touch no file system,
 * published output buffers never alias page frames, and the internal-ID column reads no page.
 */
class StorageReadPathContractTest {

  private static final Path SOURCES =
      Path.of("src/main/java/io/github/semyonsinchenko/ladybug4j/storage");

  /** Classes on the per-value page decode path. */
  private static final List<String> DECODE_CLASSES =
      List.of(
          "Codec.java",
          "Codecs.java",
          "Column.java",
          "CsrGroup.java",
          "DecodeScratch.java",
          "PagePins.java",
          "ChunkedNodeGroup.java",
          "NodeGroup.java",
          "NodeGroupScanState.java",
          "NodeTableScanState.java",
          "RelTableScanState.java",
          "model/ScanMetrics.java",
          "SemiMask.java");

  @Test
  void pendingArtifactChecksRunOnlyAtTheOpenAndSnapshotBoundary() throws IOException {
    List<String> callers = new ArrayList<>();
    try (Stream<Path> files = Files.walk(SOURCES)) {
      for (Path path : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        String name = path.getFileName().toString();
        if (!name.equals("PendingWalArtifacts.java") && code(path).contains("requireClean(")) {
          callers.add(name);
        }
      }
    }
    assertEquals(List.of("PageFile.java"), callers);
  }

  @Test
  void decodeClassesTakeNoLockAndTouchNoFileSystem() {
    List<String> offenders = new ArrayList<>();
    for (String name : DECODE_CLASSES) {
      String code = code(SOURCES.resolve(name));
      for (String forbidden :
          List.of("synchronized", "volatile", "java.nio.file", "Files.", "java.util.concurrent")) {
        if (code.contains(forbidden)) {
          offenders.add(name + ": " + forbidden);
        }
      }
    }
    assertEquals(List.of(), offenders);
  }

  @Test
  void nodeScanOutputsNeverAliasPageFrames() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person");
        MemoryScope scope = MemoryScope.create("node-alias", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
      List<Integer> projection = List.of(NodeTable.INTERNAL_ID_COLUMN_ID, 0, 1, 2, 3, 4, 5, 6);
      try (NodeTableScanState scan =
              opened
                  .table()
                  .scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
          DataChunk chunk = chunk(scan.vectorLayouts(), governor, scope)) {
        int batches = 0;
        while (scan.next(chunk)) {
          assertNoAlias(chunk, opened.cache());
          batches++;
        }
        assertTrue(batches > 1);
      }
    }
  }

  @Test
  void csrExpansionOutputsNeverAliasPageFrames() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows");
        MemoryScope scope = MemoryScope.create("csr-alias", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
      RelTable table = opened.table();
      List<VectorLayout> layouts = List.of(VectorLayout.internalId(), VectorLayout.internalId());
      try (RelTableScanState scan =
              table.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  List.of(0, 1),
                  governor,
                  scope);
          DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunk out = chunk(layouts, governor, scope)) {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        bound.reset(3);
        long[] nodes = {8, 10, 11};
        for (int i = 0; i < nodes.length; i++) {
          ids.setId(i, new InternalId(table.srcTableId(), nodes[i]));
        }
        scan.init(ids);
        long children = 0;
        for (int produced = scan.next(out); produced >= 0; produced = scan.next(out)) {
          assertNoAlias(out, opened.cache());
          children += produced;
        }
        assertEquals(2047 + 2048 + 2049, children);
      }
    }
  }

  @Test
  void internalIdOnlyProjectionReadsNoPage() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person");
        MemoryScope scope = MemoryScope.create("id-only", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
      NodeTable table = opened.table();
      try (NodeTableScanState scan =
              table.scan(
                  opened.file().acquireReadSnapshot(),
                  List.of(NodeTable.INTERNAL_ID_COLUMN_ID),
                  governor,
                  scope);
          DataChunk chunk = chunk(scan.vectorLayouts(), governor, scope)) {
        long rows = 0;
        while (scan.next(chunk)) {
          VectorView ids = chunk.vector(0).view();
          for (int i = 0; i < ids.count(); i++) {
            assertEquals(table.tableId(), ids.tableIdAt(i));
            assertEquals(rows + i, ids.offsetAt(i));
          }
          rows += chunk.rowCount();
        }
        assertEquals(table.cardinality(), rows);
        assertEquals(0, scan.metrics().pagesRead());
        assertEquals(0, scan.metrics().pagePins());
        assertEquals(0, scan.metrics().valuesDecoded());
      }
    }
  }

  private static void assertNoAlias(DataChunk chunk, BufferManager cache) {
    int frames = (int) cache.status().frames();
    for (int slot = 0; slot < chunk.vectorSlots(); slot++) {
      VectorView view = chunk.vector(slot).view();
      for (MemorySegment buffer :
          List.of(
              view.data(), view.validity(), view.offsets(), view.tableIds(), view.idOffsets())) {
        if (buffer.byteSize() == 0) {
          continue;
        }
        for (int frame = 0; frame < frames; frame++) {
          assertTrue(
              buffer.asOverlappingSlice(cache.view(frame)).isEmpty(),
              "output slot " + slot + " aliases page frame " + frame);
        }
      }
    }
  }

  private static DataChunk chunk(
      List<VectorLayout> layouts, MemoryGovernor governor, MemoryScope scope) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    for (int slot = 0; slot < layouts.size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              layouts.get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  /** The source text with comments removed, so prose mentioning a construct does not match. */
  private static String code(Path path) {
    try {
      return Files.readString(path).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
