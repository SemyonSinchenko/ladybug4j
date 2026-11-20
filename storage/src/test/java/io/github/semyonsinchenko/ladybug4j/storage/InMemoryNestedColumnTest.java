package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Nested in-memory node columns: complete parameterized types frozen into native stores at build,
 * detached from caller input, scanned through the production vector hierarchy and the shared nested
 * copy operations with independent parent selections, a row-count-independent steady-state batch
 * budget, and released by closing their tables.
 */
class InMemoryNestedColumnTest {

  private static final LogicalType INT64 = LogicalType.INT64;
  private static final LogicalType STRING = LogicalType.STRING;
  private static final LogicalType LIST_INT64 = LogicalType.list(INT64);
  private static final LogicalType ARRAY_STRING = LogicalType.array(STRING, 2);
  private static final LogicalType STRUCT_AB =
      LogicalType.struct(
          List.of(new StructField("a", INT64), new StructField("b", LogicalType.list(STRING))));
  private static final LogicalType MAP_STRING_INT64 = LogicalType.map(STRING, INT64);
  private static final LogicalType UNION_IS =
      LogicalType.union(List.of(new StructField("i", INT64), new StructField("s", STRING)));
  private static final LogicalType DEEP =
      LogicalType.list(
          LogicalType.struct(
              List.of(
                  new StructField("x", LogicalType.list(LIST_INT64)),
                  new StructField("u", UNION_IS))));

  /** Per-batch write-view shells of one nested schema node, independent of rows. */
  private static final long NODE_VIEW_BUDGET_BYTES = 256;

  private static final String[] NESTED = {"l", "a", "s", "m", "u", "n"};
  private static final LogicalType[] TYPES = {
    LIST_INT64, ARRAY_STRING, STRUCT_AB, MAP_STRING_INT64, UNION_IS, DEEP
  };

  /** Node table N(id INT64, l, a, s, m, u, n) with every nested property of its complete type. */
  private static CatalogSnapshot catalog() {
    TestCatalog schema = new TestCatalog();
    List<TestCatalog.Property> properties = new ArrayList<>();
    properties.add(property("id", LogicalTypeId.INT64));
    for (String name : NESTED) {
      // Test catalogs declare scan types only; the placeholder is retyped below.
      properties.add(property(name, LogicalTypeId.STRING));
    }
    CatalogSnapshot catalog =
        schema.node("N", "id", properties.toArray(new TestCatalog.Property[0])).build();
    for (int i = 0; i < NESTED.length; i++) {
      catalog = InMemoryTables.withPropertyType(catalog, "N", NESTED[i], TYPES[i]);
    }
    return catalog;
  }

  /** Six rows per form, with nulls at every level, empty children, and null union members. */
  private static List<List<Object>> values() {
    List<Object> lists = list(list(1L, 2L), list(), null, list((Object) null), list(-5L), list());
    List<Object> arrays =
        list(list("x", "y"), null, list(null, ""), list("p", "q"), list("", null), null);
    List<Object> structs =
        list(
            struct(7L, list("seven")),
            struct(null, list()),
            null,
            struct(8L, null),
            struct(null, list(null, "b")),
            struct(9L, list()));
    List<Object> maps =
        list(
            list(struct("k", 1L)),
            list(),
            null,
            list(struct("a", 2L), struct("b", null)),
            list(struct("", 0L)),
            list());
    List<Object> unions =
        list(union(0, 5L), union(1, "why"), null, union(1, ""), union(0, -1L), null);
    List<Object> deep =
        list(
            list(struct(list(list(1L, 2L), list()), union(0, 3L))),
            list(),
            null,
            list(null, struct(null, union(1, "s")), struct(list((Object) null), null)),
            list(struct(list(), union(1, ""))),
            list(struct(list(list(4L)), union(0, 4L)), struct(list(), union(0, 5L))));
    return List.of(lists, arrays, structs, maps, unions, deep);
  }

  private static InMemoryTables.Builder builder(
      CatalogSnapshot catalog, List<List<Object>> values) {
    int rows = values.getFirst().size();
    Object[] ids = new Object[rows];
    for (int i = 0; i < rows; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog).column("N", "id", ids);
    for (int i = 0; i < NESTED.length; i++) {
      builder.column("N", NESTED[i], values.get(i).toArray());
    }
    return builder;
  }

