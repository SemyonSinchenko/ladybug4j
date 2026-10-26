package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Every byte copied from page memory into scan output is counted under its copy reason: dictionary
 * strings copy each emitted value's bytes exactly once, and the counters reconcile with the bytes
 * the test recomputes from the emitted batches and the segment codecs.
 */
class ScanCopyAccountingTest {

  /** person columns: id, i, w (INT64), b (BOOL), k (INT64), s (STRING), d (DATE). */
  private static final int[] WIDTHS = {8, 8, 8, 1, 8, 0, 4};

  private static final int STRING_COLUMN = 5;

  private record Scanned(ScanMetrics.Snapshot metrics, long rows, long stringBytes) {}

  private static Scanned scan(NodeScanFixtures.Opened opened, int columnId) {
    MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("copy-accounting", ScopeRole.QUERY);
        NodeTableScanState scan =
            opened
                .table()
                .scan(opened.file().acquireReadSnapshot(), List.of(columnId), governor, scope);
        DataChunk chunk = DataChunk.create(SystemConfig.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      chunk.setVector(
          0,
          ValueVector.allocate(
              scan.vectorLayouts().get(0), chunk.capacity(), chunk.state(), governor, scope));
      long rows = 0;
      long stringBytes = 0;
      while (scan.next(chunk)) {
        rows += chunk.rowCount();
        if (columnId == STRING_COLUMN) {
          VectorView view = chunk.vector(0).view();
          for (int i = 0; i < view.count(); i++) {
            if (view.isValid(i)) {
              stringBytes += view.utf8End(i) - view.utf8Start(i);
            }
          }
        }
      }
      return new Scanned(scan.metrics().snapshot(), rows, stringBytes);
    }
  }

  @Test
  void dictionaryStringBytesAreCopiedExactlyOnce() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person")) {
      Scanned scanned = scan(opened, STRING_COLUMN);
      assertEquals(10000, scanned.rows());
      assertTrue(scanned.stringBytes() > 0);
      assertEquals(
          scanned.stringBytes(),
          scanned.metrics().bytesCopiedByReason()[CopyReason.DECODE.ordinal()]);
      assertTrue(
          scanned.metrics().bytesDecodedToScratch() > 0,
          "dictionary indexes and offsets decode into scratch, not into the output");
    }
  }

  @Test
  void copyCountersReconcileWithTheEmittedBatches() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person")) {
      NodeTable table = opened.table();
      long fixedWidthCopies = 0;
      for (int columnId = 0; columnId < WIDTHS.length; columnId++) {
        Scanned scanned = scan(opened, columnId);
        assertEquals(table.cardinality(), scanned.rows());
        long expectedDecode;
        if (columnId == STRING_COLUMN) {
          expectedDecode = scanned.stringBytes();
        } else {
          // Every emitted row's value bytes were copied from its page exactly when its segment is
          // stored uncompressed; other codecs unpack rather than copy.
          expectedDecode = 0;
          long covered = 0;
          for (StorageMetadata.ColumnChunkData segment :
              ReferenceDecoder.segments(table, columnId)) {
            covered += segment.numValues();
            if (segment.metadata().compression().compressionCode() == Codecs.UNCOMPRESSED) {
              expectedDecode += segment.numValues() * WIDTHS[columnId];
            }
          }
          assertEquals(scanned.rows(), covered);
          fixedWidthCopies += expectedDecode;
        }
        long[] copied = scanned.metrics().bytesCopiedByReason();
        assertEquals(expectedDecode, copied[CopyReason.DECODE.ordinal()], "column " + columnId);
        for (CopyReason reason : CopyReason.values()) {
          if (reason != CopyReason.DECODE) {
            assertEquals(0, copied[reason.ordinal()], "column " + columnId + " " + reason);
          }
        }
      }
      assertTrue(fixedWidthCopies > 0, "the fixture stores some fixed-width segment uncompressed");
    }
  }
}
