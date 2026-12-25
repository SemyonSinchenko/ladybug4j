package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.StoredDirections;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class InMemoryRelTableScanTest {

  /** One extend batch: its rows, served parent positions, and prefix offsets. */
  private record Batch(List<List<Object>> rows, int[] parents, long[] prefix) {}

  private static InMemoryTables.Builder nodes(int count, StoredDirections directions) {
    Object[] ids = new Object[count];
    for (int i = 0; i < count; i++) {
      ids[i] = (long) i;
    }
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                directions,
                Multiplicity.MANY,
                Multiplicity.MANY,
                property("w", LogicalTypeId.INT64));
    return InMemoryTables.builder(schema).column("N", "id", ids);
  }

  private static RelTableScan scan(RelTableSource table, RelDirection direction) {
    return table.scan(
        InMemoryReads.snapshot(),
        direction,
        List.of(0, 1, 2),
        null,
        null,
        InMemoryReads.GOVERNOR,
        InMemoryReads.SCOPE);
  }

  private static List<Batch> extend(RelTableSource table, RelDirection direction, long... bound) {
    List<Batch> batches = new ArrayList<>();
    try (RelTableScan scan = scan(table, direction);
        DataChunk boundChunk = InMemoryReads.bound(0, bound);
        DataChunk out = InMemoryReads.chunk(scan.vectorLayouts())) {
      scan.init(boundChunk.vector(0));
      int children;
      while ((children = scan.next(out)) >= 0) {
        assertEquals(children, out.rowCount());
        batches.add(
            new Batch(InMemoryReads.rows(out), scan.servedParentPositions(), scan.prefixOffsets()));
      }
    }
    return batches;
  }

  @Test
  void anEmptyAdjacencyEndsWithoutABatch() {
    RelTableSource table = nodes(3, StoredDirections.BOTH).build().relTable("E");
    assertEquals(List.of(), extend(table, RelDirection.FWD, 0, 1, 2));
    assertEquals(
        0, table.count(InMemoryReads.snapshot(), InMemoryReads.GOVERNOR, RelDirection.FWD, 0, 3));
  }

  @Test
  void servesParentsInOffsetOrderWithPackedSlices() {
    RelTableSource table =
        nodes(4, StoredDirections.BOTH)
            .edge("E", 2, 0, 10L)
            .edge("E", 0, 1, 11L)
            .edge("E", 2, 3, 12L)
            .build()
            .relTable("E");
    // Bound positions 0..2 hold offsets 2, 1, 0: served in offset order 0, 2.
    List<Batch> batches = extend(table, RelDirection.FWD, 2, 1, 0);
    assertEquals(1, batches.size());
    Batch batch = batches.getFirst();
    assertEquals(
        List.of(List.of("0:1", "1:1", 11L), List.of("0:0", "1:0", 10L), List.of("0:3", "1:2", 12L)),
        batch.rows());
    assertArrayEquals(new int[] {2, 0}, batch.parents());
    assertArrayEquals(new long[] {0, 1, 3}, batch.prefix());
  }

  @Test
  void aListLongerThanOneBatchResumesInTheNextBatch() {
    InMemoryTables.Builder builder = nodes(3, StoredDirections.FWD);
    for (int i = 0; i < 3000; i++) {
      builder.edge("E", 1, i % 3, (long) i);
    }
    builder.edge("E", 2, 0, -1L);
    RelTableSource table = builder.build().relTable("E");
    List<Batch> batches = extend(table, RelDirection.FWD, 1, 2);
    assertEquals(2, batches.size());
    assertEquals(2048, batches.get(0).rows().size());
    assertArrayEquals(new long[] {0, 2048}, batches.get(0).prefix());
    assertEquals(953, batches.get(1).rows().size());
    assertArrayEquals(new int[] {0, 1}, batches.get(1).parents());
    assertArrayEquals(new long[] {0, 952, 953}, batches.get(1).prefix());
    assertEquals(List.of("0:2", "1:2048", 2048L), batches.get(1).rows().getFirst());
  }

  @Test
  void selfLoopsAndBothDirections() {
    RelTableSource table =
        nodes(2, StoredDirections.BOTH)
            .edge("E", 0, 0, 1L)
            .edge("E", 0, 1, 2L)
            .build()
            .relTable("E");
    assertEquals(
        List.of(List.of("0:0", "1:0", 1L), List.of("0:1", "1:1", 2L)),
        extend(table, RelDirection.FWD, 0).getFirst().rows());
    assertEquals(
        List.of(List.of("0:0", "1:1", 2L)), extend(table, RelDirection.BWD, 1).getFirst().rows());
    assertEquals(
        1, table.degree(InMemoryReads.snapshot(), InMemoryReads.GOVERNOR, RelDirection.BWD, 0));
    assertEquals(
        2, table.degree(InMemoryReads.snapshot(), InMemoryReads.GOVERNOR, RelDirection.FWD, 0));
  }

  @Test
  void deletedEdgesAreSkippedAndKeepTheirRelationshipOffsets() {
    RelTableSource table =
        nodes(3, StoredDirections.BOTH)
            .edge("E", 0, 1, 1L)
            .edge("E", 0, 2, 2L)
            .edge("E", 1, 2, 3L)
            .deletedEdges("E", 0, 2)
            .build()
            .relTable("E");
    List<Batch> batches = extend(table, RelDirection.FWD, 0, 1);
    assertEquals(1, batches.size());
    assertEquals(List.of(List.of("0:2", "1:1", 2L)), batches.getFirst().rows());
    assertArrayEquals(new int[] {0}, batches.getFirst().parents());
    assertEquals(
        1, table.count(InMemoryReads.snapshot(), InMemoryReads.GOVERNOR, RelDirection.FWD, 0, 3));
    assertEquals(
        0, table.degree(InMemoryReads.snapshot(), InMemoryReads.GOVERNOR, RelDirection.FWD, 1));
  }

  @Test
  void aBoundBatchOutOfOffsetOrderIsAcceptedAndDuplicatesArePreserved() {
    RelTableSource table =
        nodes(3, StoredDirections.FWD)
            .edge("E", 2, 0, 5L)
            .edge("E", 0, 1, 6L)
            .build()
            .relTable("E");
    Batch batch = extend(table, RelDirection.FWD, 2, 0, 2).getFirst();
    assertArrayEquals(new int[] {1, 0, 2}, batch.parents());
    assertEquals(
        List.of(List.of("0:1", "1:1", 6L), List.of("0:0", "1:0", 5L), List.of("0:0", "1:0", 5L)),
        batch.rows());
  }

  @Test
  void aBoundOffsetOutsideTheBoundTableIsRefused() {
    RelTableSource table = nodes(3, StoredDirections.FWD).build().relTable("E");
    try (RelTableScan scan = scan(table, RelDirection.FWD);
        DataChunk bound = InMemoryReads.bound(0, 3)) {
      assertEquals(
          "E fwd: bound node offset 3 leaves the bound table's 3 rows",
          assertThrows(FormatException.class, () -> scan.init(bound.vector(0))).getMessage());
    }
  }

  @Test
  void aDirectionNotStoredFailsWithTheNativeDiagnostic() {
    RelTableSource table = nodes(3, StoredDirections.FWD).build().relTable("E");
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> scan(table, RelDirection.BWD));
    assertEquals(StorageContracts.STORAGE_TABLE.diagnosticId(), failure.diagnosticId());
    assertThrows(
        UnsupportedFeatureException.class,
        () -> table.degree(InMemoryReads.snapshot(), InMemoryReads.GOVERNOR, RelDirection.BWD, 0));
  }
}
