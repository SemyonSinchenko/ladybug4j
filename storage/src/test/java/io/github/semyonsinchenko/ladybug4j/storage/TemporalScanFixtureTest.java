package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code temporal-db}, written by the released liblbug, holds every timestamp type in every form
 * native writes. Node table {@code N} has, per type, a bit-packed column with a positive frame of
 * reference ({@code pos}), values before the epoch ({@code neg}), mixed signs ({@code mix}), a
 * constant ({@code const}) and an uncompressed column holding the unit's {@code INT64} limits
 * ({@code full}), with nulls; {@code X} holds the ORDER BY boundaries, {@code R} a relationship
 * property of each type, bit-packed with nulls in both directions. The expected values are the raw
 * {@code int64} values the generator verified against liblbug's rows.
 */
class TemporalScanFixtureTest {

  private static final String DB = "temporal-db";

  private MemoryScope scope;
  private MemoryGovernor governor;
  private final List<DataChunk> chunks = new ArrayList<>();

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("temporal-scan", ScopeRole.QUERY);
    governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    for (DataChunk chunk : chunks) {
      chunk.close();
    }
    chunks.clear();
    scope.close();
  }

  @Test
  void everyTimestampColumnEqualsNativeRawValues() {
    for (String tableName : List.of("N", "X")) {
      Expected expected = expected(tableName);
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, tableName)) {
        NodeTable table = opened.table();
        assertEquals(expected.names(), columnNames(table), tableName);
        List<Integer> columns = new ArrayList<>();
        columns.add(NodeTable.INTERNAL_ID_COLUMN_ID);
        for (int c = 0; c < table.columnCount(); c++) {
          assertEquals(expected.types().get(c), table.columnType(c).type().id(), tableName);
          assertEquals(
              VectorLayout.fixedWidth(8, true), Column.layoutOf(table.columnType(c), "", c, ""));
          columns.add(c);
        }
        List<Long[]> rows = new ArrayList<>();
        try (NodeTableScanState scan =
            table.scan(opened.file().acquireReadSnapshot(), columns, governor, scope)) {
          DataChunk chunk = chunkFor(scan.vectorLayouts());
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              // Every row was created in key order, so the key equals the node offset.
              assertEquals(rows.size(), chunk.vector(0).getId(i).offset(), tableName);
              rows.add(read(chunk, 1, i));
            }
          }
        }
        assertRowsEqual(expected.rows(), rows, tableName);
        assertEquals(0, opened.cache().status().outstandingPins());
      }
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void orderByBoundariesEqualTheNativeApiCapture() {
    // The X capture carries each value as [raw int64 from lbug_value_get_timestamp*, text].
    Map<String, Object> results =
        (Map<String, Object>)
            ((Map<String, Object>)
                    NodeScanFixtures.MiniJson.parse(
                        NodeScanFixtures.root().resolve(DB + "/api-captures.json")))
                .get("results");
    List<Object> captured =
        (List<Object>) ((Map<String, Object>) results.get("full-projection-X")).get("rows");
    List<Long[]> rows = new ArrayList<>();
    for (Object row : captured) {
      List<Object> cells = (List<Object>) row;
      Long[] values = new Long[cells.size()];
      values[0] = Long.parseLong((String) cells.get(0));
      for (int c = 1; c < cells.size(); c++) {
        values[c] = cells.get(c) == null ? null : (Long) ((List<Object>) cells.get(c)).getFirst();
      }
      rows.add(values);
    }
    assertRowsEqual(rows, expected("X").rows(), "X capture");
  }

  @Test
  void timestampSegmentsMatchTheManifestAndDecodeAsInt64() {
    for (String tableName : List.of("N", "X")) {
      Map<String, Object> facts = chunkFacts(tableName);
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, tableName);
          Arena arena = Arena.ofConfined()) {
        NodeTable table = opened.table();
        StorageMetadata.ChunkedGroupBody body =
            opened.storage().nodeGroups().getFirst().checkpointed().body();
        ScanMetrics metrics = new ScanMetrics();
        int checked = 0;
        for (int c = 0; c < table.columnCount(); c++) {
          LogicalTypeFrame type = table.columnType(c);
          if (type.type().id() == LogicalTypeId.INT64) {
            continue;
          }
          String name = table.columnName(c);
          String where = tableName + "." + name;
          StorageMetadata.ColumnChunk chunk = body.chunks().get(c);
          List<Map<String, Object>> segments = segmentsOf(facts, name);
          assertEquals(segments.size(), chunk.segments().size(), where);
          for (int s = 0; s < segments.size(); s++) {
            assertSegmentFacts(segments.get(s), chunk.segments().get(s), where);
          }
          long rows = table.cardinality();
          try (PagePins pins = new PagePins(opened.cache(), 4, metrics)) {
            Column asTimestamp =
                Column.open(tableName, c, name, type, chunk, pins, null, rows, metrics);
            Column asInt64 =
                Column.open(
                    tableName,
                    c,
                    name,
                    SyntheticScanTable.INT64_TYPE,
                    chunk,
                    pins,
                    null,
                    rows,
                    metrics);
            for (int s = 0; s < asTimestamp.segmentsView().size(); s++) {
              Column.Segment timestamp = asTimestamp.segmentsView().get(s);
              Column.Segment int64 = asInt64.segmentsView().get(s);
              int count = Math.toIntExact(timestamp.numValues());
              MemorySegment left = arena.allocate((long) count * 8, 8);
              MemorySegment right = arena.allocate((long) count * 8, 8);
              timestamp.decodeValues(pins, metrics, 0, count, left, 0, 8, true);
              int64.decodeValues(pins, metrics, 0, count, right, 0, 8, true);
              assertEquals(-1, left.mismatch(right), where + " segment " + s);
              assertSegmentValues(tableName, c, timestamp.startValue(), left, count, where);
            }
            assertEquals(0, pins.outstandingPins(), where);
            pins.endWindow();
          }
          checked++;
        }
        assertEquals(tableName.equals("N") ? 25 : 5, checked, tableName);
      }
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void aTimestampWindowSkipsTheChunkedGroupBeforeAnyPage() {
    Map<String, Object> skip = (Map<String, Object>) databaseFacts().get("windowSkip");
    assertEquals("N", skip.get("table"));
    long constant = ((Number) skip.get("constant")).longValue();
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "N")) {
      NodeTable table = opened.table();
      int column = columnNames(table).indexOf((String) skip.get("column"));
      assertEquals(LogicalTypeId.TIMESTAMP, table.columnType(column).type().id());
      ColumnPredicateSet atLeast =
          ColumnPredicateSet.of(
              List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN_EQUALS, constant)));
      try (NodeTableScanState scan =
          table.scan(
              opened.file().acquireReadSnapshot(),
              List.of(column),
              Map.of(0, atLeast),
              null,
              null,
              governor,
              scope)) {
        DataChunk chunk = chunkFor(scan.vectorLayouts());
        assertFalse(scan.next(chunk));
        assertEquals(0, scan.metrics().pagesRead());
        assertEquals(1, scan.metrics().chunkedGroupsSkipped());
        assertTrue(scan.metrics().pagesSkipped(ScanMetrics.SkipReason.ZONE_MAP) > 0);
      }
      // The same window from the column's own maximum cannot be proven empty, so it scans.
      long max =
          Long.parseLong((String) segmentsOf(chunkFacts("N"), "ts_pos").getFirst().get("max"));
      ColumnPredicateSet fromMax =
          ColumnPredicateSet.of(
              List.of(ColumnPredicate.compare(ColumnPredicate.GREATER_THAN_EQUALS, max)));
      try (NodeTableScanState scan =
          table.scan(
              opened.file().acquireReadSnapshot(),
              List.of(column),
              Map.of(0, fromMax),
              null,
              null,
              governor,
              scope)) {
        DataChunk chunk = chunkFor(scan.vectorLayouts());
        assertTrue(scan.next(chunk));
        assertTrue(scan.metrics().pagesRead() > 0);
        assertEquals(0, scan.metrics().chunkedGroupsSkipped());
      }
    }
  }

  @Test
  void relationshipTimestampPropertiesEqualNativeValuesInBothDirections() {
    Expected expected = expected("R");
    assertEquals(List.of("from", "to", "ts", "sec", "ms", "ns", "tz"), expected.names());
    try (CsrFixtures.Opened opened = CsrFixtures.openNodeScanFixture(DB, "R")) {
      RelTable table = opened.table();
      List<Integer> projection = new ArrayList<>(List.of(0, 1));
      for (String name : expected.names().subList(2, expected.names().size())) {
        int columnId = -1;
        for (int c = 2; c < table.columnCount(); c++) {
          if (table.columnName(c).equals(name)) {
            columnId = c;
          }
        }
        assertTrue(columnId >= 2, name);
        assertEquals(
            expected.types().get(projection.size()), table.columnType(columnId).type().id(), name);
        projection.add(columnId);
      }
      long nodes = 2000;
      for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
        List<Long[]> rows = new ArrayList<>();
        try (RelTableScanState scan =
            table.scan(TestReads.snapshot(table), direction, projection, governor, scope)) {
          List<VectorLayout> layouts = new ArrayList<>();
          layouts.add(VectorLayout.internalId());
          layouts.add(VectorLayout.internalId());
          for (int slot = 2; slot < projection.size(); slot++) {
            int columnId = projection.get(slot);
            layouts.add(
                Column.layoutOf(
                    table.columnType(columnId),
                    table.tableName(),
                    columnId,
                    table.columnName(columnId)));
          }
          DataChunk out = chunkFor(layouts);
          DataChunk bound = chunkFor(List.of(VectorLayout.internalId()));
          for (long node = 0; node < nodes; node++) {
            bound.reset(1);
            long boundTable =
                direction == RelDirection.FWD ? table.srcTableId() : table.dstTableId();
            bound.vector(0).setId(0, new InternalId(boundTable, node));
            scan.init(bound.vector(0));
            int count;
            while ((count = scan.next(out)) > 0) {
              for (int i = 0; i < count; i++) {
                Long[] properties = read(out, 2, i);
                Long[] row = new Long[properties.length + 2];
                long neighbor = out.vector(0).getId(i).offset();
                row[0] = direction == RelDirection.FWD ? node : neighbor;
                row[1] = direction == RelDirection.FWD ? neighbor : node;
                System.arraycopy(properties, 0, row, 2, properties.length);
                rows.add(row);
              }
            }
          }
        }
        assertRowsEqual(sorted(expected.rows()), sorted(rows), "R " + direction);
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @Test
  void theManifestRecordsEveryTimestampForm() {
    Map<String, Object> columns = chunkFacts("N");
    for (String type : List.of("ts", "sec", "ms", "ns", "tz")) {
      Map<String, Object> pos = segmentsOf(columns, type + "_pos").getFirst();
      assertEquals("INTEGER_BITPACKING", pos.get("codec"), type);
      assertTrue(!"0".equals(pos.get("offset")), type);
      assertEquals(Boolean.TRUE, pos.get("hasNullChunk"), type);
      assertEquals("CONSTANT", segmentsOf(columns, type + "_const").getFirst().get("codec"), type);
      assertEquals(
          "UNCOMPRESSED", segmentsOf(columns, type + "_full").getFirst().get("codec"), type);
      assertTrue(
          Long.parseLong((String) segmentsOf(columns, type + "_neg").getFirst().get("max")) < 0,
          type);
    }
    // The CSR property chunks are bit-packed with nulls in both directions.
    @SuppressWarnings("unchecked")
    Map<String, Object> rel = (Map<String, Object>) chunkFacts("R");
    for (String type : List.of("ts", "sec", "ms", "ns", "tz")) {
      @SuppressWarnings("unchecked")
      Map<String, Object> property = (Map<String, Object>) rel.get(type);
      for (String direction : List.of("forward", "backward")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> segment =
            (Map<String, Object>) ((List<Object>) property.get(direction)).getFirst();
        assertEquals("INTEGER_BITPACKING", segment.get("codec"), type + " " + direction);
        assertEquals(Boolean.TRUE, segment.get("hasNullChunk"), type + " " + direction);
      }
    }
  }

  private static void assertSegmentFacts(
      Map<String, Object> facts, StorageMetadata.ColumnChunkData data, String where) {
    StorageMetadata.CompressionMetadata compression = data.metadata().compression();
    String codec = codecName(compression.compressionCode());
    assertEquals(facts.get("codec"), codec, where);
    assertEquals(((Number) facts.get("numValues")).longValue(), data.numValues(), where);
    assertEquals(facts.get("hasNullChunk"), data.nullData() != null, where);
    if (codec.equals("INTEGER_BITPACKING")) {
      Codecs.CodecBitpackInfo info = Codecs.bitpackInfo(compression.min(), compression.max(), true);
      assertEquals(((Number) facts.get("bitWidth")).intValue(), info.bitWidth(), where);
      assertEquals(facts.get("hasNegative"), info.hasNegative(), where);
      assertEquals(Long.parseLong((String) facts.get("offset")), info.offset(), where);
      assertEquals(
          Long.parseLong((String) facts.get("min")), Codecs.narrow(compression.min(), true), where);
      assertEquals(
          Long.parseLong((String) facts.get("max")), Codecs.narrow(compression.max(), true), where);
    }
  }

  /** The decoded values of one segment equal the expected non-null values at its positions. */
  private void assertSegmentValues(
      String tableName, int column, long start, MemorySegment values, int count, String where) {
    List<Long[]> rows = expected(tableName).rows();
    for (int i = 0; i < count; i++) {
      Long want = rows.get(Math.toIntExact(start + i))[column];
      if (want != null) {
        assertEquals(
            want.longValue(), values.get(NativeLayouts.LE_LONG, (long) i * 8), where + " " + i);
      }
    }
  }

  private static String codecName(int code) {
    for (CompressionType type : CompressionType.values()) {
      if (type.nativeCode() == code) {
        return type.name();
      }
    }
    throw new AssertionError("unknown compression code " + code);
  }

  private static Long[] read(DataChunk chunk, int firstSlot, int row) {
    Long[] values = new Long[chunk.vectorSlots() - firstSlot];
    for (int slot = firstSlot; slot < chunk.vectorSlots(); slot++) {
      ValueVector vector = chunk.vector(slot);
      values[slot - firstSlot] = vector.isNull(row) ? null : vector.getLong(row);
    }
    return values;
  }

  private static void assertRowsEqual(List<Long[]> expected, List<Long[]> actual, String what) {
    assertEquals(expected.size(), actual.size(), what + " rows");
    for (int i = 0; i < expected.size(); i++) {
      assertEquals(
          Arrays.asList(expected.get(i)), Arrays.asList(actual.get(i)), what + " row " + i);
    }
  }

  /** Rows in a canonical order: relationship lists have no order to compare. */
  private static List<Long[]> sorted(List<Long[]> rows) {
    List<Long[]> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing((Long[] row) -> Arrays.toString(row)));
    return copy;
  }

  private static List<String> columnNames(NodeTable table) {
    List<String> names = new ArrayList<>();
    for (int c = 0; c < table.columnCount(); c++) {
      names.add(table.columnName(c));
    }
    return names;
  }

  private DataChunk chunkFor(List<VectorLayout> layouts) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    chunks.add(chunk);
    for (int slot = 0; slot < layouts.size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              layouts.get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  private record Expected(List<String> names, List<LogicalTypeId> types, List<Long[]> rows) {}

  @SuppressWarnings("unchecked")
  private static Expected expected(String table) {
    Map<String, Object> doc =
        (Map<String, Object>)
            NodeScanFixtures.MiniJson.parse(
                NodeScanFixtures.root().resolve(DB + "/expected-values.json"));
    assertEquals("ladybug4j.temporal-scan-expected-values/1", doc.get("schema"));
    Map<String, Object> entry =
        (Map<String, Object>) ((Map<String, Object>) doc.get("tables")).get(table);
    List<String> names = new ArrayList<>();
    List<LogicalTypeId> types = new ArrayList<>();
    for (Object column : (List<Object>) entry.get("columns")) {
      names.add((String) ((List<Object>) column).get(0));
      types.add(LogicalTypeId.valueOf((String) ((List<Object>) column).get(1)));
    }
    List<Long[]> rows = new ArrayList<>();
    for (Object row : (List<Object>) entry.get("rows")) {
      List<Object> cells = (List<Object>) row;
      Long[] values = new Long[cells.size()];
      for (int c = 0; c < cells.size(); c++) {
        values[c] = cells.get(c) == null ? null : ((Number) cells.get(c)).longValue();
      }
      rows.add(values);
    }
    return new Expected(names, types, rows);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> databaseFacts() {
    Map<String, Object> databases =
        (Map<String, Object>) ((Map<String, Object>) NodeScanFixtures.manifest()).get("databases");
    return (Map<String, Object>) databases.get(DB);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> chunkFacts(String table) {
    return (Map<String, Object>)
        ((Map<String, Object>) databaseFacts().get("chunkFacts")).get(table);
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> segmentsOf(Map<String, Object> columns, String column) {
    return (List<Map<String, Object>>)
        (List<?>) ((Map<String, Object>) columns.get(column)).get("segments");
  }
}
