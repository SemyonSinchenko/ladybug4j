package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Change 112 task 3.4 (narrowed): every string leaf of a nested list column checks its own output
 * domain before a write. Map cancellation and denied child growth are in {@link
 * StructScanMemoryTest}.
 */
class MultiStringLeafScanTest {

  private static final LogicalType STRING = LogicalType.STRING;
  private static final LogicalType INNER =
      LogicalType.struct(List.of(new StructField("d", STRING)));
  private static final LogicalType ELEMENT =
      LogicalType.struct(
          List.of(
              new StructField("a", STRING),
              new StructField("b", LogicalType.list(STRING)),
              new StructField("c", INNER)));
  private static final LogicalType LIST_STRUCT = LogicalType.list(ELEMENT);
  private static final LogicalType LONG_MAP = LogicalType.map(LogicalType.INT64, LogicalType.INT64);

  private static CatalogSnapshot catalog(LogicalType type) {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "N", "id", property("id", LogicalTypeId.INT64), property("v", LogicalTypeId.STRING))
            .build();
    return InMemoryTables.withPropertyType(catalog, "N", "v", type);
  }

  private static InMemoryTables table(LogicalType type, List<Object> values) {
    Object[] ids = new Object[values.size()];
    for (int i = 0; i < ids.length; i++) {
      ids[i] = (long) i;
    }
    return InMemoryTables.builder(catalog(type))
        .column("N", "id", ids)
        .column("N", "v", values.toArray())
        .build();
  }

  private static List<Object> scanValues(NodeTableSource table, List<Integer> columns) {
    List<Object> out = new ArrayList<>();
    try (NodeTableScan scan =
        table.scan(
            InMemoryReads.snapshot(),
            columns,
            Map.of(),
            null,
            null,
            InMemoryReads.GOVERNOR,
            InMemoryReads.SCOPE)) {
      try (DataChunk chunk = InMemoryReads.chunk(scan.vectorLayouts())) {
        while (scan.next(chunk)) {
          out.addAll(NestedTestValues.readAll(chunk.vector(0).view()));
        }
      }
    }
    return out;
  }

  @Test
  void aListOfStructWithSeveralStringLeavesScansItsValues() {
    List<Object> values =
        list(
            list(struct("a", list("bbb", "bb"), struct("dd"))),
            null,
            list(struct((Object) null, list(), struct((Object) null))),
            list(struct("", list("x"), struct("y"))));
    try (InMemoryTables tables = table(LIST_STRUCT, values)) {
      assertEquals(values, scanValues(tables.nodeTable("N"), List.of(1)));
    }
  }

  @Test
  void theSecondStringLeafFailsTheDomainCheckOnAScannedMorsel() {
    List<Object> values = list(list(struct("a", list("bbb", "bb"), struct("dd"))));
    try (InMemoryTables tables = table(LIST_STRUCT, values)) {
      NodeTableSource table = tables.nodeTable("N");
      try (NodeTableScan scan =
          table.scan(
              InMemoryReads.snapshot(),
              List.of(1),
              Map.of(),
              null,
              null,
              InMemoryReads.GOVERNOR,
              InMemoryReads.SCOPE)) {
        try (DataChunk chunk = InMemoryReads.chunk(scan.vectorLayouts())) {
          assertTrue(scan.next(chunk));
          // The first leaf holds one byte and the second five; limit 2 passes the first and fails
          // the second before any write, proving the non-first leaf is checked.
          UnsupportedFeatureException failure =
              assertThrows(
                  UnsupportedFeatureException.class,
                  () -> ListColumn.verifyUtf8Domains(chunk.vector(0), 1, 2, "N.v"));
          assertTrue(failure.getMessage().contains("UTF-8 offset limit"), failure.getMessage());
          ListColumn.verifyUtf8Domains(chunk.vector(0), 1, 1000, "N.v");
        }
      }
    }
  }
}
