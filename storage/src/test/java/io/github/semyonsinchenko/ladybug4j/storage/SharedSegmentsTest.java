package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.management.ManagementFactory;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The decoded segments of a flat column chunk are built by the first scan that opens the column and
 * shared by every later scan, so a later open allocates only its column reader, whatever the
 * chunk's segment count, and scans over shared segments decode the same rows.
 */
class SharedSegmentsTest {

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

  /** A column reader and its small arrays, with room for a dictionary array per segment. */
  private static final long READER_BYTES = 1024;

  @Tag("allocation")
  @Test
  void aLaterOpenSharesTheFirstOpensSegments() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person")) {
      NodeTable table = opened.table();
      StorageMetadata.ChunkedGroupBody body =
          opened.storage().nodeGroups().getFirst().checkpointed().body();
      ScanMetrics metrics = new ScanMetrics();
      SegmentCache cache = new SegmentCache(table.columnCount());
      int shared = 0;
      try (PagePins pins = new PagePins(opened.cache(), 8, metrics)) {
        for (int c = 0; c < table.columnCount(); c++) {
          // String readers need decode scratch; their segments are shared the same way.
          if (table.columnType(c).type().id() == LogicalTypeId.STRING) {
            continue;
          }
          StorageMetadata.ColumnChunk chunk = body.chunks().get(c);
          Column first = open(table, c, chunk, pins, metrics, cache);
          if (first.segmentsView().isEmpty()) {
            continue;
          }
          long thread = Thread.currentThread().threadId();
          open(table, c, chunk, pins, metrics, cache);
          long before = THREADS.getThreadAllocatedBytes(thread);
          Column second = open(table, c, chunk, pins, metrics, cache);
          long heap = THREADS.getThreadAllocatedBytes(thread) - before;
          for (int s = 0; s < first.segmentsView().size(); s++) {
            assertSame(first.segmentsView().get(s), second.segmentsView().get(s), "segment " + s);
          }
          assertTrue(
              heap <= READER_BYTES,
              table.columnName(c) + ": " + heap + " heap bytes to open over shared segments");
          shared++;
        }
      }
      assertTrue(shared > 0, "the fixture has flat columns");
    }
  }

  @Test
  void repeatedScansOverSharedSegmentsDecodeTheSameRows() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("shared-segments", ScopeRole.QUERY);
        NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-multi-group-db", "big")) {
      NodeTable table = opened.table();
      List<Integer> projection = NodeScanRangeTest.fullProjection(table);
      List<String> first = scan(opened, table, projection, governor, scope);
      assertEquals(first, scan(opened, table, projection, governor, scope));
    }
  }

  private static Column open(
      NodeTable table,
      int column,
      StorageMetadata.ColumnChunk chunk,
      PagePins pins,
      ScanMetrics metrics,
      SegmentCache cache) {
    return Column.open(
        table.tableName(),
        column,
        table.columnName(column),
        table.columnType(column),
        chunk,
        pins,
        null,
        table.cardinality(),
        metrics,
        StorageContracts.NODE_TABLE,
        0,
        cache,
        column);
  }

  private static List<String> scan(
      NodeScanFixtures.Opened opened,
      NodeTable table,
      List<Integer> projection,
      MemoryGovernor governor,
      MemoryScope scope) {
    try (NodeTableScanState scan =
            table.scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
        DataChunk chunk = NodeScanRangeTest.chunkFor(scan, governor, scope)) {
      return NodeScanRangeTest.drain(scan, chunk);
    }
  }
}
