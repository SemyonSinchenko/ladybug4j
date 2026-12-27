package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.StoredDirections;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Absent-column projection slots: {@link NodeTableSource#ABSENT_COLUMN_ID} and {@link
 * RelTableSource#ABSENT_COLUMN_ID} in the native {@link NodeTable} and {@link RelTable} scans over
 * {@code graph-values-db} and in their in-memory twins. An absent slot writes a null row of the
 * caller-installed vector for every emitted row, across full and tail batches, may repeat, has a
 * {@code null} layout entry, and takes no pushed predicate.
 */
class AbsentColumnScanTest {

  private static final int NODE_ABSENT = NodeTableSource.ABSENT_COLUMN_ID;
  private static final int REL_ABSENT = RelTableSource.ABSENT_COLUMN_ID;
  private static final int INTERNAL_ID = NodeTableSource.INTERNAL_ID_COLUMN_ID;

  /** graph-values-db: P has 2,500 rows (one full 2,048-row batch and a 452-row tail). */
  private static final int P_ROWS = 2500;

  private static Path graphValuesDb() {
    Path path = CsrFixtures.db("graph-values-db");
    CsrFixtures.verifyPath(path);
    return path;
  }

  private static int nodeColumn(NodeTableSource table, String name) {
    for (int column = 0; column < table.columnCount(); column++) {
      if (table.columnName(column).equalsIgnoreCase(name)) {
        return column;
      }
    }
    throw new AssertionError(table.tableName() + " has no column " + name);
  }

  private static int relColumn(RelTableSource table, String name) {
    for (int column = 2; column < table.columnCount(); column++) {
      if (table.columnName(column).equalsIgnoreCase(name)) {
        return column;
      }
    }
    throw new AssertionError(table.tableName() + " has no column " + name);
  }

  /** {@code layouts} with each {@code null} (absent) entry replaced by the next caller layout. */
  private static List<VectorLayout> install(
      List<VectorLayout> layouts, VectorLayout... callerLayouts) {
    List<VectorLayout> installed = new ArrayList<>(layouts);
    int next = 0;
    for (int slot = 0; slot < installed.size(); slot++) {
      if (installed.get(slot) == null) {
        installed.set(slot, callerLayouts[next++]);
      }
    }
    assertEquals(callerLayouts.length, next, "every caller layout fills one absent slot");
    return installed;
  }

  private static List<List<List<Object>>> drain(NodeTableScan scan, List<VectorLayout> layouts) {
    List<List<List<Object>>> batches = new ArrayList<>();
    try (DataChunk chunk = InMemoryReads.chunk(layouts)) {
      while (scan.next(chunk)) {
        batches.add(InMemoryReads.rows(chunk));
      }
    }
    return batches;
  }

  private static List<String> drain(
      RelTableScan scan, List<VectorLayout> layouts, long boundTableId, long... bound) {
    List<String> rows = new ArrayList<>();
    try (DataChunk boundChunk = InMemoryReads.bound(boundTableId, bound);
        DataChunk out = InMemoryReads.chunk(layouts)) {
      scan.init(boundChunk.vector(0));
      int children;
      while ((children = scan.next(out)) >= 0) {
        assertEquals(children, out.rowCount());
        for (List<Object> row : InMemoryReads.rows(out)) {
          rows.add(row.toString());
        }
      }
    }
    rows.sort(null);
    return rows;
  }

  private static ColumnPredicateSet greaterThanZero() {
    return ColumnPredicateSet.of(List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN, 0)));
  }

  // ---------------------------------------------------------------------------------------------
  // Native node table.

  @Test
  void nativeNodeScanWritesNullRowsForRepeatedAbsentSlotsAcrossTheTailBatch() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(graphValuesDb(), "P")) {
      NodeTable table = opened.table();
      assertEquals(P_ROWS, table.cardinality());
      int id = nodeColumn(table, "id");
      List<Integer> projection = List.of(INTERNAL_ID, NODE_ABSENT, id, NODE_ABSENT);
      try (NodeTableScanState scan = TestReads.scan(table, projection)) {
        List<VectorLayout> layouts = scan.vectorLayouts();
        assertNull(layouts.get(1));
        assertNull(layouts.get(3));
        assertEquals(
            install(layouts, VectorLayout.utf8(true), VectorLayout.booleanLayout(true)),
            install(
                table.scanVectorLayouts(new int[] {INTERNAL_ID, NODE_ABSENT, id, NODE_ABSENT}),
                VectorLayout.utf8(true),
                VectorLayout.booleanLayout(true)));
        List<List<List<Object>>> batches =
            drain(
                scan, install(layouts, VectorLayout.utf8(true), VectorLayout.booleanLayout(true)));
        assertEquals(2, batches.size());
        assertEquals(2048, batches.get(0).size());
        assertEquals(P_ROWS - 2048, batches.get(1).size());
        long offset = 0;
        for (List<List<Object>> batch : batches) {
          for (List<Object> row : batch) {
            assertEquals(Arrays.asList(table.tableId() + ":" + offset, null, offset, null), row);
            offset++;
          }
        }
      }
    }
  }

  @Test
  void nativeNodeScanOfOnlyAbsentAndInternalIdSlotsReadsNoPage() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(graphValuesDb(), "P")) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan =
          TestReads.scan(table, List.of(INTERNAL_ID, NODE_ABSENT, NODE_ABSENT))) {
        List<List<List<Object>>> batches =
            drain(
                scan,
                install(
                    scan.vectorLayouts(),
                    VectorLayout.fixedWidth(8, true),
                    VectorLayout.utf8(true)));
        long rows = 0;
        for (List<List<Object>> batch : batches) {
          for (List<Object> row : batch) {
            assertNull(row.get(1));
            assertNull(row.get(2));
            rows++;
          }
        }
        assertEquals(P_ROWS, rows);
        assertEquals(0, scan.metrics().pagesRead());
      }
    }
  }

  @Test
  void nativeNodeScanRejectsAPushedPredicateOnAnAbsentSlot() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(graphValuesDb(), "P")) {
      NodeTable table = opened.table();
      int age = nodeColumn(table, "age");
      FormatException failure =
          assertThrows(
              FormatException.class,
              () ->
                  TestReads.scan(
                      table,
                      List.of(INTERNAL_ID, age, NODE_ABSENT),
                      Map.of(2, greaterThanZero()),
                      null));
      assertEquals("P: an absent column takes no pushed predicates", failure.getMessage());
      // The same predicate on the stored slot is accepted.
      TestReads.scan(
              table, List.of(INTERNAL_ID, age, NODE_ABSENT), Map.of(1, greaterThanZero()), null)
          .close();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Native relationship table.

  /** KNOWS(since DATE, w INT64) over P: edges i -> i+1 and i -> i+3 for every i divisible by 7. */
  private static List<String> expectedKnows(boolean forward, int boundLimit, long pTableId) {
    List<String> rows = new ArrayList<>();
    for (int i = 0; i < P_ROWS; i += 7) {
      for (int d : new int[] {1, 3}) {
        int j = (i + d) % P_ROWS;
        int bound = forward ? i : j;
        int neighbor = forward ? j : i;
        if (bound >= boundLimit) {
          continue;
        }
        Long w = (i + d) % 8 == 5 ? null : (long) (i * 10 + d);
        rows.add(Arrays.asList(pTableId + ":" + neighbor, null, w, null).toString());
      }
    }
    rows.sort(null);
    return rows;
  }

  @Test
  void nativeRelScanWritesNullRowsForRepeatedAbsentSlotsInBothDirections() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("graph-values-db", "KNOWS")) {
      RelTable table = opened.table();
      int w = relColumn(table, "w");
      List<Integer> projection = List.of(0, REL_ABSENT, w, REL_ABSENT);
      long[] bound = new long[2048];
      for (int i = 0; i < bound.length; i++) {
        bound[i] = i;
      }
      for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
        assertTrue(table.stores(direction), direction.name());
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table),
                direction,
                projection,
                null,
                null,
                TestReads.GOVERNOR,
                TestReads.SCOPE)) {
          List<VectorLayout> layouts = scan.vectorLayouts();
          assertEquals(4, layouts.size());
          assertNull(layouts.get(1));
          assertNull(layouts.get(3));
          assertEquals(VectorLayout.internalId(), layouts.get(0));
          List<String> rows =
              drain(
                  scan,
                  install(layouts, VectorLayout.utf8(true), VectorLayout.fixedWidth(4, true)),
                  table.srcTableId(),
                  bound);
          List<String> expected =
              expectedKnows(direction == RelDirection.FWD, bound.length, table.srcTableId());
          assertTrue(expected.size() > 500, "a partial batch of several hundred rows");
          assertEquals(expected, rows, direction.name());
        }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // In-memory node table.

  private static NodeTableSource inMemoryNodes(int rows) {
    Object[] ids = new Object[rows];
    Object[] names = new Object[rows];
    for (int i = 0; i < rows; i++) {
      ids[i] = (long) i;
      names[i] = "v" + i;
    }
    return InMemoryTables.builder(
            new TestCatalog()
                .node(
                    "N",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("s", LogicalTypeId.STRING)))
        .column("N", "id", ids)
        .column("N", "s", names)
        .build()
        .nodeTable("N");
  }

  @Test
  void inMemoryNodeScanWritesNullRowsForRepeatedAbsentSlotsAcrossTheTailBatch() {
    NodeTableSource table = inMemoryNodes(5000);
    List<Integer> projection = List.of(NODE_ABSENT, INTERNAL_ID, 1, NODE_ABSENT, 0);
    List<VectorLayout> expectedLayouts =
        Arrays.asList(
            null,
            VectorLayout.internalId(),
            VectorLayout.utf8(true),
            null,
            VectorLayout.fixedWidth(8, true));
    assertEquals(expectedLayouts, table.scanVectorLayouts(new int[] {-2, -1, 1, -2, 0}));
    try (NodeTableScan scan =
        table.scan(
            InMemoryReads.snapshot(),
            projection,
            Map.of(),
            null,
            null,
            new GovernedMemory(InMemoryReads.GOVERNOR, InMemoryReads.SCOPE))) {
      assertEquals(expectedLayouts, scan.vectorLayouts());
      List<List<List<Object>>> batches =
          drain(
              scan,
              install(
                  scan.vectorLayouts(), VectorLayout.utf8(true), VectorLayout.fixedWidth(2, true)));
      assertEquals(3, batches.size());
      assertEquals(2048, batches.get(0).size());
      assertEquals(2048, batches.get(1).size());
      assertEquals(904, batches.get(2).size());
      long offset = 0;
      for (List<List<Object>> batch : batches) {
        for (List<Object> row : batch) {
          assertEquals(
              Arrays.asList(null, table.tableId() + ":" + offset, "v" + offset, null, offset), row);
          offset++;
        }
      }
    }
  }

  /**
   * Absent slots installed with nested layouts: a struct of a string and a list, and a fixed-size
   * list of strings. Every row is null with null children, the string offsets stay at zero and the
   * list child stays empty, across a full batch and the tail.
   */
  @Test
  void inMemoryNodeScanWritesNestedNullRowsForAbsentSlots() {
    NodeTableSource table = inMemoryNodes(2100);
    VectorLayout struct =
        NestedVectors.layoutOf(
            LogicalType.struct(
                List.of(
                    new LogicalType.StructField("s", LogicalType.STRING),
                    new LogicalType.StructField("l", LogicalType.list(LogicalType.STRING)))));
    VectorLayout fixed = NestedVectors.layoutOf(LogicalType.array(LogicalType.STRING, 3));
    try (NodeTableScan scan =
            table.scan(
                InMemoryReads.snapshot(),
                List.of(NODE_ABSENT, 0, NODE_ABSENT),
                Map.of(),
                null,
                null,
                new GovernedMemory(InMemoryReads.GOVERNOR, InMemoryReads.SCOPE));
        DataChunk chunk = InMemoryReads.chunk(install(scan.vectorLayouts(), struct, fixed))) {
      List<Integer> batches = new ArrayList<>();
      long offset = 0;
      while (scan.next(chunk)) {
        int rows = chunk.rowCount();
        batches.add(rows);
        ValueVector structs = chunk.vector(0);
        ValueVector arrays = chunk.vector(2);
        for (int row = 0; row < rows; row++) {
          assertNull(NestedTestValues.read(structs.view(), row));
          assertNull(NestedTestValues.read(arrays.view(), row));
          assertTrue(!structs.child(0).view().isValid(row), "struct field " + row);
          assertTrue(!structs.child(1).view().isValid(row), "struct list " + row);
          for (int k = 0; k < 3; k++) {
            assertTrue(!arrays.child(0).view().isValid(row * 3 + k), "array element " + row);
          }
          assertEquals(offset, chunk.vector(1).view().getLong(row));
          offset++;
        }
        assertEquals(0, structs.child(0).view().utf8End(rows - 1), "no string bytes");
        assertEquals(0, structs.child(1).view().listEnd(rows - 1), "no list elements");
        assertEquals(0, arrays.child(0).view().utf8End(rows * 3 - 1), "no element bytes");
      }
      assertEquals(List.of(2048, 52), batches);
    }
  }

  @Test
  void inMemoryNodeScanRejectsAPushedPredicateOnAnAbsentSlot() {
    NodeTableSource table = inMemoryNodes(3);
    FormatException failure =
        assertThrows(
            FormatException.class,
            () ->
                table.scan(
                    InMemoryReads.snapshot(),
                    List.of(INTERNAL_ID, NODE_ABSENT),
                    Map.of(1, greaterThanZero()),
                    null,
                    null,
                    new GovernedMemory(InMemoryReads.GOVERNOR, InMemoryReads.SCOPE)));
    assertEquals("N: an absent column takes no pushed predicates", failure.getMessage());
  }

  // ---------------------------------------------------------------------------------------------
  // In-memory relationship table.

  @Test
  void inMemoryRelScanWritesNullRowsForRepeatedAbsentSlotsAcrossBatchesInBothDirections() {
    InMemoryTables.Builder builder =
        InMemoryTables.builder(
                new TestCatalog()
                    .node("N", "id", property("id", LogicalTypeId.INT64))
                    .rel(
                        "E",
                        "N",
                        "N",
                        StoredDirections.BOTH,
                        Multiplicity.MANY,
                        Multiplicity.MANY,
                        property("w", LogicalTypeId.INT64)))
            .column("N", "id", 0L, 1L, 2L);
    for (int i = 0; i < 3000; i++) {
      builder.edge("E", 1, i % 3, (long) i);
    }
    RelTableSource table = builder.build().relTable("E");
    List<Integer> projection = List.of(REL_ABSENT, 0, 2, REL_ABSENT);
    for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
      long[] bound = direction == RelDirection.FWD ? new long[] {1} : new long[] {0, 1, 2};
      try (RelTableScan scan =
              table.scan(
                  InMemoryReads.snapshot(),
                  direction,
                  projection,
                  null,
                  null,
                  InMemoryReads.MEMORY);
          DataChunk boundChunk = InMemoryReads.bound(0, bound);
          DataChunk out =
              InMemoryReads.chunk(
                  install(
                      scan.vectorLayouts(),
                      VectorLayout.utf8(true),
                      VectorLayout.booleanLayout(true)))) {
        assertEquals(
            Arrays.asList(null, VectorLayout.internalId(), VectorLayout.fixedWidth(8, true), null),
            scan.vectorLayouts());
        scan.init(boundChunk.vector(0));
        List<Integer> batchSizes = new ArrayList<>();
        List<Long> weights = new ArrayList<>();
        int children;
        while ((children = scan.next(out)) >= 0) {
          batchSizes.add(children);
          for (List<Object> row : InMemoryReads.rows(out)) {
            assertNull(row.get(0));
            assertNull(row.get(3));
            String neighbor = (String) row.get(1);
            long weight = (Long) row.get(2);
            long expectedNeighbor = direction == RelDirection.FWD ? weight % 3 : 1;
            assertEquals("0:" + expectedNeighbor, neighbor);
            weights.add(weight);
          }
        }
        if (direction == RelDirection.FWD) {
          assertEquals(List.of(2048, 952), batchSizes);
        } else {
          assertTrue(batchSizes.size() > 1, batchSizes.toString());
        }
        weights.sort(null);
        for (int i = 0; i < 3000; i++) {
          assertEquals(i, weights.get(i));
        }
      }
    }
  }
}
