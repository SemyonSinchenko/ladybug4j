package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Change 121: every integer width and SERIAL of {@code int-widths-db} decodes its native values.
 * Table {@code I} holds one column per width and packing case (positive range with offset,
 * all-negative and mixed-sign ranges with sign extension, full width stored uncompressed, and a
 * constant), nulls in every column, and checkpointed deletes; table {@code K} holds one row, so its
 * SERIAL chunk is constant. The expected values are the recipe values the generator verified
 * against native's rows and its byte-level decode.
 */
class IntWidthsScanFixtureTest {

  private static final String DB = "int-widths-db";
  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 32, new MemoryMetrics());
  private static final MemoryScope SCOPE = MemoryScope.create("int-widths-scan", ScopeRole.QUERY);

  @Test
  void everyIntegerWidthAndSerialEqualsTheNativeValue() {
    Expected expected = expected();
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "I")) {
      NodeTable table = opened.table();
      assertEquals(expected.types().size(), table.columnCount());
      for (int c = 0; c < table.columnCount(); c++) {
        assertEquals(expected.types().get(c), table.columnType(c).type().id(), table.columnName(c));
      }
      List<Integer> columns = new ArrayList<>();
      columns.add(NodeTable.INTERNAL_ID_COLUMN_ID);
      for (int c = 0; c < table.columnCount(); c++) {
        columns.add(c);
      }
      try (NodeTableScanState scan = TestReads.scan(table, columns)) {
        DataChunk chunk = chunkFor(scan);
        try {
          int row = 0;
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++, row++) {
              List<String> want = expected.rows().get(row);
              InternalId id = chunk.vector(0).getId(i);
              // SERIAL ids equal row offsets in this fixture; deleted offsets leave gaps.
              assertEquals(Long.parseLong(want.get(0)), id.offset(), "offset row " + row);
              for (int c = 0; c < want.size(); c++) {
                assertEquals(
                    want.get(c),
                    read(chunk.vector(c + 1), i, expected.types().get(c)),
                    table.columnName(c) + " row " + row);
              }
            }
          }
          assertEquals(expected.rows().size(), row);
          assertTrue(scan.metrics().rowsDroppedByVisibility() >= 40);
        } finally {
          chunk.close();
        }
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @Test
  void aOneRowSerialChunkIsConstant() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "K")) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0, 1))) {
        DataChunk chunk = chunkFor(scan);
        try {
          assertTrue(scan.next(chunk));
          assertEquals(1, chunk.rowCount());
          assertEquals("0", read(chunk.vector(0), 0, LogicalTypeId.SERIAL));
          assertEquals("7", read(chunk.vector(1), 0, LogicalTypeId.INT8));
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void theManifestRecordsEveryPackingCasePerWidth() {
    Map<String, Object> databases =
        (Map<String, Object>) ((Map<String, Object>) NodeScanFixtures.manifest()).get("databases");
    Map<String, Object> chunkFacts =
        (Map<String, Object>) ((Map<String, Object>) databases.get(DB)).get("chunkFacts");
    Map<String, Object> columns = (Map<String, Object>) chunkFacts.get("I");
    for (String type :
        List.of("INT64", "INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      String prefix = type.toLowerCase(java.util.Locale.ROOT) + "_";
      assertEquals("INTEGER_BITPACKING", codec(columns, prefix + "pos"), type);
      assertEquals("UNCOMPRESSED", codec(columns, prefix + "full"), type);
      assertEquals("CONSTANT", codec(columns, prefix + "const"), type);
      if (type.startsWith("INT")) {
        assertEquals("INTEGER_BITPACKING", codec(columns, prefix + "neg"), type);
        assertEquals("INTEGER_BITPACKING", codec(columns, prefix + "mix"), type);
      }
    }
    assertEquals("INTEGER_BITPACKING", codec(columns, "id"));
    assertEquals("CONSTANT", codec((Map<String, Object>) chunkFacts.get("K"), "id"));
  }

  @SuppressWarnings("unchecked")
  private static String codec(Map<String, Object> columns, String column) {
    List<Object> segments =
        (List<Object>) ((Map<String, Object>) columns.get(column)).get("segments");
    return (String) ((Map<String, Object>) segments.getFirst()).get("codec");
  }

  /** The decoded value as a decimal string, sign-extended or zero-extended by its type. */
  private static String read(ValueVector vector, int row, LogicalTypeId type) {
    if (vector.isNull(row)) {
      return null;
    }
    return switch (type) {
      case INT64, SERIAL -> Long.toString(vector.getLong(row));
      case INT32 -> Integer.toString(vector.getInt(row));
      case INT16 -> Short.toString(vector.getShort(row));
      case INT8 -> Byte.toString(vector.getByte(row));
      case UINT64 -> Long.toUnsignedString(vector.getLong(row));
      case UINT32 -> Integer.toUnsignedString(vector.getInt(row));
      case UINT16 -> Integer.toString(Short.toUnsignedInt(vector.getShort(row)));
      case UINT8 -> Integer.toString(Byte.toUnsignedInt(vector.getByte(row)));
      default -> throw new AssertionError(type);
    };
  }

  private record Expected(List<LogicalTypeId> types, List<List<String>> rows) {}

  @SuppressWarnings("unchecked")
  private static Expected expected() {
    Map<String, Object> doc =
        (Map<String, Object>)
            NodeScanFixtures.MiniJson.parse(
                NodeScanFixtures.root().resolve(DB + "/expected-values.json"));
    assertEquals("ladybug4j.int-widths-scan-expected-values/1", doc.get("schema"));
    List<LogicalTypeId> types = new ArrayList<>();
    for (Object column : (List<Object>) doc.get("columns")) {
      types.add(LogicalTypeId.valueOf((String) ((List<Object>) column).get(1)));
    }
    List<List<String>> rows = new ArrayList<>();
    for (Object row : (List<Object>) doc.get("rows")) {
      List<String> values = new ArrayList<>();
      for (Object value : (List<Object>) row) {
        // Committed as decimal strings; normalize so a leading sign or zero cannot differ.
        values.add(value == null ? null : new BigInteger((String) value).toString());
      }
      rows.add(values);
    }
    return new Expected(types, rows);
  }

  private static DataChunk chunkFor(NodeTableScanState scan) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, GOVERNOR, SCOPE);
    for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              scan.vectorLayouts().get(slot), chunk.capacity(), chunk.state(), GOVERNOR, SCOPE));
    }
    return chunk;
  }
}
