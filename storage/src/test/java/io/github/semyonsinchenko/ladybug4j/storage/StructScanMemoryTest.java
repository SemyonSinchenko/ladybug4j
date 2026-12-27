package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Storage bounds: the struct/map/union scan allocates a schema-sized constant per morsel, fails a
 * denied growth with the managed memory error, and honors interruption between field and member
 * decodes.
 */
class StructScanMemoryTest {

  private static final String DB = "scan-struct-db";
  // Column positions of S: id, st, ns, los, aos, mp, mpl, u, u2, strs, u3.
  private static final int MAP_COLUMN = 5;
  private static final int STRINGS_COLUMN = 9;

  @Tag("allocation")
  @Test
  void aStructScanAllocatesNoMoreForMoreRowsInAMorsel() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "S")) {
      NodeTable table = opened.table();
      long few = firstMorselBytes(table, allColumns(table), 256);
      long many = firstMorselBytes(table, allColumns(table), 2048);
      assertTrue(many - few < 96 * 1024, "few " + few + " many " + many);
      assertTrue(many < 512 * 1024, "schema-shell allowance: " + many);
    }
  }

  /**
   * Entry count varied independently of row count: two 256-row selections of {@code mp}, one of the
   * rows with the fewest map entries and one of the rows with the most, decode into the same warmed
   * output (warmed by the larger one) with allocation inside the schema-shell allowance, no new
   * governed owner or arena, and every output byte returned on close.
   */
  @Tag("allocation")
  @Test
  void aMapScanAllocatesNoMoreForMoreEntriesPerRow() {
    MemoryGovernor outputs = new MemoryGovernor(1L << 34, new MemoryMetrics());
    MemoryScope outputScope = MemoryScope.create("entry-varied map scan", ScopeRole.QUERY);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "S")) {
      NodeTable table = opened.table();
      long[] entries = mapEntryCounts(table);
      Integer[] order = new Integer[entries.length];
      for (int i = 0; i < order.length; i++) {
        order[i] = i;
      }
      java.util.Arrays.sort(order, (a, b) -> Long.compare(entries[a], entries[b]));
      List<Integer> fewest = new ArrayList<>(List.of(order).subList(0, 256));
      List<Integer> most =
          new ArrayList<>(List.of(order).subList(order.length - 256, order.length));
      long fewEntries = 0;
      long manyEntries = 0;
      for (int i = 0; i < 256; i++) {
        fewEntries += entries[fewest.get(i)];
        manyEntries += entries[most.get(i)];
      }
      assertTrue(manyEntries > 4 * Math.max(1, fewEntries), fewEntries + " vs " + manyEntries);
      List<Integer> columns = List.of(0, MAP_COLUMN);
      DataChunk chunk = chunkFor(table.scanVectorLayouts(ids(columns)), outputs, outputScope);
      try {
        selectedBytes(table, columns, most, chunk);
        MemoryMetrics.Snapshot before = outputs.metrics().snapshot();
        long few = selectedBytes(table, columns, fewest, chunk);
        long many = selectedBytes(table, columns, most, chunk);
        MemoryMetrics.Snapshot after = outputs.metrics().snapshot();
        assertTrue(many - few < 96 * 1024, "few entries " + few + " many entries " + many);
        assertTrue(many < 512 * 1024, "schema-shell allowance: " + many);
        assertEquals(before.ownersAllocated(), after.ownersAllocated(), "governed owners");
        assertEquals(before.arenasCreated(), after.arenasCreated(), "arena creation");
      } finally {
        chunk.close();
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    } finally {
      outputScope.close();
    }
    assertEquals(0, outputs.outstandingBytes(), "every output byte returns on close");
    outputs.close();
  }

  private static long[] mapEntryCounts(NodeTable table) {
    long[] entries = new long[3000];
    try (NodeTableScanState scan = TestReads.scan(table, List.of(0, MAP_COLUMN))) {
      DataChunk chunk = chunkFor(scan.vectorLayouts());
      try {
        while (scan.next(chunk)) {
          ValueVector map = chunk.vector(1);
          for (int i = 0; i < chunk.rowCount(); i++) {
            int id = (int) chunk.vector(0).getLong(i);
            entries[id] = map.isNull(i) ? 0 : map.listOffset(i + 1) - map.listOffset(i);
          }
        }
      } finally {
        chunk.close();
      }
    }
    return entries;
  }

  /** Heap bytes a decode of the selected ids into the warmed {@code chunk} allocates. */
  private static long selectedBytes(
      NodeTable table, List<Integer> columns, List<Integer> ids, DataChunk chunk) {
    SemiMask mask = TestSemiMasks.create(3000);
    for (int id : ids) {
      mask.mask(id);
    }
    mask.enable();
    return measure(table, columns, mask, chunk);
  }

  /** Heap bytes a first-morsel decode of {@code rows} selected rows allocates. */
  private static long firstMorselBytes(NodeTable table, List<Integer> columns, int rows) {
    SemiMask mask = TestSemiMasks.create(3000);
    for (int id = 0; id < rows; id++) {
      mask.mask(id);
    }
    mask.enable();
    DataChunk chunk = chunkFor(table.scanVectorLayouts(ids(columns)));
    try {
      return measure(table, columns, mask, chunk);
    } finally {
      chunk.close();
    }
  }

  private static long measure(
      NodeTable table, List<Integer> columns, SemiMask mask, DataChunk chunk) {
    com.sun.management.ThreadMXBean bean =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    Runnable body =
        () -> {
          try (NodeTableScanState scan =
              table.scan(
                  TestReads.snapshot(table),
                  columns,
                  java.util.Map.of(),
                  mask,
                  null,
                  new MemoryGovernor(1L << 34, new MemoryMetrics()),
                  MemoryScope.create("alloc", ScopeRole.QUERY))) {
            scan.next(chunk);
          }
        };
    body.run();
    body.run();
    long before = bean.getCurrentThreadAllocatedBytes();
    body.run();
    return bean.getCurrentThreadAllocatedBytes() - before;
  }

  /**
   * A top-level struct of three strings preflights its whole selection: with the UTF-8 offset limit
   * lowered through the scan metrics seam, the first morsel of {@code strs} fails with the located
   * diagnostic before any field is written, and nothing is published, copied, or pinned.
   */
  @Test
  void aStructOfStringsPastTheOffsetLimitFailsBeforeAnyFieldIsWritten() {
    MemoryGovernor outputs = new MemoryGovernor(1L << 32, new MemoryMetrics());
    MemoryScope outputScope = MemoryScope.create("string limit struct scan", ScopeRole.QUERY);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "S")) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(STRINGS_COLUMN))) {
        DataChunk chunk = chunkFor(scan.vectorLayouts(), outputs, outputScope);
        ScanMetrics morsel = scan.morselMetrics();
        try {
          morsel.limitUtf8OffsetsTo(4096);
          UnsupportedFeatureException failure =
              assertThrows(UnsupportedFeatureException.class, () -> scan.next(chunk));
          String message = failure.getMessage();
          assertTrue(message.contains("S column strs"), message);
          assertTrue(message.contains("more than the UTF-8 offset limit 4096"), message);
          ScanMetrics.Snapshot snapshot = morsel.snapshot();
          for (CopyReason reason : CopyReason.values()) {
            assertEquals(
                0, snapshot.bytesCopiedByReason()[reason.ordinal()], reason + " bytes copied");
          }
          ValueVector struct = chunk.vector(0);
          for (int k = 0; k < struct.childCount(); k++) {
            assertEquals(
                0,
                struct.child(k).utf8Offset(struct.child(k).count()),
                "field " + k + " holds no byte");
          }
          assertEquals(0, chunk.rowCount());
          assertEquals(0, scan.metrics().morselsEmitted(), "no morsel is published");
        } finally {
          morsel.limitUtf8OffsetsTo(Integer.MAX_VALUE);
          chunk.close();
        }
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    } finally {
      outputScope.close();
    }
    assertEquals(0, outputs.outstandingBytes(), "every output byte returns after cleanup");
    outputs.close();
  }

  @Test
  void aDeniedDecodeGrowthFailsWithTheManagedMemoryErrorAndLeavesNoPins() {
    MemoryGovernor tight = new MemoryGovernor(16 * 1024, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("tight-struct", ScopeRole.QUERY);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "S")) {
      NodeTable table = opened.table();
      assertThrows(
          MemoryLimitExceededException.class,
          () -> {
            DataChunk chunk = chunkFor(table.scanVectorLayouts(ids(allColumns(table))));
            try (NodeTableScanState scan =
                table.scan(TestReads.snapshot(table), allColumns(table), tight, scope)) {
              try {
                while (scan.next(chunk)) {
                  // the first morsel's tag/list scratch growth must be denied
                }
              } finally {
                chunk.close();
              }
            }
          });
      assertEquals(0, opened.cache().status().outstandingPins());
    } finally {
      scope.close();
    }
    assertEquals(0, tight.outstandingBytes(), "the denied growth returned every byte");
  }

  @Test
  void anInterruptedStructScanStopsWithCancellation() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "S")) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, allColumns(table))) {
        DataChunk chunk = chunkFor(scan.vectorLayouts());
        try {
          Thread.currentThread().interrupt();
          try {
            assertThrows(CancellationException.class, () -> scan.next(chunk));
          } finally {
            Thread.interrupted();
          }
        } finally {
          chunk.close();
        }
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  /**
   * The output chunk of one map or struct-of-string column is admitted by a 64 KiB governor, but
   * the first morsel's entry and string-byte growth (about 116 KiB for {@code mp}, 99 KiB for
   * {@code strs}) is denied: the scan fails with the managed memory error, publishes no row, and
   * returns every output byte and pin.
   */
  @Test
  void aDeniedMapOrStringFieldGrowthUnderAnAdmittedParentFailsTheMorsel() {
    for (int column : new int[] {MAP_COLUMN, STRINGS_COLUMN}) {
      MemoryGovernor small = new MemoryGovernor(64 * 1024, new MemoryMetrics());
      MemoryScope smallScope = MemoryScope.create("denied child growth", ScopeRole.QUERY);
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "S")) {
        NodeTable table = opened.table();
        try (NodeTableScanState scan = TestReads.scan(table, List.of(column))) {
          DataChunk chunk = chunkFor(scan.vectorLayouts(), small, smallScope);
          long parentBytes = small.outstandingBytes();
          try {
            assertTrue(parentBytes > 0, "the parent chunk is admitted");
            assertThrows(MemoryLimitExceededException.class, () -> scan.next(chunk));
            assertEquals(0, chunk.rowCount(), "column " + column + " published no row");
            assertEquals(0, scan.metrics().morselsEmitted(), "no morsel is published");
          } finally {
            chunk.close();
          }
        }
        assertEquals(0, opened.cache().status().outstandingPins());
      } finally {
        smallScope.close();
      }
      assertEquals(0, small.outstandingBytes(), "column " + column + " returned every byte");
      small.close();
    }
  }

  /**
   * The first morsel of {@code mp} decodes its 3429 entries in six child batches (preflight and
   * payload, per segment); an interrupt raised at the fifth stops the payload decode there, with
   * nothing published and no pin or output byte left.
   */
  @Test
  void anInterruptBetweenChildBatchesOfALongMapStopsTheScan() {
    MemoryGovernor outputs = new MemoryGovernor(1L << 32, new MemoryMetrics());
    MemoryScope outputScope = MemoryScope.create("cancelled map scan", ScopeRole.QUERY);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "S")) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(MAP_COLUMN))) {
        DataChunk chunk = chunkFor(scan.vectorLayouts(), outputs, outputScope);
        ScanMetrics morsel = scan.morselMetrics();
        try {
          morsel.interruptAtChildBatch(5);
          assertThrows(CancellationException.class, () -> scan.next(chunk));
          assertTrue(Thread.interrupted(), "the interrupt status stays set for the caller");
          assertEquals(5, morsel.childBatches(), "the scan stops at the interrupted batch");
          assertEquals(0, chunk.rowCount());
          assertEquals(0, scan.metrics().morselsEmitted(), "no morsel is published");
        } finally {
          Thread.interrupted();
          morsel.interruptAtChildBatch(0);
          chunk.close();
        }
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    } finally {
      outputScope.close();
    }
    assertEquals(0, outputs.outstandingBytes(), "every output byte returns after cleanup");
    outputs.close();
  }

  private static int[] ids(List<Integer> columns) {
    return columns.stream().mapToInt(Integer::intValue).toArray();
  }

  private static List<Integer> allColumns(NodeTable table) {
    List<Integer> ids = new ArrayList<>();
    for (int c = 0; c < table.columnCount(); c++) {
      ids.add(c);
    }
    return ids;
  }

  private static DataChunk chunkFor(
      List<io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout> layouts) {
    return chunkFor(
        layouts,
        new MemoryGovernor(1L << 34, new MemoryMetrics()),
        MemoryScope.create("struct-memory", ScopeRole.QUERY));
  }

  private static DataChunk chunkFor(
      List<io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout> layouts,
      MemoryGovernor governor,
      MemoryScope scope) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    for (int slot = 0; slot < layouts.size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              layouts.get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }
}
