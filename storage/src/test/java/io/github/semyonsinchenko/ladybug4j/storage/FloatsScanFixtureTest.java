package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code floats-db} holds {@code FLOAT} and {@code DOUBLE} columns in every form native writes:
 * uncompressed, constant, and ALP with a bit-packed or constant child, without exceptions and with
 * exceptions on several pages, with nulls. The expected values are raw IEEE bits the generator
 * verified against native's liblbug rows and its own ALP reference decoder. Derived negative cases
 * mutate a copy of the database at offsets the manifest records.
 */
class FloatsScanFixtureTest {

  private static final String DB = "floats-db";
  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 32, new MemoryMetrics());
  private static final MemoryScope SCOPE = MemoryScope.create("floats-scan", ScopeRole.QUERY);

  @Test
  void everyFloatingColumnEqualsTheNativeBits() {
    for (String table : List.of("F", "S")) {
      Expected expected = expected(table);
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, table)) {
        assertEquals(expected.rows(), scanBits(opened.table(), expected.types()), table);
        assertEquals(0, opened.cache().status().outstandingPins());
      }
    }
  }

  /**
   * Native keeps each floating segment's real minimum and maximum as doubles in its statistics,
   * whatever the codec: nulls and NaN are skipped, a segment of only NaN stores NaN, and the upper
   * eight bytes of the 16-byte slot stay zero ({@code StorageValue}, {@code getMinMaxStorageValue}
   * at the pinned tag). A {@code FLOAT} bound is the float value widened.
   */
  @Test
  void everyFloatingSegmentsStatisticsAreItsNonNaNBounds() {
    for (String table : List.of("F", "S")) {
      Expected expected = expected(table);
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, table)) {
        int checked = 0;
        for (int c = 1; c < expected.types().size(); c++) {
          LogicalTypeId type = expected.types().get(c);
          long row = 0;
          for (StorageMetadata.NodeGroupMetadata group : opened.storage().nodeGroups()) {
            StorageMetadata.ColumnChunk chunk = group.checkpointed().body().chunks().get(c);
            for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
              String where = table + "." + c + " segment at row " + row;
              assertSegmentBounds(expected, c, type, row, segment, where);
              row += segment.numValues();
              checked++;
            }
          }
          assertEquals(expected.rows().size(), row, table + "." + c);
        }
        assertTrue(checked >= expected.types().size() - 1, table + " checked " + checked);
      }
    }
  }

  private static void assertSegmentBounds(
      Expected expected,
      int column,
      LogicalTypeId type,
      long first,
      StorageMetadata.ColumnChunkData segment,
      String where) {
    double min = Double.NaN;
    double max = Double.NaN;
    boolean anyValue = false;
    for (long row = first; row < first + segment.numValues(); row++) {
      String bits = expected.rows().get(Math.toIntExact(row)).get(column);
      if (bits == null) {
        continue;
      }
      anyValue = true;
      double value =
          type == LogicalTypeId.DOUBLE
              ? Double.longBitsToDouble(Long.parseUnsignedLong(bits, 16))
              : Float.intBitsToFloat(Integer.parseUnsignedInt(bits, 16));
      if (Double.isNaN(value)) {
        continue;
      }
      min = Double.isNaN(min) ? value : Math.min(min, value);
      max = Double.isNaN(max) ? value : Math.max(max, value);
    }
    StorageMetadata.CompressionMetadata compression = segment.metadata().compression();
    assertEquals(0, compression.min().high(), where + " min upper bytes");
    assertEquals(0, compression.max().high(), where + " max upper bytes");
    double storedMin = Double.longBitsToDouble(compression.min().low());
    double storedMax = Double.longBitsToDouble(compression.max().low());
    if (!anyValue) {
      assertEquals(0, compression.min().low(), where + " empty segment min");
      assertEquals(0, compression.max().low(), where + " empty segment max");
    } else if (Double.isNaN(min)) {
      assertTrue(Double.isNaN(storedMin) && Double.isNaN(storedMax), where + " only NaN");
    } else {
      // Compared as values: native keeps whichever of -0.0 and 0.0 came first.
      assertTrue(min == storedMin, where + " min " + min + " stored " + storedMin);
      assertTrue(max == storedMax, where + " max " + max + " stored " + storedMax);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void theManifestRecordsEveryFloatingForm() {
    Map<String, Object> columns = (Map<String, Object>) chunkFacts().get("F");
    for (String prefix : List.of("d_", "f_")) {
      assertEquals("UNCOMPRESSED", segment(columns, prefix + "unc").get("codec"));
      assertEquals("CONSTANT", segment(columns, prefix + "const").get("codec"));
      assertEquals("CONSTANT", segment(columns, prefix + "constchild").get("childCodec"));
      assertEquals("CONSTANT", segment(columns, prefix + "zero").get("childCodec"));
      assertEquals("INTEGER_BITPACKING", segment(columns, prefix + "alp").get("childCodec"));
      assertTrue(((Number) segment(columns, prefix + "alp").get("nullCount")).intValue() > 0);
      assertEquals(
          0, ((Number) segment(columns, prefix + "noexc").get("exceptionCount")).intValue());
    }
    // Exceptions on several pages: 341 DOUBLE or 512 FLOAT records fill one page.
    assertTrue(((Number) segment(columns, "d_manyexc").get("exceptionCount")).intValue() > 341);
    assertTrue(((Number) segment(columns, "f_manyexc").get("exceptionCount")).intValue() > 512);
  }

  @Test
  void corruptAlpMetadataFailsBeforeValues(@TempDir Path directory) throws IOException {
    Map<String, Object> facts = segment(columnsOf("F"), "d_manyexc");
    long algorithm = ((Number) facts.get("algorithmOffset")).longValue();
    Path exponent = mutate(directory, "exponent", algorithm + 1, new byte[] {19});
    assertScanFails(exponent, "ALP exponent 19 exceeds the maximum 18");
    Path count = mutate(directory, "count", algorithm + 3, le32(1025));
    assertScanFails(count, "ALP exception count 1025 exceeds the exception capacity 1024");
  }

  @Test
  void corruptExceptionRecordsFailDecoding(@TempDir Path directory) throws IOException {
    // d_manyexc: DOUBLE records are 12 bytes, the value then a u32 position.
    long firstRecord = exceptionPageStart("d_manyexc") * NativeFormat.PAGE_SIZE;
    byte[] original = Files.readAllBytes(NodeScanFixtures.db(DB));
    int firstPosition =
        ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN).getInt((int) firstRecord + 8);
    Path duplicate = mutate(directory, "duplicate", firstRecord + 12 + 8, le32(firstPosition));
    assertScanFails(duplicate, "does not follow position " + firstPosition);
    Path beyond = mutate(directory, "beyond", firstRecord + 12 + 8, le32(3000));
    assertScanFails(beyond, "lies past the segment's 3000 values");
  }

  private static void assertScanFails(Path path, String reason) {
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> {
              try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(path, "F")) {
                scanBits(opened.table(), expected("F").types());
              }
            });
    assertTrue(failure.getMessage().contains(reason), failure.getMessage());
  }

  private static Path mutate(Path directory, String name, long offset, byte[] replacement)
      throws IOException {
    Path copy = directory.resolve(name).resolve(DB);
    Files.createDirectories(copy.getParent());
    byte[] bytes = Files.readAllBytes(NodeScanFixtures.db(DB));
    System.arraycopy(replacement, 0, bytes, Math.toIntExact(offset), replacement.length);
    Files.write(copy, bytes);
    return copy;
  }

  private static byte[] le32(int value) {
    return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
  }

  /** The first exception page of a column's single ALP segment. */
  @SuppressWarnings("unchecked")
  private static long exceptionPageStart(String column) {
    Map<String, Object> table =
        (Map<String, Object>) ((Map<String, Object>) database().get("tables")).get("F");
    Map<String, Object> group =
        (Map<String, Object>) ((List<Object>) table.get("nodeGroups")).getFirst();
    for (Object entry : (List<Object>) group.get("columns")) {
      Map<String, Object> facts = (Map<String, Object>) entry;
      if (facts.get("name").equals(column)) {
        Map<String, Object> segment =
            (Map<String, Object>) ((List<Object>) facts.get("segments")).getFirst();
        long start = ((Number) segment.get("startPageIdx")).longValue();
        long pages = ((Number) segment.get("numPages")).longValue();
        long exceptionPages =
            ((Number) segment(columnsOf("F"), column).get("exceptionPages")).longValue();
        return start + pages - exceptionPages;
      }
    }
    throw new AssertionError(column);
  }

  /** Every row of the table, the id then each column's raw bits as lowercase hex. */
  private static List<List<String>> scanBits(NodeTable table, List<LogicalTypeId> types) {
    assertEquals(types.size(), table.columnCount());
    List<Integer> columns = new ArrayList<>();
    for (int c = 0; c < table.columnCount(); c++) {
      assertEquals(types.get(c), table.columnType(c).type().id(), table.columnName(c));
      columns.add(c);
    }
    List<List<String>> rows = new ArrayList<>();
    try (NodeTableScanState scan = TestReads.scan(table, columns)) {
      DataChunk chunk = chunkFor(scan);
      try {
        while (scan.next(chunk)) {
          for (int i = 0; i < chunk.rowCount(); i++) {
            List<String> row = new ArrayList<>();
            for (int c = 0; c < types.size(); c++) {
              row.add(read(chunk.vector(c), i, types.get(c)));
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

  private static String read(ValueVector vector, int row, LogicalTypeId type) {
    if (vector.isNull(row)) {
      return null;
    }
    return switch (type) {
      case SERIAL -> Long.toString(vector.getLong(row));
      case DOUBLE -> String.format("%016x", vector.getLong(row));
      case FLOAT -> String.format("%08x", vector.getInt(row));
      default -> throw new AssertionError(type);
    };
  }

  private record Expected(List<LogicalTypeId> types, List<List<String>> rows) {}

  @SuppressWarnings("unchecked")
  private static Expected expected(String table) {
    Map<String, Object> doc =
        (Map<String, Object>)
            NodeScanFixtures.MiniJson.parse(
                NodeScanFixtures.root().resolve(DB + "/expected-values.json"));
    assertEquals("ladybug4j.floats-scan-expected-values/1", doc.get("schema"));
    Map<String, Object> entry =
        (Map<String, Object>) ((Map<String, Object>) doc.get("tables")).get(table);
    List<LogicalTypeId> types = new ArrayList<>();
    for (Object column : (List<Object>) entry.get("columns")) {
      types.add(LogicalTypeId.valueOf((String) ((List<Object>) column).get(1)));
    }
    List<List<String>> rows = new ArrayList<>();
    for (Object row : (List<Object>) entry.get("rows")) {
      List<String> values = new ArrayList<>();
      for (Object value : (List<Object>) row) {
        values.add((String) value);
      }
      rows.add(values);
    }
    return new Expected(types, rows);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> database() {
    Map<String, Object> databases =
        (Map<String, Object>) ((Map<String, Object>) NodeScanFixtures.manifest()).get("databases");
    return (Map<String, Object>) databases.get(DB);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> chunkFacts() {
    return (Map<String, Object>) database().get("chunkFacts");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> columnsOf(String table) {
    return (Map<String, Object>) chunkFacts().get(table);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> segment(Map<String, Object> columns, String column) {
    List<Object> segments =
        (List<Object>) ((Map<String, Object>) columns.get(column)).get("segments");
    return (Map<String, Object>) segments.getFirst();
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
