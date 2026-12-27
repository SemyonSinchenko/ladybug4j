package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code exact-db} holds {@code INT128}, {@code UINT128} and {@code DECIMAL} columns of every
 * physical width in every form native writes: bit-packed at widths below and above 64, with a frame
 * of reference, all-negative, uncompressed (including {@code INT128_MIN}), constant with a non-zero
 * high word, and {@code UINT128} uncompressed, with nulls. The expected values are native's text,
 * which the generator verified against liblbug rows and its own 128-bit reference decoder. A
 * width-91 column holds 360 values per page, so scans start inside 32-value chunks and pages end on
 * partial chunks. Derived negative cases mutate a copy at offsets the manifest records.
 */
class ExactScanFixtureTest {

  private static final String DB = "exact-db";
  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 32, new MemoryMetrics());
  private static final MemoryScope SCOPE = MemoryScope.create("exact-scan", ScopeRole.QUERY);

  @Test
  void everyExactColumnEqualsNativeText() {
    for (String table : List.of("N", "X")) {
      List<List<String>> expected = expectedRows(table);
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, table)) {
        assertEquals(expected, scanText(opened.table()), table);
        assertEquals(0, opened.cache().status().outstandingPins());
      }
    }
  }

  /**
   * Native keeps each {@code INT128} segment's real minimum and maximum over its non-null values,
   * all 16 bytes, whatever the codec; a segment of only nulls stores zeros ({@code StorageValue} at
   * the pinned tag).
   */
  @Test
  void everyInt128SegmentsStatisticsAreItsBounds() {
    int checked = 0;
    for (String table : List.of("N", "X")) {
      List<List<String>> expected = expectedRows(table);
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, table)) {
        NodeTable nodeTable = opened.table();
        for (int c = 0; c < nodeTable.columnCount(); c++) {
          if (nodeTable.columnType(c).type().id()
              != io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId.INT128) {
            continue;
          }
          long row = 0;
          for (StorageMetadata.NodeGroupMetadata group : opened.storage().nodeGroups()) {
            StorageMetadata.ColumnChunk chunk = group.checkpointed().body().chunks().get(c);
            for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
              assertInt128Bounds(expected, c, row, segment, table + "." + c + " at row " + row);
              row += segment.numValues();
              checked++;
            }
          }
          assertEquals(expected.size(), row, table + "." + c);
        }
      }
    }
    assertTrue(checked >= 7, "checked " + checked + " INT128 segments");
  }

  private static void assertInt128Bounds(
      List<List<String>> expected,
      int column,
      long first,
      StorageMetadata.ColumnChunkData segment,
      String where) {
    java.math.BigInteger min = null;
    java.math.BigInteger max = null;
    for (long row = first; row < first + segment.numValues(); row++) {
      String text = expected.get(Math.toIntExact(row)).get(column);
      if (text != null) {
        java.math.BigInteger value = new java.math.BigInteger(text);
        min = min == null ? value : min.min(value);
        max = max == null ? value : max.max(value);
      }
    }
    StorageMetadata.CompressionMetadata compression = segment.metadata().compression();
    java.math.BigInteger zero = java.math.BigInteger.ZERO;
    assertEquals(min == null ? zero : min, signed(compression.min()), where + " min");
    assertEquals(max == null ? zero : max, signed(compression.max()), where + " max");
  }

  private static java.math.BigInteger signed(
      io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128 value) {
    return java.math.BigInteger.valueOf(value.high())
        .shiftLeft(64)
        .add(new java.math.BigInteger(Long.toUnsignedString(value.low())));
  }

  @Test
  void decimalColumnsKeepTheirPrecisionAndPhysicalType() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "N")) {
      NodeTable table = opened.table();
      for (int c = 0; c < table.columnCount(); c++) {
        LogicalType type = table.columnType(c).type();
        switch (table.columnName(c)) {
          case "d4_pack" -> assertDecimal(type, 4, 1, PhysicalTypeId.INT16);
          case "d9_pack" -> assertDecimal(type, 9, 2, PhysicalTypeId.INT32);
          case "d18_pack" -> assertDecimal(type, 18, 3, PhysicalTypeId.INT64);
          case "d38_pack" -> assertDecimal(type, 38, 10, PhysicalTypeId.INT128);
          default -> {}
        }
      }
    }
  }

  private static void assertDecimal(LogicalType type, int precision, int scale, PhysicalTypeId p) {
    assertEquals(LogicalType.decimal(precision, scale), type);
    assertEquals(p, type.physicalType());
  }

  @Test
  void theManifestRecordsEveryExactForm() {
    Map<String, Object> columns = columnsOf("N");
    assertEquals("INTEGER_BITPACKING", segment(columns, "h_small").get("codec"));
    assertTrue(number(segment(columns, "h_small"), "bitWidth") < 64);
    assertTrue(number(segment(columns, "h_wide"), "bitWidth") > 64);
    assertTrue(!"0".equals(segment(columns, "h_for").get("offset")));
    assertEquals("UNCOMPRESSED", segment(columns, "h_full").get("codec"));
    assertEquals("CONSTANT", segment(columns, "h_const").get("codec"));
    assertEquals("UNCOMPRESSED", segment(columns, "u_mix").get("codec"));
    assertEquals("UNCOMPRESSED", segment(columns, "u_rep").get("codec"));
    for (String width : List.of("d4", "d9", "d18", "d38")) {
      assertEquals("INTEGER_BITPACKING", segment(columns, width + "_pack").get("codec"));
      assertEquals(Boolean.TRUE, segment(columns, width + "_pack").get("hasNegative"));
      assertEquals("CONSTANT", segment(columns, width + "_const").get("codec"));
    }
  }

  @Test
  void aUint128SegmentDeclaringAnotherCodecFailsBeforePages(@TempDir Path directory)
      throws IOException {
    long codec = number(segment(columnsOf("N"), "u_mix"), "algorithmOffset");
    // 1 is INTEGER_BITPACKING, 3 is CONSTANT. A constant declaration over pages already fails the
    // zero-page rule of constant segments; both fail before any page is read.
    assertOpenFails(
        mutate(directory, "packed", codec, (byte) 1),
        "u_mix",
        "N column u_mix",
        "INTEGER_BITPACKING UINT128 segment");
    assertOpenFails(
        mutate(directory, "constant", codec, (byte) 3),
        "u_mix",
        "column 7",
        "constant segment must occupy zero pages");
    FormatException constant =
        assertThrows(
            FormatException.class,
            () -> Codecs.openWide(3, false, null, "N node group 0 column 7"));
    assertTrue(
        constant.getMessage().contains("CONSTANT UINT128 segment; native writes UNCOMPRESSED only"),
        constant.getMessage());
  }

  @Test
  void aFullWidthPackedInt128SegmentIsRejected() {
    // INT128_MIN makes native store the column uncompressed; a bit-packed declaration over the
    // same statistics is a full-width layout native never writes.
    io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128 min =
        new io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128(0, Long.MIN_VALUE);
    io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128 max =
        new io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128(5, 0);
    assertEquals(128, Codecs.wideBitpackInfo(min, max).bitWidth());
    io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128 big =
        new io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128(0, 1L << 62);
    io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128 negative =
        new io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128(0, -(1L << 62) - 1);
    assertEquals(128, Codecs.wideBitpackInfo(negative, big).bitWidth());
  }

  private static void assertOpenFails(Path path, String column, String where, String reason) {
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> {
              try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(path, "N")) {
                NodeTable table = opened.table();
                for (int c = 0; c < table.columnCount(); c++) {
                  if (table.columnName(c).equals(column)) {
                    // Codecs open with the chunked group, before its first page read.
                    try (NodeTableScanState scan = TestReads.scan(table, List.of(c))) {
                      DataChunk chunk = chunkFor(scan);
                      try {
                        scan.next(chunk);
                      } finally {
                        chunk.close();
                      }
                    }
                  }
                }
              }
            });
    assertTrue(failure.getMessage().contains(where), failure.getMessage());
    assertTrue(failure.getMessage().contains(reason), failure.getMessage());
  }

  private static Path mutate(Path directory, String name, long offset, byte replacement)
      throws IOException {
    Path copy = directory.resolve(name).resolve(DB);
    Files.createDirectories(copy.getParent());
    byte[] bytes = Files.readAllBytes(NodeScanFixtures.db(DB));
    bytes[Math.toIntExact(offset)] = replacement;
    Files.write(copy, bytes);
    return copy;
  }

  /** Every row of the table as native's text: integers, and decimals with their point. */
  private static List<List<String>> scanText(NodeTable table) {
    List<Integer> columns = new ArrayList<>();
    for (int c = 0; c < table.columnCount(); c++) {
      columns.add(c);
    }
    List<List<String>> rows = new ArrayList<>();
    try (NodeTableScanState scan = TestReads.scan(table, columns)) {
      DataChunk chunk = chunkFor(scan);
      try {
        while (scan.next(chunk)) {
          for (int i = 0; i < chunk.rowCount(); i++) {
            List<String> row = new ArrayList<>();
            for (int c = 0; c < columns.size(); c++) {
              row.add(text(chunk.vector(c), i, table.columnType(c).type()));
            }
            rows.add(row);
          }
        }
      } finally {
        chunk.close();
      }
    }
    return rows;
  }

  private static String text(ValueVector vector, int row, LogicalType type) {
    if (vector.isNull(row)) {
      return null;
    }
    return switch (type.id()) {
      case SERIAL -> Long.toString(vector.getLong(row));
      case INT128 -> Int128Math.toString(vector.int128Low(row), vector.int128High(row));
      case UINT128 -> Int128Math.toUnsignedString(vector.int128Low(row), vector.int128High(row));
      case DECIMAL -> {
        int scale = ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale();
        yield switch (type.physicalType()) {
          case INT16 ->
              Int128Math.toDecimalString(vector.getShort(row), vector.getShort(row) >> 15, scale);
          case INT32 ->
              Int128Math.toDecimalString(vector.getInt(row), vector.getInt(row) >> 31, scale);
          case INT64 ->
              Int128Math.toDecimalString(vector.getLong(row), vector.getLong(row) >> 63, scale);
          default ->
              Int128Math.toDecimalString(vector.int128Low(row), vector.int128High(row), scale);
        };
      }
      default -> throw new AssertionError(type);
    };
  }

  @SuppressWarnings("unchecked")
  private static List<List<String>> expectedRows(String table) {
    Map<String, Object> doc =
        (Map<String, Object>)
            NodeScanFixtures.MiniJson.parse(
                NodeScanFixtures.root().resolve(DB + "/expected-values.json"));
    assertEquals("ladybug4j.exact-scan-expected-values/1", doc.get("schema"));
    Map<String, Object> entry =
        (Map<String, Object>) ((Map<String, Object>) doc.get("tables")).get(table);
    List<List<String>> rows = new ArrayList<>();
    for (Object row : (List<Object>) entry.get("rows")) {
      List<String> values = new ArrayList<>();
      for (Object value : (List<Object>) row) {
        values.add((String) value);
      }
      rows.add(values);
    }
    return rows;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> columnsOf(String table) {
    Map<String, Object> databases =
        (Map<String, Object>) ((Map<String, Object>) NodeScanFixtures.manifest()).get("databases");
    Map<String, Object> facts =
        (Map<String, Object>) ((Map<String, Object>) databases.get(DB)).get("chunkFacts");
    return (Map<String, Object>) facts.get(table);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> segment(Map<String, Object> columns, String column) {
    List<Object> segments =
        (List<Object>) ((Map<String, Object>) columns.get(column)).get("segments");
    return (Map<String, Object>) segments.getFirst();
  }

  private static long number(Map<String, Object> facts, String key) {
    return ((Number) facts.get(key)).longValue();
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
