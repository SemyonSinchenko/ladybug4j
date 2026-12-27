package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code interval-db} holds INTERVAL node and relationship properties at the top level and in every
 * nested shape, and {@code interval-empty-db} holds nested INTERVAL children with no value, which
 * native writes as {@code CONSTANT} segments of zero values and zero pages. Expected values are the
 * fields the generator verified against liblbug.
 */
class IntervalScanFixtureTest {

  private static final String DB = "interval-db";
  private static final String EMPTY_DB = "interval-empty-db";
  private static final List<String> COLUMNS = List.of("id", "i", "li", "ai", "si", "mi", "ui");

  private MemoryScope scope;
  private MemoryGovernor governor;
  private final List<DataChunk> chunks = new ArrayList<>();

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("interval-scan", ScopeRole.QUERY);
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
  @SuppressWarnings("unchecked")
  void everyNodeColumnEqualsTheNativeFields() {
    List<Object> rows = (List<Object>) ((Map<String, Object>) tables(DB).get("N")).get("rows");
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "N")) {
      NodeTable table = opened.table();
      List<Integer> columns = new ArrayList<>();
      for (int c = 0; c < table.columnCount(); c++) {
        assertEquals(COLUMNS.get(c), table.columnName(c));
        columns.add(c);
      }
      assertEquals(LogicalTypeId.INTERVAL, table.columnType(1).type().id());
      assertEquals(PhysicalTypeId.INTERVAL, table.columnType(1).type().physicalType());
      int row = 0;
      try (NodeTableScanState scan =
          table.scan(opened.file().acquireReadSnapshot(), columns, governor, scope)) {
        DataChunk chunk = chunkFor(scan.vectorLayouts());
        while (scan.next(chunk)) {
          for (int i = 0; i < chunk.rowCount(); i++, row++) {
            Map<String, Object> expected = (Map<String, Object>) rows.get(row);
            for (int c = 1; c < COLUMNS.size(); c++) {
              String name = COLUMNS.get(c);
              assertEquals(
                  expectedCell(name, expected.get(name)),
                  NestedTestValues.read(chunk.vector(c).view(), i),
                  name + " row " + row);
            }
          }
        }
      }
      assertEquals(rows.size(), row);
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @Test
  void equalValuesOfDifferentSpellingStayDistinctStoredValues() {
    List<Object> stored = new ArrayList<>();
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "N");
        NodeTableScanState scan =
            opened.table().scan(opened.file().acquireReadSnapshot(), List.of(1), governor, scope)) {
      DataChunk chunk = chunkFor(scan.vectorLayouts());
      while (scan.next(chunk)) {
        for (int i = 0; i < chunk.rowCount(); i++) {
          stored.add(NestedTestValues.read(chunk.vector(0).view(), i));
        }
      }
    }
    assertTrue(stored.contains(interval(1, 0, 0)));
    assertTrue(stored.contains(interval(0, 30, 0)));
    assertTrue(stored.contains(interval(0, 0, 720L * 3_600_000_000L)));
  }

  @Test
  @SuppressWarnings("unchecked")
  void relationshipPropertiesEqualTheNativeFieldsInBothDirections() {
    List<Object> rows = (List<Object>) ((Map<String, Object>) tables(DB).get("R")).get("rows");
    List<String> expected = new ArrayList<>();
    for (Object row : rows) {
      List<Object> cells = (List<Object>) row;
      expected.add(cells.get(0) + ">" + cells.get(1) + "=" + intervalOrNull(cells.get(2)));
    }
    expected.sort(Comparator.naturalOrder());
    try (CsrFixtures.Opened opened = CsrFixtures.openNodeScanFixture(DB, "R")) {
      RelTable table = opened.table();
      int property = -1;
      for (int c = 2; c < table.columnCount(); c++) {
        if (table.columnName(c).equals("i")) {
          property = c;
        }
      }
      assertTrue(property >= 2);
      for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
        List<String> actual = new ArrayList<>();
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), direction, List.of(0, 1, property), governor, scope)) {
          DataChunk out =
              chunkFor(
                  List.of(
                      VectorLayout.internalId(),
                      VectorLayout.internalId(),
                      Column.layoutOf(
                          table.columnType(property), table.tableName(), property, "i")));
          DataChunk bound = chunkFor(List.of(VectorLayout.internalId()));
          long boundTable = direction == RelDirection.FWD ? table.srcTableId() : table.dstTableId();
          for (long node = 0; node < rows.size(); node++) {
            bound.reset(1);
            bound.vector(0).setId(0, new InternalId(boundTable, node));
            scan.init(bound.vector(0));
            int count;
            while ((count = scan.next(out)) > 0) {
              for (int i = 0; i < count; i++) {
                long neighbor = out.vector(0).getId(i).offset();
                long from = direction == RelDirection.FWD ? node : neighbor;
                long to = direction == RelDirection.FWD ? neighbor : node;
                actual.add(from + ">" + to + "=" + NestedTestValues.read(out.vector(2).view(), i));
              }
            }
          }
        }
        actual.sort(Comparator.naturalOrder());
        assertEquals(expected, actual, direction.toString());
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void everyValueBearingSegmentOfTheManifestIsUncompressedAtSixteenBytes() {
    Map<String, Object> facts = chunkFacts(DB);
    int checked = 0;
    for (Object table : facts.values()) {
      for (Object leaf : ((Map<String, Object>) table).values()) {
        List<Object> segments =
            leaf instanceof Map<?, ?> directions
                ? directions.values().stream()
                    .flatMap(segment -> ((List<Object>) segment).stream())
                    .toList()
                : (List<Object>) leaf;
        for (Object segment : segments) {
          Map<String, Object> record = (Map<String, Object>) segment;
          if (((Number) record.get("numValues")).longValue() > 0) {
            assertEquals("UNCOMPRESSED", record.get("codec"));
            assertEquals(16L, ((Number) record.get("width")).longValue());
            checked++;
          }
        }
      }
    }
    assertTrue(checked >= 8, "value-bearing segments: " + checked);
  }

  @Test
  @SuppressWarnings("unchecked")
  void emptyNestedChildChunksScanAsNullsAndEmptyValues() {
    Map<String, Object> facts = chunkFacts(EMPTY_DB);
    for (String leaf : List.of("li[]", "ai[]", "mi[].VALUE")) {
      Map<String, Object> segment = ((List<Map<String, Object>>) facts.get(leaf)).getFirst();
      assertEquals("CONSTANT", segment.get("codec"), leaf);
      assertEquals(0L, ((Number) segment.get("numValues")).longValue(), leaf);
      assertEquals(0L, ((Number) segment.get("numPages")).longValue(), leaf);
    }
    List<Object> rows =
        (List<Object>)
            ((Map<String, Object>)
                    NodeScanFixtures.MiniJson.parse(
                        NodeScanFixtures.root().resolve(EMPTY_DB + "/expected-values.json")))
                .get("rows");
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(EMPTY_DB, "N");
        NodeTableScanState scan =
            opened
                .table()
                .scan(
                    opened.file().acquireReadSnapshot(), List.of(0, 1, 2, 3, 4), governor, scope)) {
      DataChunk chunk = chunkFor(scan.vectorLayouts());
      int row = 0;
      while (scan.next(chunk)) {
        for (int i = 0; i < chunk.rowCount(); i++, row++) {
          List<Object> expected = (List<Object>) rows.get(row);
          assertEquals(expected.get(0), chunk.vector(0).getLong(i));
          assertEquals(
              intervalOrNull(expected.get(1)), NestedTestValues.read(chunk.vector(1).view(), i));
          for (int c = 2; c <= 4; c++) {
            assertEquals(
                expected.get(c), NestedTestValues.read(chunk.vector(c).view(), i), "column " + c);
          }
        }
      }
      assertEquals(rows.size(), row);
    }
  }

  @Test
  void aConstantSegmentThatHoldsValuesIsRefused(@TempDir Path directory) throws IOException {
    assertCodecRefused(directory, "constant", CompressionType.CONSTANT);
  }

  @Test
  void aBitPackedSegmentIsRefused(@TempDir Path directory) throws IOException {
    assertCodecRefused(directory, "packed", CompressionType.INTEGER_BITPACKING);
  }

  @Test
  void aConstantSegmentIsAcceptedOnlyWithoutValuesAndPages() {
    Int128 zero = new Int128(0, 0);
    int code = CompressionType.CONSTANT.nativeCode();
    StorageMetadata.CompressionMetadata constant =
        new StorageMetadata.CompressionMetadata(zero, zero, code, null, List.of(), "test");
    StorageMetadata.ColumnChunkMetadata empty =
        new StorageMetadata.ColumnChunkMetadata(PageRange.absent(), 0, constant, "test");
    assertEquals(
        code, Codecs.openInterval(code, empty, StorageContracts.NODE_TABLE, "test").code());
    StorageMetadata.ColumnChunkMetadata withValues =
        new StorageMetadata.ColumnChunkMetadata(PageRange.absent(), 3, constant, "test");
    assertThrows(
        UnsupportedFeatureException.class,
        () -> Codecs.openInterval(code, withValues, StorageContracts.NODE_TABLE, "test"));
    StorageMetadata.ColumnChunkMetadata withPages =
        new StorageMetadata.ColumnChunkMetadata(new PageRange(2, 1), 0, constant, "test");
    assertThrows(
        UnsupportedFeatureException.class,
        () -> Codecs.openInterval(code, withPages, StorageContracts.NODE_TABLE, "test"));
  }

  @Test
  void theInMemoryColumnHoldsIntervalWordsLikeTheNativeScan() {
    LogicalType type = LogicalType.of(LogicalTypeId.INTERVAL);
    Int128 value = interval(1, -2, Long.MIN_VALUE);
    InMemoryColumn column = InMemoryColumn.freeze("T.i", type, new Object[] {value, null});
    assertEquals(VectorLayout.fixedWidth(16, true), InMemoryColumn.layoutOf(type));
    assertEquals(value, column.value(0));
    DataChunk chunk = chunkFor(List.of(VectorLayout.fixedWidth(16, true)));
    chunk.reset(2);
    ValueVector output = chunk.vector(0);
    column.write(output, new int[] {1, 0}, 2);
    assertTrue(output.isNull(0));
    assertEquals(value, NestedTestValues.read(output.view(), 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> InMemoryColumn.freeze("T.i", type, new Object[] {1L}));
  }

  /**
   * Placeholder statistics 0 and UINT64_MAX would prove these predicates empty if they were read.
   */
  @Test
  void noIntervalPredicateSkipsAChunk() {
    List<ColumnPredicate> predicates =
        List.of(
            ColumnPredicate.compare(ColumnPredicate.LESS_THAN, Long.MIN_VALUE),
            ColumnPredicate.compare(ColumnPredicate.GREATER_THAN, -1L),
            ColumnPredicate.compare(ColumnPredicate.EQUALS, -5L),
            ColumnPredicate.isNull(),
            ColumnPredicate.isNotNull());
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "N")) {
      NodeTable table = opened.table();
      for (ColumnPredicate predicate : predicates) {
        try (NodeTableScanState scan =
            table.scan(
                opened.file().acquireReadSnapshot(),
                List.of(1),
                Map.of(0, ColumnPredicateSet.of(List.of(predicate))),
                null,
                null,
                governor,
                scope)) {
          DataChunk chunk = chunkFor(scan.vectorLayouts());
          long rows = 0;
          while (scan.next(chunk)) {
            rows += chunk.rowCount();
          }
          assertEquals(table.cardinality(), rows, predicate.toString());
          assertEquals(0, scan.metrics().chunkedGroupsSkipped(), predicate.toString());
          assertEquals(
              0,
              scan.metrics().pagesSkipped(ScanMetrics.SkipReason.ZONE_MAP),
              predicate.toString());
        }
      }
    }
  }

  @SuppressWarnings("unchecked")
  private void assertCodecRefused(Path directory, String name, CompressionType codec)
      throws IOException {
    Map<String, Object> segment =
        ((List<Map<String, Object>>) chunkFacts(EMPTY_DB).get("i")).getFirst();
    assertEquals("UNCOMPRESSED", segment.get("codec"));
    long offset = ((Number) segment.get("algorithmOffset")).longValue();
    Path copy = directory.resolve(name).resolve(EMPTY_DB);
    Files.createDirectories(copy.getParent());
    byte[] bytes = Files.readAllBytes(NodeScanFixtures.db(EMPTY_DB));
    assertEquals(CompressionType.UNCOMPRESSED.nativeCode(), bytes[Math.toIntExact(offset)]);
    bytes[Math.toIntExact(offset)] = (byte) codec.nativeCode();
    Files.write(copy, bytes);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(copy, "N")) {
      UnsupportedFeatureException refused =
          assertThrows(
              UnsupportedFeatureException.class,
              () -> {
                try (NodeTableScanState scan =
                    opened
                        .table()
                        .scan(opened.file().acquireReadSnapshot(), List.of(1), governor, scope)) {
                  DataChunk chunk = chunkFor(scan.vectorLayouts());
                  assertFalse(scan.next(chunk), "no value may be exposed");
                }
              });
      assertEquals(StorageContracts.NODE_TABLE.diagnosticId(), refused.diagnosticId());
      assertTrue(refused.getMessage().contains("INTERVAL segment"), refused.getMessage());
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @SuppressWarnings("unchecked")
  private static Object expectedCell(String column, Object json) {
    if (json == null) {
      return null;
    }
    return switch (column) {
      case "i" -> intervalOrNull(json);
      case "li", "ai" -> {
        List<Object> values = new ArrayList<>();
        for (Object element : (List<Object>) json) {
          values.add(intervalOrNull(element));
        }
        yield values;
      }
      case "si" -> {
        Map<String, Object> fields = (Map<String, Object>) json;
        yield struct(intervalOrNull(fields.get("a")), fields.get("b"));
      }
      case "mi" -> {
        List<Object> entries = new ArrayList<>();
        for (Object entry : (List<Object>) json) {
          List<Object> pair = (List<Object>) entry;
          entries.add(struct(pair.get(0), intervalOrNull(pair.get(1))));
        }
        yield entries;
      }
      case "ui" -> {
        Map<String, Object> member = (Map<String, Object>) json;
        yield member.containsKey("x")
            ? union(0, member.get("x"))
            : union(1, intervalOrNull(member.get("y")));
      }
      default -> throw new IllegalArgumentException(column);
    };
  }

  @SuppressWarnings("unchecked")
  private static Int128 intervalOrNull(Object json) {
    if (json == null) {
      return null;
    }
    List<Object> fields = (List<Object>) json;
    return interval(
        ((Number) fields.get(0)).intValue(),
        ((Number) fields.get(1)).intValue(),
        ((Number) fields.get(2)).longValue());
  }

  private static Int128 interval(int months, int days, long micros) {
    return new Int128(IntervalMath.word0(months, days), micros);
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

  @SuppressWarnings("unchecked")
  private static Map<String, Object> tables(String db) {
    return (Map<String, Object>)
        ((Map<String, Object>)
                NodeScanFixtures.MiniJson.parse(
                    NodeScanFixtures.root().resolve(db + "/expected-values.json")))
            .get("tables");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> chunkFacts(String db) {
    Map<String, Object> databases =
        (Map<String, Object>) ((Map<String, Object>) NodeScanFixtures.manifest()).get("databases");
    return (Map<String, Object>) ((Map<String, Object>) databases.get(db)).get("chunkFacts");
  }
}
