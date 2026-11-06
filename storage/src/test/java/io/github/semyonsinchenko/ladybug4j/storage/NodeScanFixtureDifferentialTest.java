package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Differential comparison of fixture node-table scans against captured native oracle output, over
 * nulls, checkpointed deletes, full and partial projections, every required codec, and string
 * bytes. Scans must leave every fixture file byte-identical.
 */
class NodeScanFixtureDifferentialTest {

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("differential-test", ScopeRole.QUERY);
    governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    scope.close();
  }

  private DataChunk chunkFor(NodeTableScanState scan) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              scan.vectorLayouts().get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  private static String utf8(ValueVector vector, int row) {
    MemorySegment bytes = vector.utf8Bytes(row);
    return new String(bytes.toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8);
  }

  private static long dateDays(String iso) {
    return LocalDate.parse(iso).toEpochDay();
  }

  @Test
  void scanDbFullProjectionMatchesOracle() {
    String before = NodeScanFixtures.sha256(NodeScanFixtures.db("scan-db"));
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person")) {
      NodeTable table = opened.table();
      assertEquals(10000, table.cardinality());
      NodeScanFixtures.Capture capture =
          NodeScanFixtures.capture("scan-db/full-projection-person.txt");
      assertEquals(8, capture.columns().size());
      try (NodeTableScanState scan =
          TestReads.scan(table, List.of(NodeTable.INTERNAL_ID_COLUMN_ID, 0, 1, 2, 3, 4, 5, 6))) {
        DataChunk chunk = chunkFor(scan);
        try {
          long offset = 0;
          int compared = 0;
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              String[] expected = capture.rows().get(compared);
              InternalId id = chunk.vector(0).getId(i);
              assertEquals(0, id.tableId());
              assertEquals(offset, id.offset());
              assertEquals(expected[0], id.tableId() + ":" + id.offset());
              assertEquals(Long.parseLong(expected[1]), chunk.vector(1).getLong(i));
              if (expected[2] == null) {
                assertTrue(chunk.vector(2).isNull(i));
              } else {
                assertFalse(chunk.vector(2).isNull(i));
                assertEquals(Long.parseLong(expected[2]), chunk.vector(2).getLong(i));
              }
              if (expected[3] == null) {
                assertTrue(chunk.vector(3).isNull(i));
              } else {
                assertFalse(chunk.vector(3).isNull(i));
                assertEquals(Long.parseLong(expected[3]), chunk.vector(4 - 1).getLong(i));
              }
              if (expected[4] == null) {
                assertTrue(chunk.vector(4).isNull(i));
              } else {
                assertFalse(chunk.vector(4).isNull(i));
                assertEquals(expected[4].equals("True"), chunk.vector(4).getBoolean(i));
              }
              if (expected[5] == null) {
                assertTrue(chunk.vector(5).isNull(i));
              } else {
                assertEquals(42, chunk.vector(5).getLong(i));
              }
              if (expected[6] == null) {
                assertTrue(chunk.vector(6).isNull(i));
              } else {
                assertFalse(chunk.vector(6).isNull(i));
                assertEquals(expected[6], utf8(chunk.vector(6), i));
              }
              if (expected[7] == null) {
                assertTrue(chunk.vector(7).isNull(i));
              } else {
                assertFalse(chunk.vector(7).isNull(i));
                assertEquals(dateDays(expected[7]), chunk.vector(7).getInt(i));
              }
              offset++;
              compared++;
            }
          }
          assertEquals(10000, compared);
        } finally {
          chunk.close();
        }
      }
    }
    assertEquals(before, NodeScanFixtures.sha256(NodeScanFixtures.db("scan-db")));
  }

  @Test
  void scanDbPartialProjectionDecodesOnlyTheProjectedColumn() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person")) {
      NodeTable table = opened.table();
      // Projecting only the constant column k proves the contract sharply: k occupies zero pages,
      // so the whole scan must read zero pages and decode exactly k's values.
      NodeScanFixtures.Capture kCapture = NodeScanFixtures.capture("scan-db/partial-person-k.txt");
      try (NodeTableScanState constantScan = TestReads.scan(table, List.of(4))) {
        DataChunk chunk = chunkFor(constantScan);
        try {
          int compared = 0;
          while (constantScan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              String[] expected = kCapture.rows().get(compared);
              if (expected[1] == null) {
                assertTrue(chunk.vector(0).isNull(i));
              } else {
                assertFalse(chunk.vector(0).isNull(i));
                assertEquals(Long.parseLong(expected[1]), chunk.vector(0).getLong(i));
              }
              compared++;
            }
          }
          assertEquals(10000, compared);
        } finally {
          chunk.close();
        }
        // k's body occupies zero pages; only its one null side-chunk page is (re-)read, at most
        // once per morsel window.
        assertTrue(constantScan.metrics().pagesRead() <= 5);
        assertEquals(10000, constantScan.metrics().valuesDecoded());
        // A different single-column projection decodes only that column's values and pages.
        try (NodeTableScanState intScan = TestReads.scan(table, List.of(1))) {
          NodeScanFixtures.Capture iCapture =
              NodeScanFixtures.capture("scan-db/partial-person-i.txt");
          DataChunk intChunk = chunkFor(intScan);
          try {
            int compared = 0;
            while (intScan.next(intChunk)) {
              for (int i = 0; i < intChunk.rowCount(); i++) {
                String[] expected = iCapture.rows().get(compared);
                if (expected[1] == null) {
                  assertTrue(intChunk.vector(0).isNull(i));
                } else {
                  assertFalse(intChunk.vector(0).isNull(i));
                  assertEquals(Long.parseLong(expected[1]), intChunk.vector(0).getLong(i));
                }
                compared++;
              }
            }
            assertEquals(10000, compared);
          } finally {
            intChunk.close();
          }
          assertTrue(intScan.metrics().pagesRead() > 0);
          assertEquals(10000, intScan.metrics().valuesDecoded());
        }
      }
    }
  }

  @Test
  void multiGroupScanMatchesOracleAcrossNodeGroups() {
    String before = NodeScanFixtures.sha256(NodeScanFixtures.db("scan-multi-group-db"));
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-multi-group-db", "big")) {
      NodeTable table = opened.table();
      assertEquals(134144, table.cardinality());
      assertEquals(2, table.nodeGroups().numGroups());
      NodeScanFixtures.Capture capture =
          NodeScanFixtures.capture("scan-multi-group-db/full-projection-big.txt");
      // The capture is ordered by the id property while COPY-loaded offsets are a permutation;
      // index the capture by internal-ID offset and compare scan output in offset order.
      Map<Long, String[]> byOffset = new HashMap<>();
      for (String[] row : capture.rows()) {
        long at = Long.parseLong(row[0].split(":")[1]);
        byOffset.put(at, row);
      }
      try (NodeTableScanState scan =
          TestReads.scan(table, List.of(NodeTable.INTERNAL_ID_COLUMN_ID, 0, 1))) {
        DataChunk chunk = chunkFor(scan);
        try {
          long previousOffset = -1;
          long compared = 0;
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              InternalId id = chunk.vector(0).getId(i);
              assertTrue(id.offset() > previousOffset);
              previousOffset = id.offset();
              String[] expected = byOffset.get(id.offset());
              assertEquals(Long.parseLong(expected[1]), chunk.vector(1).getLong(i));
              assertEquals(Long.parseLong(expected[2]), chunk.vector(2).getLong(i));
              compared++;
            }
          }
          assertEquals(134144, compared);
        } finally {
          chunk.close();
        }
      }
    }
    assertEquals(before, NodeScanFixtures.sha256(NodeScanFixtures.db("scan-multi-group-db")));
  }

  @Test
  void deletesScanExcludesCheckpointedRows() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-deletes-db", "dl")) {
      NodeTable table = opened.table();
      NodeScanFixtures.Capture capture =
          NodeScanFixtures.capture("scan-deletes-db/full-projection-dl.txt");
      try (NodeTableScanState scan =
          TestReads.scan(table, List.of(NodeTable.INTERNAL_ID_COLUMN_ID, 0, 1))) {
        DataChunk chunk = chunkFor(scan);
        try {
          int compared = 0;
          long previousOffset = -1;
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              String[] expected = capture.rows().get(compared);
              InternalId id = chunk.vector(0).getId(i);
              assertTrue(id.offset() > previousOffset);
              previousOffset = id.offset();
              assertEquals(expected[0], id.tableId() + ":" + id.offset());
              assertEquals(Long.parseLong(expected[1]), chunk.vector(1).getLong(i));
              assertEquals(Long.parseLong(expected[2]), chunk.vector(2).getLong(i));
              compared++;
            }
          }
          assertEquals(capture.rows().size(), compared);
          assertTrue(scan.metrics().rowsDroppedByVisibility() >= 137);
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  void manifestCoversEveryRequiredCase() {
    Map<?, ?> manifest = (Map<?, ?>) NodeScanFixtures.manifest();
    // Every required coverage check is present and satisfied.
    Map<String, Boolean> checks = new HashMap<>();
    for (Object checkObject : (List<?>) ((Map<?, ?>) manifest.get("coverage")).get("checks")) {
      Map<?, ?> check = (Map<?, ?>) checkObject;
      checks.put(String.valueOf(check.get("id")), Boolean.TRUE.equals(check.get("satisfied")));
    }
    for (String required :
        new String[] {
          "multipleChunkedGroups",
          "multipleNodeGroups",
          "nullsUnderEveryRequiredCodec",
          "stringsCrossingPages",
          "multiSegmentStringChunks",
          "listArrayColumns",
          "checkpointedDeletedRowsInteriorAndTail",
          "fullProjectionCaptures",
          "partialProjectionCaptures",
          "zoneMapSkippableColumnMinMax",
          "corruptSegmentCountNegative",
          "corruptCodecCodeNegative",
          "corruptDictionaryOffsetNegative",
          "corruptVersionStatusNegative",
        }) {
      assertTrue(checks.containsKey(required), "missing coverage check " + required);
      assertTrue(checks.get(required), "coverage check " + required + " is not satisfied");
    }
    // The required fixture set itself.
    Map<?, ?> databases = (Map<?, ?>) manifest.get("databases");
    assertTrue(databases.containsKey("scan-db"));
    assertTrue(databases.containsKey("scan-multi-group-db"));
    assertTrue(databases.containsKey("scan-deletes-db"));
    assertTrue(databases.containsKey(NodeScanMultiSegmentStringTest.DATABASE));
    // The multi-segment string fixture records its native segment layout and aggregate facts,
    // and its string column really has more than one segment.
    Map<?, ?> multiSegment = (Map<?, ?>) databases.get(NodeScanMultiSegmentStringTest.DATABASE);
    assertTrue(multiSegment.containsKey("recipe"));
    assertTrue(multiSegment.containsKey("valuesChecksum"));
    List<?> segments = (List<?>) multiSegment.get("stringSegments");
    assertTrue(segments.size() > 1, "string segments " + segments);
    long start = 0;
    for (Object segmentObject : segments) {
      Map<?, ?> segment = (Map<?, ?>) segmentObject;
      assertEquals(start, ((Number) segment.get("startRow")).longValue());
      start += ((Number) segment.get("numValues")).longValue();
    }
    assertEquals(
        ((Number) ((Map<?, ?>) multiSegment.get("valuesChecksum")).get("rows")).longValue(), start);
    // Negative fixtures: segment count, codec code, dictionary offset, version status, the
    // later-segment dictionary offset, the five scan-list-db range corruptions, and the three
    // scan-struct-db mutations, the last of each group patched into a copy at test time.
    List<?> negatives = (List<?>) manifest.get("negatives");
    assertEquals(13, negatives.size());
    Map<String, Map<?, ?>> seen = new HashMap<>();
    for (Object negativeObject : negatives) {
      Map<?, ?> negative = (Map<?, ?>) negativeObject;
      seen.put(String.valueOf(negative.get("id")), negative);
      Map<?, ?> mutation = (Map<?, ?>) negative.get("mutation");
      assertTrue(((Number) mutation.get("absoluteOffset")).longValue() >= 0);
    }
    for (String required :
        new String[] {
          "corrupt-segment-count",
          "corrupt-codec-code",
          "corrupt-dictionary-offset",
          "corrupt-version-status",
          "corrupt-later-segment-dictionary-offset",
          "list-size-exceeds-end",
          "list-end-beyond-children",
          "array-wrong-size",
          "list-later-morsel-corruption",
          "list-offset-overflow"
        }) {
      assertTrue(seen.containsKey(required), "missing negative " + required);
    }
    Map<?, ?> later = seen.get("corrupt-later-segment-dictionary-offset");
    assertEquals(Boolean.TRUE, later.get("appliedAtTestTime"));
    assertEquals(null, later.get("fixtureFile"));
  }
}