  private static NodeTableScan scan(NodeTableSource table, List<Integer> columns, SemiMask mask) {
    return table.scan(
        InMemoryReads.snapshot(),
        columns,
        Map.of(),
        mask,
        null,
        InMemoryReads.GOVERNOR,
        InMemoryReads.SCOPE);
  }

  /** Every scanned value per projected slot, over all batches. */
  private static List<List<Object>> scanColumns(NodeTableScan scan, int slots) {
    List<List<Object>> columns = new ArrayList<>();
    for (int slot = 0; slot < slots; slot++) {
      columns.add(new ArrayList<>());
    }
    try (DataChunk chunk = InMemoryReads.chunk(scan.vectorLayouts())) {
      while (scan.next(chunk)) {
        for (int slot = 0; slot < slots; slot++) {
          columns.get(slot).addAll(NestedTestValues.readAll(chunk.vector(slot).view()));
        }
      }
    }
    return columns;
  }

  private static List<Integer> nestedProjection() {
    List<Integer> projection = new ArrayList<>();
    for (int column = 1; column <= NESTED.length; column++) {
      projection.add(column);
    }
    return projection;
  }

  @Test
  void everyNestedFormScansItsFrozenValuesThroughNestedLayouts() {
    List<List<Object>> values = values();
    try (InMemoryTables tables = builder(catalog(), values).build()) {
      NodeTableSource table = tables.nodeTable("N");
      for (int i = 0; i < NESTED.length; i++) {
        assertEquals(TYPES[i], table.columnType(i + 1).type(), NESTED[i]);
      }
      try (NodeTableScan scan = scan(table, nestedProjection(), null)) {
        for (int i = 0; i < NESTED.length; i++) {
          assertEquals(NestedVectors.layoutOf(TYPES[i]), scan.vectorLayouts().get(i), NESTED[i]);
        }
        assertEquals(values, scanColumns(scan, NESTED.length));
      }
      assertEquals(values.get(5).get(3), tables.value("N", "n", 3));
      assertTrue(tables.nestedStoreBytes() > 0);
    }
  }

  @Test
  void callerInputMutatedAfterBuildDoesNotChangeScannedValues() {
    List<Object> inner = new ArrayList<>(List.of(1L, 2L));
    List<Object> second = new ArrayList<>(List.of(3L));
    Object[] given = {inner, second, null};
    List<Object> expected = list(list(1L, 2L), list(3L), null);
    CatalogSnapshot catalog =
        InMemoryTables.withPropertyType(
            new TestCatalog()
                .node(
                    "N",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("l", LogicalTypeId.STRING))
                .build(),
            "N",
            "l",
            LIST_INT64);
    try (InMemoryTables tables =
        InMemoryTables.builder(catalog)
            .column("N", "id", 0L, 1L, 2L)
            .column("N", "l", given)
            .build()) {
      inner.set(0, 99L);
      inner.add(100L);
      second.clear();
      given[2] = list(7L);
      NodeTableSource table = tables.nodeTable("N");
      for (int repeat = 0; repeat < 3; repeat++) {
        try (NodeTableScan scan = scan(table, List.of(1), null)) {
          assertEquals(List.of(expected), scanColumns(scan, 1));
        }
      }
    }
  }

  @Test
  void deletedRowsAndSemiMasksSelectParentsIndependently() {
    List<List<Object>> values = values();
    try (InMemoryTables tables = builder(catalog(), values).deleted("N", 1, 4).build()) {
      NodeTableSource table = tables.nodeTable("N");
      SemiMask mask = TestSemiMasks.create(6);
      mask.mask(3);
      mask.mask(5);
      mask.mask(1);
      mask.enable();
      List<Integer> all = nestedProjection();
      // Two scans over the same stores open together and select different parents.
      try (NodeTableScan visible = scan(table, all, null);
          NodeTableScan masked = scan(table, all, mask)) {
        List<List<Object>> maskedColumns = scanColumns(masked, NESTED.length);
        List<List<Object>> visibleColumns = scanColumns(visible, NESTED.length);
        for (int i = 0; i < NESTED.length; i++) {
          List<Object> column = values.get(i);
          assertEquals(
              list(column.get(0), column.get(2), column.get(3), column.get(5)),
              visibleColumns.get(i),
              NESTED[i]);
          assertEquals(list(column.get(3), column.get(5)), maskedColumns.get(i), NESTED[i]);
        }
      }
    }
  }

