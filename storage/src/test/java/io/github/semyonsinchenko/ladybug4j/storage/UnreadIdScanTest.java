package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The unread internal-ID slot of a {@code count(*)} scan has the internal-ID layout and every
 * batch's rows, so the row counts equal those of a scan that writes the IDs, across a full batch
 * and the tail; it takes no pushed predicate.
 */
class UnreadIdScanTest {

  /** graph-values-db: P has 2,500 rows (one full 2,048-row batch and a 452-row tail). */
  private static final int P_ROWS = 2500;

  @Test
  void anUnreadIdSlotYieldsTheSameRowCountsAsAWrittenOne() {
    Path db = CsrFixtures.db("graph-values-db");
    CsrFixtures.verifyPath(db);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(db, "P")) {
      NodeTable table = opened.table();
      assertEquals(
          List.of(VectorLayout.internalId()),
          table.scanVectorLayouts(new int[] {NodeTableSource.UNREAD_ID_COLUMN_ID}));
      assertEquals(
          batchCounts(table, NodeTableSource.INTERNAL_ID_COLUMN_ID),
          batchCounts(table, NodeTableSource.UNREAD_ID_COLUMN_ID));
      assertEquals(
          List.of(2048, P_ROWS - 2048), batchCounts(table, NodeTableSource.UNREAD_ID_COLUMN_ID));
      assertThrows(
          FormatException.class,
          () ->
              TestReads.scan(
                  table,
                  List.of(NodeTableSource.UNREAD_ID_COLUMN_ID),
                  Map.of(
                      0,
                      ColumnPredicateSet.of(
                          List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN, 0)))),
                  null));
    }
  }

  private static List<Integer> batchCounts(NodeTable table, int idColumn) {
    try (NodeTableScanState scan = TestReads.scan(table, List.of(idColumn));
        DataChunk chunk = InMemoryReads.chunk(scan.vectorLayouts())) {
      java.util.ArrayList<Integer> counts = new java.util.ArrayList<>();
      while (scan.next(chunk)) {
        counts.add(chunk.rowCount());
      }
      return counts;
    }
  }
}
