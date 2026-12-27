package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class InMemoryNodeTableScanTest {

  private static final List<Integer> ALL =
      List.of(NodeTableSource.INTERNAL_ID_COLUMN_ID, 0, 1, 2, 3);

  private static TestCatalog schema() {
    return new TestCatalog()
        .node(
            "N",
            "id",
            property("id", LogicalTypeId.INT64),
            property("s", LogicalTypeId.STRING),
            property("b", LogicalTypeId.BOOL),
            property("d", LogicalTypeId.DATE));
  }

  /** {@code rows} rows: id = offset, s = "v" + offset, b = odd offset, d = epoch + offset days. */
  private static InMemoryTables.Builder rows(int rows) {
    Object[] ids = new Object[rows];
    Object[] strings = new Object[rows];
    Object[] bools = new Object[rows];
    Object[] dates = new Object[rows];
    for (int i = 0; i < rows; i++) {
      ids[i] = (long) i;
      strings[i] = "v" + i;
      bools[i] = i % 2 == 1;
      dates[i] = LocalDate.ofEpochDay(i);
    }
    return InMemoryTables.builder(schema())
        .column("N", "id", ids)
        .column("N", "s", strings)
        .column("N", "b", bools)
        .column("N", "d", dates);
  }

  private static List<List<List<Object>>> batches(NodeTableScan scan) {
    List<List<List<Object>>> batches = new ArrayList<>();
    try (DataChunk chunk = InMemoryReads.chunk(scan.vectorLayouts())) {
      while (scan.next(chunk)) {
        batches.add(InMemoryReads.rows(chunk));
      }
    }
    return batches;
  }

  private static NodeTableScan scan(NodeTableSource table, List<Integer> columns, SemiMask mask) {
    return table.scan(
        InMemoryReads.snapshot(),
        columns,
        Map.of(),
        mask,
        null,
        new GovernedMemory(InMemoryReads.GOVERNOR, InMemoryReads.SCOPE));
  }

  @Test
  void anEmptyTableEndsTheScanImmediately() {
    NodeTableSource table = InMemoryTables.builder(schema()).build().nodeTable("N");
    assertEquals(0, table.cardinality());
    assertEquals(0, table.numNodeGroups());
    try (NodeTableScan scan = scan(table, ALL, null)) {
      assertEquals(List.of(), batches(scan));
    }
  }

  @Test
  void layoutsFollowTheNativeColumnLayouts() {
    NodeTableSource table = rows(1).build().nodeTable("N");
    List<VectorLayout> expected =
        List.of(
            VectorLayout.internalId(),
            VectorLayout.fixedWidth(8, true),
            VectorLayout.utf8(true),
            VectorLayout.booleanLayout(true),
            VectorLayout.fixedWidth(4, true));
    assertEquals(expected, table.scanVectorLayouts(new int[] {-1, 0, 1, 2, 3}));
    try (NodeTableScan scan = scan(table, ALL, null)) {
      assertEquals(expected, scan.vectorLayouts());
    }
  }

  @Test
  void batchesAreWindowsOfTheChunkedGroupCapacityWithATailBatch() {
    NodeTableSource table = rows(5000).build().nodeTable("N");
    try (NodeTableScan scan = scan(table, ALL, null)) {
      List<List<List<Object>>> batches = batches(scan);
      assertEquals(3, batches.size());
      assertEquals(2048, batches.get(0).size());
      assertEquals(2048, batches.get(1).size());
      assertEquals(904, batches.get(2).size());
      assertEquals(List.of("0:4999", 4999L, "v4999", true, 4999L), batches.get(2).get(903));
      assertEquals(List.of("0:0", 0L, "v0", false, 0L), batches.get(0).get(0));
      assertEquals(3, scan.metrics().morselsEmitted());
    }
  }

  @Test
  void allNullColumnsAreInvalidRows() {
    NodeTableSource table =
        InMemoryTables.builder(schema())
            .column("N", "id", 1L, 2L)
            .column("N", "s", null, null)
            .column("N", "b", null, null)
            .column("N", "d", null, null)
            .build()
            .nodeTable("N");
    try (NodeTableScan scan = scan(table, ALL, null)) {
      List<List<Object>> expected = new ArrayList<>();
      expected.add(java.util.Arrays.asList("0:0", 1L, null, null, null));
      expected.add(java.util.Arrays.asList("0:1", 2L, null, null, null));
      assertEquals(List.of(expected), batches(scan));
    }
  }

  @Test
  void deletedRowsAreSkippedAndAWindowWithoutRowsEmitsNoBatch() {
    long[] deleted = new long[2048];
    for (int i = 0; i < 2048; i++) {
      deleted[i] = 2048 + i;
    }
    NodeTableSource table =
        rows(4100).deleted("N", 1, 3).deleted("N", deleted).build().nodeTable("N");
    try (NodeTableScan scan = scan(table, List.of(NodeTableSource.INTERNAL_ID_COLUMN_ID), null)) {
      List<List<List<Object>>> batches = batches(scan);
      assertEquals(2, batches.size());
      assertEquals(2046, batches.get(0).size());
      assertEquals(List.of("0:2"), batches.get(0).get(1));
      assertEquals(
          List.of(List.of("0:4096"), List.of("0:4097"), List.of("0:4098"), List.of("0:4099")),
          batches.get(1));
      assertEquals(2050, scan.metrics().rowsDroppedByVisibility());
    }
  }

  @Test
  void aSemiMaskKeepsOnlyMaskedRowsAndSkipsUnmaskedWindows() {
    NodeTableSource table = rows(5000).build().nodeTable("N");
    SemiMask mask = TestSemiMasks.create(5000);
    mask.mask(5);
    mask.mask(4097);
    mask.enable();
    try (NodeTableScan scan = scan(table, List.of(NodeTableSource.INTERNAL_ID_COLUMN_ID), mask)) {
      assertEquals(List.of(List.of(List.of("0:5")), List.of(List.of("0:4097"))), batches(scan));
      assertEquals(2047 + 903, scan.metrics().rowsDroppedBySemiMask());
    }
  }

  @Test
  void stringsAtTheCapacityBoundarySplitWithTheirRows() {
    Object[] ids = new Object[2050];
    Object[] strings = new Object[2050];
    Object[] other = new Object[2050];
    for (int i = 0; i < 2050; i++) {
      ids[i] = (long) i;
      strings[i] = i == 2047 || i == 2048 ? "boundary-" + "x".repeat(300) + i : "";
    }
    NodeTableSource table =
        InMemoryTables.builder(schema())
            .column("N", "id", ids)
            .column("N", "s", strings)
            .column("N", "b", other)
            .column("N", "d", other)
            .build()
            .nodeTable("N");
    try (NodeTableScan scan = scan(table, List.of(0, 1), null)) {
      List<List<List<Object>>> batches = batches(scan);
      assertEquals(2, batches.size());
      assertEquals(List.of(2047L, "boundary-" + "x".repeat(300) + 2047), batches.get(0).get(2047));
      assertEquals(List.of(2048L, "boundary-" + "x".repeat(300) + 2048), batches.get(1).get(0));
      assertEquals(List.of(2049L, ""), batches.get(1).get(1));
    }
  }

  @Test
  void openRangeScansOneAlignedRangeAndCanBeReopened() {
    NodeTableSource table = rows(5000).build().nodeTable("N");
    try (NodeTableScan scan = scan(table, List.of(0), null)) {
      scan.openRange(4096, 5000);
      List<List<List<Object>>> tail = batches(scan);
      assertEquals(1, tail.size());
      assertEquals(904, tail.getFirst().size());
      scan.openRange(0, 2048);
      assertEquals(2048, batches(scan).getFirst().size());
    }
  }

  @Test
  void openRangeRefusesWhatTheNativeScanRefuses() {
    NodeTableSource table = rows(5000).build().nodeTable("N");
    try (NodeTableScan scan = scan(table, List.of(0), null)) {
      assertEquals(
          "N: node range [0, 0) outside the table's 5000 rows or empty",
          assertThrows(IllegalArgumentException.class, () -> scan.openRange(0, 0)).getMessage());
      assertEquals(
          "N: node range [4096, 5001) outside the table's 5000 rows or empty",
          assertThrows(IllegalArgumentException.class, () -> scan.openRange(4096, 5001))
              .getMessage());
      assertEquals(
          "N: node range start 100 is not aligned to 2048",
          assertThrows(IllegalArgumentException.class, () -> scan.openRange(100, 2048))
              .getMessage());
      assertEquals(
          "N: node range end 3000 is neither aligned to 2048 nor the end of node group 0",
          assertThrows(IllegalArgumentException.class, () -> scan.openRange(0, 3000)).getMessage());
    }
  }

  @Test
  void closeIsIdempotentAndLaterBatchesFail() {
    NodeTableSource table = rows(1).build().nodeTable("N");
    NodeTableScan scan = scan(table, List.of(0), null);
    scan.close();
    scan.close();
    try (DataChunk chunk = InMemoryReads.chunk(table.scanVectorLayouts(new int[] {0}))) {
      assertThrows(IllegalStateException.class, () -> scan.next(chunk));
    }
  }

  @Test
  void pushedPredicatesPruneNothing() {
    NodeTableSource table = rows(10).build().nodeTable("N");
    ColumnPredicateSet greaterThanFive =
        ColumnPredicateSet.of(List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN, 5L)));
    try (NodeTableScan scan =
        table.scan(
            InMemoryReads.snapshot(),
            List.of(0),
            Map.of(0, greaterThanFive),
            null,
            null,
            new GovernedMemory(InMemoryReads.GOVERNOR, InMemoryReads.SCOPE))) {
      assertEquals(10, batches(scan).getFirst().size());
    }
    assertTrue(table.isVisible(9));
    assertFalse(table.isVisible(10));
  }
}