  @Test
  void anEmptyNestedColumnScansNothing() {
    try (InMemoryTables tables = InMemoryTables.builder(catalog()).build()) {
      try (NodeTableScan scan = scan(tables.nodeTable("N"), nestedProjection(), null)) {
        assertEquals(
            List.of(List.of(), List.of(), List.of(), List.of(), List.of(), List.of()),
            scanColumns(scan, NESTED.length));
      }
    }
  }

  @Test
  void closingTheTablesReleasesTheStoresAndLaterScansFail() {
    InMemoryTables tables = builder(catalog(), values()).build();
    assertTrue(tables.nestedStoreBytes() > 0);
    tables.close();
    tables.close();
    assertEquals(0, tables.nestedStoreBytes());
    assertThrows(
        IllegalStateException.class, () -> scan(tables.nodeTable("N"), nestedProjection(), null));
  }

  @Test
  void valuesThatDoNotFitTheTypeFailTheBuild() {
    CatalogSnapshot catalog =
        InMemoryTables.withPropertyType(
            new TestCatalog()
                .node(
                    "N",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("s", LogicalTypeId.STRING))
                .build(),
            "N",
            "s",
            STRUCT_AB);
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                InMemoryTables.builder(catalog)
                    .column("N", "id", 0L)
                    .column("N", "s", "not a struct")
                    .build());
    assertTrue(failure.getMessage().contains("table N property s"), failure.getMessage());
  }

  @Test
  void onlyNodePropertiesAreRetyped() {
    CatalogSnapshot base =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel("E", "N", "N", property("w", LogicalTypeId.INT64))
            .build();
    // Relationship properties stay scalar in in-memory tables.
    assertThrows(
        IllegalArgumentException.class,
        () -> InMemoryTables.withPropertyType(base, "E", "w", LIST_INT64));
  }

  /** One nested-scan batch per call; the range reopens when drained. */
  private static final class NestedBatch implements Runnable {
    private final NodeTableScan scan;
    private final DataChunk chunk;
    private final long end;
    long rows;

    NestedBatch(NodeTableScan scan, DataChunk chunk, long end) {
      this.scan = scan;
      this.chunk = chunk;
      this.end = end;
    }

    @Override
    public void run() {
      if (!scan.next(chunk)) {
        scan.openRange(0, end);
        scan.next(chunk);
      }
      rows += chunk.rowCount();
    }
  }

  /** {@code rows} rows cycling the six sample rows of every form. */
  private static long batchBytes(int rows, long[] scanned) {
    List<List<Object>> sample = values();
    List<List<Object>> values = new ArrayList<>();
    for (List<Object> column : sample) {
      List<Object> cycled = new ArrayList<>(rows);
      for (int row = 0; row < rows; row++) {
        cycled.add(column.get(row % column.size()));
      }
      values.add(cycled);
    }
    try (InMemoryTables tables = builder(catalog(), values).build()) {
      NodeTableSource table = tables.nodeTable("N");
      try (NodeTableScan scan = scan(table, nestedProjection(), null);
          DataChunk chunk = InMemoryReads.chunk(scan.vectorLayouts())) {
        NestedBatch batch = new NestedBatch(scan, chunk, table.cardinality());
        long bytes = AllocationBudget.bytesPerIteration(batch);
        scanned[0] = batch.rows;
        return bytes;
      }
    }
  }

  @Tag("allocation")
  @Test
  void repeatedNestedScanBatchesAllocateNoObjectPerValue() {
    long[] fewRows = new long[1];
    long[] manyRows = new long[1];
    long few = batchBytes(16, fewRows);
    long many = batchBytes(8192, manyRows);
    AllocationBudget.assertRowCountIndependent("in-memory nested node scan", few, many, 64);
    int nodes = 0;
    for (LogicalType type : TYPES) {
      nodes += NestedVectors.layoutOf(type).nodeCount();
    }
    // The shared copy opens one write view per schema node and batch: a schema-sized constant.
    long budget = NodeTableScanState.SCAN_STATE_BUDGET_BYTES + NODE_VIEW_BUDGET_BYTES * nodes;
    assertTrue(
        many <= budget,
        "in-memory nested node scan allocated " + many + " heap bytes per batch, budget " + budget);
    assertTrue(manyRows[0] > fewRows[0] * 100, "the large scan emits full batches");
  }
}
