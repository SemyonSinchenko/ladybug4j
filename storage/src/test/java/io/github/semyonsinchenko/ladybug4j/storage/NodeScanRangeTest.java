package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Node-group range scans ({@link NodeTableScanState#openRange}): ranges over every node group and
 * every aligned sub-range concatenate to the sequential scan, and misaligned, empty, out-of-table,
 * and group-crossing ranges are rejected before any page access.
 */
class NodeScanRangeTest {

  private static final int ALIGNMENT = Limits.DEFAULT_VECTOR_CAPACITY;

  @ParameterizedTest
  @CsvSource({"scan-db, person", "scan-multi-group-db, big", "scan-deletes-db, dl"})
  void rangesConcatenateToTheSequentialScan(String database, String tableName) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("range-scan", ScopeRole.QUERY);
        NodeScanFixtures.Opened opened = NodeScanFixtures.open(database, tableName)) {
      NodeTable table = opened.table();
      List<Integer> projection = fullProjection(table);
      List<String> sequential;
      try (NodeTableScanState scan =
              table.scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
          DataChunk chunk = chunkFor(scan, governor, scope)) {
        sequential = drain(scan, chunk);
      }
      try (NodeTableScanState scan =
              table.scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
          DataChunk chunk = chunkFor(scan, governor, scope)) {
        List<String> byGroup = new ArrayList<>();
        for (int group = 0; group < table.numNodeGroups(); group++) {
          long start = (long) group * NativeFormat.NODE_GROUP_SIZE;
          scan.openRange(start, start + table.numRowsInNodeGroup(group));
          byGroup.addAll(drain(scan, chunk));
        }
        assertEquals(sequential, byGroup, tableName + " whole-group ranges");
        for (int span : new int[] {1, 2, 3}) {
          List<String> bySubRange = new ArrayList<>();
          for (int group = 0; group < table.numNodeGroups(); group++) {
            long start = (long) group * NativeFormat.NODE_GROUP_SIZE;
            long end = start + table.numRowsInNodeGroup(group);
            for (long from = start; from < end; from += (long) span * ALIGNMENT) {
              scan.openRange(from, Math.min(end, from + (long) span * ALIGNMENT));
              bySubRange.addAll(drain(scan, chunk));
            }
          }
          assertEquals(sequential, bySubRange, tableName + " sub-ranges of " + span + " vectors");
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"1, 2048", "0, 0", "0, -1", "-2048, 0", "0, 10001", "2047, 4096", "0, 2047"})
  void invalidRangesAreRejectedBeforeAnyPageAccess(long start, long end) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("range-reject", ScopeRole.QUERY);
        NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person");
        NodeTableScanState scan =
            opened
                .table()
                .scan(
                    opened.file().acquireReadSnapshot(),
                    fullProjection(opened.table()),
                    governor,
                    scope)) {
      assertThrows(IllegalArgumentException.class, () -> scan.openRange(start, end));
      assertEquals(0, scan.metrics().pagesRead(), "no page read before the range check");
      assertEquals(0, scan.metrics().pagePins(), "no page pinned before the range check");
      assertEquals(0, opened.cache().status().loads(), "no frame filled before the range check");
    }
  }

  @org.junit.jupiter.api.Test
  void aRangeCrossingANodeGroupIsRejected() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("range-cross", ScopeRole.QUERY);
        NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-multi-group-db", "big");
        NodeTableScanState scan =
            opened
                .table()
                .scan(opened.file().acquireReadSnapshot(), List.of(-1), governor, scope)) {
      long groupEnd = NativeFormat.NODE_GROUP_SIZE;
      assertThrows(
          IllegalArgumentException.class,
          () -> scan.openRange(groupEnd - ALIGNMENT, groupEnd + ALIGNMENT));
      scan.close();
      assertThrows(IllegalStateException.class, () -> scan.openRange(0, ALIGNMENT));
    }
  }

  @org.junit.jupiter.api.Test
  void anOpenedRangeEndsTheScanAtItsEnd() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("range-end", ScopeRole.QUERY);
        NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person");
        NodeTableScanState scan =
            opened.table().scan(opened.file().acquireReadSnapshot(), List.of(-1), governor, scope);
        DataChunk chunk = chunkFor(scan, governor, scope)) {
      scan.openRange(2 * ALIGNMENT, 3 * ALIGNMENT);
      List<String> rows = drain(scan, chunk);
      assertEquals(ALIGNMENT, rows.size());
      assertEquals("id=0:" + 2 * ALIGNMENT, rows.getFirst().split("\\|")[0]);
      assertFalse(scan.next(chunk));
    }
  }

  /**
   * A one-row lookup ({@link NodeTableScanState#lookup}) returns the sequential scan's row of its
   * offset, and nothing for a deleted row, in any order across windows and node groups; it reads
   * fewer pages than the window holding the row, and leaves an opened range where it was.
   */
  @ParameterizedTest
  @CsvSource({"scan-db, person", "scan-multi-group-db, big", "scan-deletes-db, dl"})
  void lookupsReturnTheSequentialScanRowOfTheirOffset(String database, String tableName) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("lookup", ScopeRole.QUERY);
        NodeScanFixtures.Opened opened = NodeScanFixtures.open(database, tableName)) {
      NodeTable table = opened.table();
      List<Integer> projection = fullProjection(table);
      java.util.Map<Long, String> byOffset = new java.util.HashMap<>();
      try (NodeTableScanState scan =
              table.scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
          DataChunk chunk = chunkFor(scan, governor, scope)) {
        for (String row : drain(scan, chunk)) {
          byOffset.put(Long.parseLong(row.split("\\|")[0].split(":")[1]), row);
        }
      }
      long rows = table.cardinality();
      try (NodeTableScanState scan =
              table.scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
          DataChunk chunk = chunkFor(scan, governor, scope)) {
        // Descending with a stride crosses windows and node groups backwards.
        for (long offset = rows - 1; offset >= 0; offset -= Math.max(1, rows / 97)) {
          boolean found = scan.lookup(offset, chunk);
          String expected = byOffset.get(offset);
          assertEquals(expected != null, found, tableName + " visibility of " + offset);
          assertEquals(
              expected == null ? List.of() : List.of(expected),
              rendered(chunk),
              tableName + " row " + offset);
        }
        long before = scan.metrics().pagesRead();
        scan.lookup(0, chunk);
        long lookupPages = scan.metrics().pagesRead() - before;
        scan.openRange(0, Math.min(rows, ALIGNMENT));
        before = scan.metrics().pagesRead();
        drain(scan, chunk);
        long windowPages = scan.metrics().pagesRead() - before;
        assertTrue(lookupPages <= windowPages, lookupPages + " lookup pages, " + windowPages);
        scan.openRange(0, Math.min(rows, ALIGNMENT));
        scan.lookup(rows - 1, chunk);
        assertEquals(
            byOffset.values().stream()
                .filter(row -> Long.parseLong(row.split("\\|")[0].split(":")[1]) < ALIGNMENT)
                .sorted(
                    java.util.Comparator.comparingLong(
                        row -> Long.parseLong(row.split("\\|")[0].split(":")[1])))
                .toList(),
            drain(scan, chunk),
            "a lookup leaves the opened range");
        assertThrows(IllegalArgumentException.class, () -> scan.lookup(rows, chunk));
        assertThrows(IllegalArgumentException.class, () -> scan.lookup(-1, chunk));
        scan.close();
        assertThrows(IllegalStateException.class, () -> scan.lookup(0, chunk));
      }
    }
  }

  static List<Integer> fullProjection(NodeTable table) {
    List<Integer> projection = new ArrayList<>();
    projection.add(NodeTable.INTERNAL_ID_COLUMN_ID);
    for (int column = 0; column < table.columnCount(); column++) {
      projection.add(column);
    }
    return projection;
  }

  static DataChunk chunkFor(NodeTableScanState scan, MemoryGovernor governor, MemoryScope scope) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    List<VectorLayout> layouts = scan.vectorLayouts();
    for (int slot = 0; slot < layouts.size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              layouts.get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  /** Every remaining batch of the scan rendered as one line per row. */
  static List<String> drain(NodeTableScanState scan, DataChunk chunk) {
    List<String> rows = new ArrayList<>();
    while (scan.next(chunk)) {
      rows.addAll(rendered(chunk));
    }
    return rows;
  }

  /** The chunk's rows rendered as one line per row. */
  static List<String> rendered(DataChunk chunk) {
    List<String> rows = new ArrayList<>();
    List<VectorView> views = new ArrayList<>();
    for (int slot = 0; slot < chunk.vectorSlots(); slot++) {
      views.add(chunk.vector(slot).view());
    }
    for (int row = 0; row < chunk.rowCount(); row++) {
      StringBuilder line = new StringBuilder();
      for (int slot = 0; slot < views.size(); slot++) {
        line.append(slot == 0 ? "id=" : "|")
            .append(render(chunk.vector(slot), views.get(slot), row));
      }
      rows.add(line.toString());
    }
    return rows;
  }

  private static String render(ValueVector vector, VectorView view, int row) {
    if (view.mayHaveNulls() && !view.isValid(row)) {
      return "null";
    }
    return switch (view.layout().form()) {
      case INTERNAL_ID -> view.tableIdAt(row) + ":" + view.offsetAt(row);
      case BOOLEAN -> Boolean.toString(view.getBoolean(row));
      case FIXED_WIDTH ->
          switch (view.layout().byteWidth()) {
            case 4 -> Integer.toString(view.getInt(row));
            case 8 -> Long.toString(view.getLong(row));
            default -> "w" + view.layout().byteWidth();
          };
      case UTF8 ->
          new String(
              vector.utf8Bytes(row).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
              java.nio.charset.StandardCharsets.UTF_8);
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED -> "unsupported";
    };
  }
}
